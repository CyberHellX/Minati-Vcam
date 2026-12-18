package com.example.xposed

import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks all ImageReaders in scoped apps, provides zero-stall hardware drain sinks,
 * dynamically hooks runtime Image.Plane classes, and injects JPEG & YUV_420_888 frames
 * with zero per-frame GC allocation churn.
 */
object ImageReaderHookEngine {

    private val trackedReaders = Collections.synchronizedMap(WeakHashMap<Surface, ImageReader>())
    private val activeCameraReaderSurfaces = Collections.synchronizedSet(HashSet<Int>())
    private val injectedPlaneBuffers = Collections.synchronizedMap(WeakHashMap<Any, ByteBuffer>())
    private val internalSinkReaders = Collections.synchronizedSet(HashSet<Int>())
    private val hookedPlaneClasses = ConcurrentHashMap.newKeySet<Class<*>>()

    private val drainThread by lazy { HandlerThread("MinatiVCam-Drain").apply { start() } }
    private val drainHandler by lazy { Handler(drainThread.looper) }

    @Volatile
    private var hooked = false

    private val planeGetBufferHook = object : MethodHookCallback() {
        override fun afterHookedMethod(param: MethodHookParam) {
            val plane = param.thisObject ?: return
            val replacement = injectedPlaneBuffers[plane] ?: return
            replacement.rewind()
            param.result = replacement
        }
    }

    fun createDrainSink(width: Int, height: Int, format: Int): Surface {
        val safeW = width.coerceIn(160, 3840)
        val safeH = height.coerceIn(120, 2160)
        val safeFmt = if (format > 0) format else ImageFormat.PRIVATE
        val reader = runCatching {
            ImageReader.newInstance(safeW, safeH, safeFmt, 3)
        }.getOrElse {
            runCatching {
                ImageReader.newInstance(safeW, safeH, ImageFormat.PRIVATE, 3)
            }.getOrElse {
                ImageReader.newInstance(safeW, safeH, ImageFormat.YUV_420_888, 3)
            }
        }
        internalSinkReaders.add(System.identityHashCode(reader))
        reader.setOnImageAvailableListener({ r ->
            runCatching { r.acquireLatestImage()?.close() }
        }, drainHandler)
        return reader.surface
    }

    fun markCameraTargetSurface(surface: Surface?) {
        if (surface != null) {
            activeCameraReaderSurfaces.add(System.identityHashCode(surface))
        }
    }

    fun getReaderForSurface(surface: Surface?): ImageReader? {
        if (surface == null) return null
        return trackedReaders[surface]
    }

    fun isImageReaderSurface(surface: Surface?): Boolean = getReaderForSurface(surface) != null

    fun install(packageName: String, classLoader: ClassLoader) {
        if (hooked) return
        hooked = true

        runCatching {
            val irClass = ImageReader::class.java

            LibXposedBridge.hookAllMethods(irClass, "newInstance", object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val reader = param.result as? ImageReader ?: return
                    if (internalSinkReaders.contains(System.identityHashCode(reader))) return
                    runCatching { trackedReaders[reader.surface] = reader }
                }
            })

            if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    val builderClass = LibXposedHelpers.findClass("android.media.ImageReader\$Builder", classLoader)
                    LibXposedBridge.hookAllMethods(builderClass, "build", object : MethodHookCallback() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val reader = param.result as? ImageReader ?: return
                            if (internalSinkReaders.contains(System.identityHashCode(reader))) return
                            runCatching { trackedReaders[reader.surface] = reader }
                        }
                    })
                }
            }

            val acquireHook = object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val image = param.result as? Image ?: return
                    val reader = param.thisObject as? ImageReader ?: return
                    if (internalSinkReaders.contains(System.identityHashCode(reader))) return

                    val cfg = RemoteConfigClient.getConfig()
                    if (!cfg.enabled || !cfg.hookImageReaderYuv) return

                    val surfaceHash = runCatching { System.identityHashCode(reader.surface) }.getOrNull() ?: return
                    if (!activeCameraReaderSurfaces.contains(surfaceHash)) {
                        return
                    }

                    prepareInjectedPlanes(image, packageName)
                }
            }

            LibXposedBridge.hookAllMethods(irClass, "acquireLatestImage", acquireHook)
            LibXposedBridge.hookAllMethods(irClass, "acquireNextImage", acquireHook)

            val planeClass = LibXposedHelpers.findClassIfExists("android.media.ImageReader\$SurfaceImage\$SurfacePlane", classLoader)
                ?: LibXposedHelpers.findClassIfExists("android.media.Image\$Plane", classLoader)
            if (planeClass != null) {
                ensurePlaneClassHooked(planeClass)
            }
        }.onFailure {
            LibXposedBridge.log("MinatiVCam ImageReaderHook install error: ${it.message}")
        }
    }

    private fun ensurePlaneClassHooked(clazz: Class<*>) {
        if (hookedPlaneClasses.add(clazz)) {
            runCatching {
                LibXposedBridge.hookAllMethods(clazz, "getBuffer", planeGetBufferHook)
            }
        }
    }

    private fun prepareInjectedPlanes(image: Image, packageName: String) {
        runCatching {
            val planes = image.planes ?: return
            if (planes.isEmpty()) return
            ensurePlaneClassHooked(planes[0].javaClass)

            val width = image.width.coerceAtLeast(2)
            val height = image.height.coerceAtLeast(2)
            VirtualFrameRenderer.startIfNeeded()

            when (image.format) {
                ImageFormat.JPEG -> {
                    val jpegBytes = VirtualFrameRenderer.getJpegFrame(width, height, 94)
                    val plane = planes[0]
                    val buf = obtainPlaneBuffer(plane, jpegBytes.size)
                    buf.clear()
                    buf.put(jpegBytes)
                    buf.flip()
                    // Write-through to original native buffer if writable & fits
                    runCatching {
                        val orig = plane.buffer
                        if (!orig.isReadOnly && orig.capacity() >= jpegBytes.size) {
                            orig.clear()
                            orig.put(jpegBytes)
                            orig.flip()
                        }
                    }
                    injectedPlaneBuffers[plane] = buf

                    RemoteConfigClient.reportHook(
                        packageName,
                        "ImageReader-JPEG",
                        "Injected JPEG photo (${width}x$height, ${jpegBytes.size / 1024} KB)",
                        "SUCCESS"
                    )
                }

                ImageFormat.YUV_420_888 -> {
                    if (planes.size >= 3) {
                        val nv21 = VirtualFrameRenderer.getNv21Frame(width, height)
                        val yPlane = planes[0]
                        val uPlane = planes[1]
                        val vPlane = planes[2]

                        val yBuf = fillYPlane(yPlane, nv21, width, height, yPlane.rowStride, yPlane.buffer.capacity())
                        val (uBuf, vBuf) = fillUvPlanes(
                            uPlane,
                            vPlane,
                            nv21,
                            width,
                            height,
                            uPlane.rowStride,
                            uPlane.pixelStride,
                            uPlane.buffer.capacity(),
                            vPlane.rowStride,
                            vPlane.pixelStride,
                            vPlane.buffer.capacity()
                        )

                        injectedPlaneBuffers[yPlane] = yBuf
                        injectedPlaneBuffers[uPlane] = uBuf
                        injectedPlaneBuffers[vPlane] = vBuf
                    }
                }
            }
        }
    }

    private fun obtainPlaneBuffer(plane: Any, requiredBytes: Int): ByteBuffer {
        val existing = injectedPlaneBuffers[plane]
        if (existing != null && existing.capacity() >= requiredBytes) {
            existing.clear()
            existing.limit(requiredBytes)
            return existing
        }
        return ByteBuffer.allocateDirect(requiredBytes)
    }

    private fun fillYPlane(plane: Any, nv21: ByteArray, w: Int, h: Int, rowStride: Int, capacity: Int): ByteBuffer {
        val size = capacity.coerceAtLeast(rowStride * h)
        val buf = obtainPlaneBuffer(plane, size)
        for (row in 0 until h) {
            val srcOffset = row * w
            val dstOffset = row * rowStride
            if (dstOffset + w <= size && srcOffset + w <= nv21.size) {
                buf.position(dstOffset)
                buf.put(nv21, srcOffset, w)
            }
        }
        buf.position(0)
        buf.limit(size)
        return buf
    }

    private fun fillUvPlanes(
        uPlane: Any,
        vPlane: Any,
        nv21: ByteArray,
        w: Int,
        h: Int,
        uRowStride: Int,
        uPixelStride: Int,
        uCap: Int,
        vRowStride: Int,
        vPixelStride: Int,
        vCap: Int
    ): Pair<ByteBuffer, ByteBuffer> {
        val cw = w / 2
        val ch = h / 2
        val uSize = uCap.coerceAtLeast(uRowStride * ch)
        val vSize = vCap.coerceAtLeast(vRowStride * ch)
        val uBuf = obtainPlaneBuffer(uPlane, uSize)
        val vBuf = obtainPlaneBuffer(vPlane, vSize)
        val ySize = w * h

        for (row in 0 until ch) {
            for (col in 0 until cw) {
                val nv21Idx = ySize + (row * cw + col) * 2
                if (nv21Idx + 1 >= nv21.size) break
                val vVal = nv21[nv21Idx]
                val uVal = nv21[nv21Idx + 1]
                val uIdx = row * uRowStride + col * uPixelStride
                val vIdx = row * vRowStride + col * vPixelStride
                if (uIdx < uSize) uBuf.put(uIdx, uVal)
                if (vIdx < vSize) vBuf.put(vIdx, vVal)
            }
        }
        uBuf.position(0)
        uBuf.limit(uSize)
        vBuf.position(0)
        vBuf.limit(vSize)
        return uBuf to vBuf
    }
}
