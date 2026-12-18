package com.example.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageWriter
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.view.Display
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import com.example.model.LivenessMotion
import com.example.model.MediaSourceType
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-target OpenGL ES 2.0 + EGL14 + EGLExt + ImageWriter Virtual Frame Engine.
 * - Applies aspect-accurate rotation (0/90/180/270), horizontal mirror, and vertical flip
 *   in normalized texture coordinates + viewport aspect scaling.
 * - Runs zero-copy GPU rendering for preview/recording surfaces and only captures CPU RGBA
 *   snapshots on demand or while an active ImageReader/Camera1 consumer is reading frames.
 */
object VirtualFrameRenderer {

    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val CPU_CONSUMER_ACTIVE_WINDOW_MS = 1500L

    private val running = AtomicBoolean(false)
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var fallbackEglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    @Volatile
    private var currentPbufW = 640
    @Volatile
    private var currentPbufH = 480
    @Volatile
    private var desiredPbufW = 640
    @Volatile
    private var desiredPbufH = 480
    private var readPixelsBuf: ByteBuffer? = null

    private val targetSurfaces = ConcurrentHashMap<Surface, EGLSurface>()
    private val pendingSurfaces = ConcurrentHashMap<Surface, Int>()
    private val imageWriters = ConcurrentHashMap<Surface, ImageWriterHolder>()

    private data class ImageWriterHolder(
        val writer: ImageWriter,
        val width: Int,
        val height: Int
    )

    private var oesProgram = 0
    private var tex2dProgram = 0
    private var oesTextureId = 0
    private var tex2dId = 0
    private var realCamOesTextureId = 0

    private var decoderSurfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private val decoderFrameReady = AtomicBoolean(false)
    private val decoderHasFirstFrame = AtomicBoolean(false)
    private val decoderTexMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private var realCamSurfaceTexture: SurfaceTexture? = null
    private var realCamSinkSurface: Surface? = null
    private val realCamFrameReady = AtomicBoolean(false)
    private val realTexMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val eglInitLatch = CountDownLatch(1)

    @Volatile
    private var cameraSensorOrientation = 90
    @Volatile
    private var cameraIsFront = false
    @Volatile
    private var cachedDisplayRotDeg = 0
    @Volatile
    private var lastDisplayRotCheckMs = 0L

    private var mediaPlayer: MediaPlayer? = null
    private var currentPfd: ParcelFileDescriptor? = null
    private var currentBridgeDs: MediaDataSource? = null
    private var lastAudioEnabled: Boolean? = null

    @Volatile
    private var actualVideoW = 0
    @Volatile
    private var actualVideoH = 0

    private var cachedBitmap: Bitmap? = null
    private var uploadedBitmapRef: Bitmap? = null
    private var cachedSourceKey: String = ""
    private var nextMediaRetryAtMs: Long = 0L
    private var frameCounter = 0L

    @Volatile
    private var lastRgbaBuffer: ByteArray? = null
    @Volatile
    private var lastRgbaWidth: Int = 640
    @Volatile
    private var lastRgbaHeight: Int = 480
    @Volatile
    private var lastRgbaUpdateTimeMs: Long = 0L
    @Volatile
    private var lastRgbaConfigVersion: Long = -1L
    @Volatile
    private var lastCpuReadTimeMs: Long = 0L

    private var rgbaPoolA: ByteArray? = null
    private var rgbaPoolB: ByteArray? = null
    private var rgbaPoolIdx = 0

    private val eglDimW = IntArray(1)
    private val eglDimH = IntArray(1)

    private val vertexCoords = floatArrayOf(
        -1f, -1f, 0f,
         1f, -1f, 0f,
        -1f,  1f, 0f,
         1f,  1f, 0f
    )
    private val texCoords = floatArrayOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f
    )
    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(vertexCoords.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertexCoords); position(0) }
    private val texBuffer: FloatBuffer = ByteBuffer.allocateDirect(texCoords.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(texCoords); position(0) }

    private val baseTexMatrix = FloatArray(16)
    private val userTexMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    fun startIfNeeded() {
        if (running.compareAndSet(false, true)) {
            val thread = HandlerThread("MinatiVCam-GL").apply { start() }
            glThread = thread
            glHandler = Handler(thread.looper)
            glHandler?.post {
                runCatching {
                    initEgl()
                    initShaders()
                }.onFailure {
                    LibXposedBridge.log("MinatiVCam GL init failed: ${it.message}")
                }
                eglInitLatch.countDown()
                scheduleNextFrame()
            }
        }
    }

    fun setCameraOrientation(sensorOrientation: Int, isFront: Boolean) {
        cameraSensorOrientation = sensorOrientation
        cameraIsFront = isFront
    }

    fun getRealCamSinkSurface(width: Int, height: Int): Surface? {
        startIfNeeded()
        runCatching { eglInitLatch.await(450, TimeUnit.MILLISECONDS) }
        val w = width.coerceIn(320, 1920)
        val h = height.coerceIn(240, 1440)
        realCamSurfaceTexture?.setDefaultBufferSize(w, h)
        return realCamSinkSurface?.takeIf { it.isValid }
    }

    fun getRealCamSurfaceTexture(width: Int, height: Int): SurfaceTexture? {
        startIfNeeded()
        runCatching { eglInitLatch.await(450, TimeUnit.MILLISECONDS) }
        val w = width.coerceIn(320, 1920)
        val h = height.coerceIn(240, 1440)
        return realCamSurfaceTexture?.also { it.setDefaultBufferSize(w, h) }
    }

    fun attachSurface(surface: Surface?) {
        if (surface == null) return
        startIfNeeded()
        glHandler?.post {
            if (targetSurfaces.containsKey(surface)) return@post
            if (!surface.isValid) {
                pendingSurfaces[surface] = 15
                return@post
            }
            bindEglWindowSurface(surface)
        }
    }

    fun requestPbufferSize(reqW: Int, reqH: Int) {
        if (reqW <= 0 || reqH <= 0) return
        val maxDim = max(reqW, reqH)
        val scale = if (maxDim > 960) 960f / maxDim else 1f
        val nw = ((reqW * scale).toInt() and 0x7FFFFFFE).coerceIn(160, 960)
        val nh = ((reqH * scale).toInt() and 0x7FFFFFFE).coerceIn(120, 960)
        desiredPbufW = nw
        desiredPbufH = nh
    }

    private fun bindEglWindowSurface(surface: Surface): Boolean {
        val cfg = eglConfig ?: return false
        if (!surface.isValid) return false
        val attribs = intArrayOf(EGL14.EGL_NONE)
        var eglSurf = runCatching {
            EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attribs, 0)
        }.getOrNull() ?: EGL14.EGL_NO_SURFACE

        if (eglSurf == EGL14.EGL_NO_SURFACE) {
            val fbCfg = fallbackEglConfig
            if (fbCfg != null && fbCfg != cfg) {
                eglSurf = runCatching {
                    EGL14.eglCreateWindowSurface(eglDisplay, fbCfg, surface, attribs, 0)
                }.getOrNull() ?: EGL14.EGL_NO_SURFACE
            }
        }

        return if (eglSurf != EGL14.EGL_NO_SURFACE) {
            targetSurfaces[surface] = eglSurf
            pendingSurfaces.remove(surface)
            true
        } else {
            LibXposedBridge.log("MinatiVCam: eglCreateWindowSurface err=0x${Integer.toHexString(EGL14.eglGetError())}")
            false
        }
    }

    fun attachYuvImageReaderSurface(surface: Surface?, width: Int, height: Int, maxImages: Int = 2) {
        if (surface == null || !surface.isValid) return
        startIfNeeded()
        glHandler?.post {
            if (!surface.isValid || imageWriters.containsKey(surface)) return@post
            val safeMax = maxImages.coerceIn(1, 2)
            runCatching {
                val writer = if (Build.VERSION.SDK_INT >= 29) {
                    runCatching {
                        ImageWriter.newInstance(surface, safeMax, ImageFormat.YUV_420_888)
                    }.getOrElse {
                        ImageWriter.newInstance(surface, safeMax)
                    }
                } else {
                    ImageWriter.newInstance(surface, safeMax)
                }
                imageWriters[surface] = ImageWriterHolder(
                    writer = writer,
                    width = width.coerceAtLeast(2),
                    height = height.coerceAtLeast(2)
                )
                LibXposedBridge.log("MinatiVCam: ImageWriter attached (${width}x$height, max=$safeMax)")
            }.onFailure {
                LibXposedBridge.log("MinatiVCam: ImageWriter attach failed: ${it.message}")
            }
        }
    }

    fun detachSurface(surface: Surface?) {
        if (surface == null) return
        glHandler?.post {
            pendingSurfaces.remove(surface)
            targetSurfaces.remove(surface)?.let { eglSurf ->
                if (eglSurf != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurf) }
                }
            }
            imageWriters.remove(surface)?.let { holder ->
                runCatching { holder.writer.close() }
            }
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return

        val primaryAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, primaryAttribs, 0, configs, 0, 1, numConfigs, 0)
        val fbConfigs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(eglDisplay, fallbackAttribs, 0, fbConfigs, 0, 1, IntArray(1), 0)
        fallbackEglConfig = fbConfigs[0]
        eglConfig = configs[0] ?: fallbackEglConfig ?: return

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        recreatePbuffer(currentPbufW, currentPbufH)
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
    }

    private fun recreatePbuffer(w: Int, h: Int) {
        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, w,
            EGL14.EGL_HEIGHT, h,
            EGL14.EGL_NONE
        )
        val newSurf = runCatching {
            EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        }.getOrNull() ?: EGL14.EGL_NO_SURFACE
        if (newSurf != EGL14.EGL_NO_SURFACE) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, pbufferSurface) }
            }
            pbufferSurface = newSurf
            currentPbufW = w
            currentPbufH = h
        }
    }

    private fun initShaders() {
        val vs = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """.trimIndent()

        val fsOes = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        val fs2d = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        oesProgram = buildProgram(vs, fsOes)
        tex2dProgram = buildProgram(vs, fs2d)

        val textures = IntArray(3)
        GLES20.glGenTextures(3, textures, 0)
        oesTextureId = textures[0]
        tex2dId = textures[1]
        realCamOesTextureId = textures[2]

        listOf(oesTextureId, realCamOesTextureId).forEach { id ->
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2dId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        decoderSurfaceTexture = SurfaceTexture(oesTextureId).also { st ->
            st.setDefaultBufferSize(1280, 720)
            st.setOnFrameAvailableListener({
                decoderFrameReady.set(true)
                decoderHasFirstFrame.set(true)
            }, glHandler)
            decoderSurface = Surface(st)
        }

        realCamSurfaceTexture = SurfaceTexture(realCamOesTextureId).also { st ->
            st.setDefaultBufferSize(1280, 720)
            st.setOnFrameAvailableListener({
                realCamFrameReady.set(true)
            }, glHandler)
            realCamSinkSurface = Surface(st)
        }
    }

    private fun scheduleNextFrame() {
        if (!running.get()) return
        val startMs = SystemClock.uptimeMillis()
        val cfg = RemoteConfigClient.getConfig()
        val fps = cfg.targetFps.coerceIn(15, 60)
        val delayMs = (1000L / fps).coerceAtLeast(16L)

        runCatching {
            processPendingSurfaces()
            if (cfg.enabled) {
                renderStep(cfg, forceCpuSnapshot = false)
            } else if (targetSurfaces.isNotEmpty() || imageWriters.isNotEmpty() || isCpuConsumerActive()) {
                renderRealCameraPassthrough(cfg, forceCpuSnapshot = false)
            }
        }.onFailure {
            LibXposedBridge.log("MinatiVCam render loop error: ${it.message}")
        }

        val elapsed = SystemClock.uptimeMillis() - startMs
        val nextDelay = (delayMs - elapsed).coerceAtLeast(1L)
        glHandler?.postDelayed(::scheduleNextFrame, nextDelay)
    }

    private fun isCpuConsumerActive(): Boolean {
        return imageWriters.isNotEmpty() ||
            (SystemClock.uptimeMillis() - lastCpuReadTimeMs) < CPU_CONSUMER_ACTIVE_WINDOW_MS
    }

    private fun processPendingSurfaces() {
        if (pendingSurfaces.isEmpty()) return
        val it = pendingSurfaces.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val surf = entry.key
            val remaining = entry.value
            if (surf.isValid && bindEglWindowSurface(surf)) {
                it.remove()
            } else if (remaining <= 1) {
                it.remove()
            } else {
                entry.setValue(remaining - 1)
            }
        }
    }

    private fun renderStep(cfg: VirtualCamConfig, forceCpuSnapshot: Boolean) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return

        ensureMediaSource(cfg)
        frameCounter++

        val isVideoOrStream = cfg.sourceType == MediaSourceType.VIDEO || cfg.sourceType == MediaSourceType.STREAM
        val useOes: Boolean
        val activeTexId: Int

        if (desiredPbufW != currentPbufW || desiredPbufH != currentPbufH) {
            recreatePbuffer(desiredPbufW, desiredPbufH)
        }
        val pbW = currentPbufW
        val pbH = currentPbufH

        val needCpuSnapshot = forceCpuSnapshot ||
            imageWriters.isNotEmpty() ||
            (SystemClock.uptimeMillis() - lastCpuReadTimeMs) < CPU_CONSUMER_ACTIVE_WINDOW_MS ||
            (cfg.sourceType == MediaSourceType.IMAGE && (lastRgbaBuffer == null || lastRgbaConfigVersion != cfg.configVersion))

        if (isVideoOrStream) {
            if (decoderFrameReady.compareAndSet(true, false)) {
                if (EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
                    runCatching {
                        decoderSurfaceTexture?.updateTexImage()
                        decoderSurfaceTexture?.getTransformMatrix(decoderTexMatrix)
                    }
                }
            }
            if (decoderHasFirstFrame.get()) {
                useOes = true
                activeTexId = oesTextureId
            } else {
                return
            }
        } else {
            useOes = false
            activeTexId = tex2dId

            val bmp = if (cfg.sourceType == MediaSourceType.IMAGE) {
                cachedBitmap ?: return
            } else {
                generateStudioTestPattern(pbW, pbH, frameCounter)
            }
            val shouldUpload = cfg.sourceType == MediaSourceType.TEST_PATTERN || uploadedBitmapRef !== bmp
            if (shouldUpload && EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2dId)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                if (cfg.sourceType == MediaSourceType.IMAGE) {
                    uploadedBitmapRef = bmp
                }
            }
            if (cfg.sourceType == MediaSourceType.TEST_PATTERN) {
                bmp.recycle()
            }
        }

        if (needCpuSnapshot && EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            computeTransformMatrices(cfg, isVideoOrStream, pbW, pbH)
            drawQuad(useOes, activeTexId, pbW, pbH)
            capturePbufferRgba(pbW, pbH, cfg.configVersion)
        }

        if (imageWriters.isNotEmpty()) {
            pushFramesToImageWriters()
        }

        if (targetSurfaces.isEmpty()) return

        val ptsNs = System.nanoTime()
        val iterator = targetSurfaces.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val surface = entry.key
            val eglSurf = entry.value
            if (!surface.isValid) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurf) }
                iterator.remove()
                continue
            }
            val rendered = runCatching {
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)) {
                    return@runCatching false
                }
                EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_WIDTH, eglDimW, 0)
                EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_HEIGHT, eglDimH, 0)
                val w = eglDimW[0].coerceAtLeast(1)
                val h = eglDimH[0].coerceAtLeast(1)
                computeTransformMatrices(cfg, isVideoOrStream, w, h)
                drawQuad(useOes, activeTexId, w, h)
                runCatching { EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurf, ptsNs) }
                EGL14.eglSwapBuffers(eglDisplay, eglSurf)
            }.getOrDefault(false)

            if (!rendered && !surface.isValid) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurf) }
                iterator.remove()
            }
        }
    }

    private fun renderRealCameraPassthrough(cfg: VirtualCamConfig, forceCpuSnapshot: Boolean) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return

        if (realCamFrameReady.compareAndSet(true, false)) {
            if (EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
                runCatching {
                    realCamSurfaceTexture?.updateTexImage()
                    realCamSurfaceTexture?.getTransformMatrix(realTexMatrix)
                }
            }
        }

        System.arraycopy(realTexMatrix, 0, texMatrix, 0, 16)
        val pbW = currentPbufW
        val pbH = currentPbufH
        val needCpuSnapshot = forceCpuSnapshot ||
            imageWriters.isNotEmpty() ||
            (SystemClock.uptimeMillis() - lastCpuReadTimeMs) < CPU_CONSUMER_ACTIVE_WINDOW_MS

        if (needCpuSnapshot && EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            Matrix.setIdentityM(mvpMatrix, 0)
            drawQuad(true, realCamOesTextureId, pbW, pbH)
            capturePbufferRgba(pbW, pbH, cfg.configVersion)
        }
        if (imageWriters.isNotEmpty()) {
            pushFramesToImageWriters()
        }

        if (targetSurfaces.isEmpty()) return

        val ptsNs = System.nanoTime()
        val iterator = targetSurfaces.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val surface = entry.key
            val eglSurf = entry.value
            if (!surface.isValid) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurf) }
                iterator.remove()
                continue
            }
            val rendered = runCatching {
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)) {
                    return@runCatching false
                }
                EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_WIDTH, eglDimW, 0)
                EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_HEIGHT, eglDimH, 0)
                val w = eglDimW[0].coerceAtLeast(1)
                val h = eglDimH[0].coerceAtLeast(1)

                Matrix.setIdentityM(mvpMatrix, 0)
                if (h > w) {
                    val rot = if (cameraSensorOrientation != 0) cameraSensorOrientation else 90
                    if (cameraIsFront) {
                        Matrix.scaleM(mvpMatrix, 0, -1f, 1f, 1f)
                    }
                    Matrix.rotateM(mvpMatrix, 0, -rot.toFloat(), 0f, 0f, 1f)
                }
                drawQuad(true, realCamOesTextureId, w, h)
                runCatching { EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurf, ptsNs) }
                EGL14.eglSwapBuffers(eglDisplay, eglSurf)
            }.getOrDefault(false)

            if (!rendered && !surface.isValid) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurf) }
                iterator.remove()
            }
        }
    }

    private fun pushFramesToImageWriters() {
        val tsNanos = SystemClock.elapsedRealtimeNanos()
        val it = imageWriters.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val surf = entry.key
            val holder = entry.value
            if (!surf.isValid) {
                runCatching { holder.writer.close() }
                it.remove()
                continue
            }
            runCatching {
                val img: Image = holder.writer.dequeueInputImage() ?: return@runCatching
                val w = img.width.coerceAtLeast(2)
                val h = img.height.coerceAtLeast(2)
                val planes = img.planes
                if (planes != null && planes.size >= 3) {
                    val nv21 = getNv21Frame(w, h)
                    writeNv21ToYuvImage(nv21, w, h, planes)
                }
                img.timestamp = tsNanos
                holder.writer.queueInputImage(img)
            }
        }
    }

    private fun writeNv21ToYuvImage(nv21: ByteArray, w: Int, h: Int, planes: Array<Image.Plane>) {
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuf = yPlane.buffer
        val yStride = yPlane.rowStride
        for (row in 0 until h) {
            val srcPos = row * w
            val dstPos = row * yStride
            if (dstPos + w <= yBuf.capacity() && srcPos + w <= nv21.size) {
                yBuf.position(dstPos)
                yBuf.put(nv21, srcPos, w)
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride
        val cw = w / 2
        val ch = h / 2
        val ySize = w * h

        for (row in 0 until ch) {
            for (col in 0 until cw) {
                val nvIdx = ySize + (row * cw + col) * 2
                if (nvIdx + 1 >= nv21.size) break
                val vVal = nv21[nvIdx]
                val uVal = nv21[nvIdx + 1]
                val uIdx = row * uRowStride + col * uPixStride
                val vIdx = row * vRowStride + col * vPixStride
                if (uIdx < uBuf.capacity()) uBuf.put(uIdx, uVal)
                if (vIdx < vBuf.capacity()) vBuf.put(vIdx, vVal)
            }
        }
    }

    private fun drawQuad(isOes: Boolean, texId: Int, targetW: Int, targetH: Int) {
        GLES20.glViewport(0, 0, targetW, targetH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val prog = if (isOes) oesProgram else tex2dProgram
        GLES20.glUseProgram(prog)

        val posLoc = GLES20.glGetAttribLocation(prog, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(prog, "aTexCoord")
        val mvpLoc = GLES20.glGetUniformLocation(prog, "uMvpMatrix")
        val texMatLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")
        val samplerLoc = GLES20.glGetUniformLocation(prog, "sTexture")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (isOes) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        }
        GLES20.glUniform1i(samplerLoc, 0)
        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(texMatLoc, 1, false, texMatrix, 0)

        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun computeTransformMatrices(
        cfg: VirtualCamConfig,
        isVideoOrStream: Boolean,
        targetW: Int,
        targetH: Int
    ) {
        val rot = ((cfg.effectiveRotationDegrees() % 360) + 360) % 360

        val rawW = when {
            isVideoOrStream && actualVideoW > 0 -> actualVideoW
            cfg.sourceType == MediaSourceType.IMAGE && cachedBitmap != null && !cachedBitmap!!.isRecycled -> cachedBitmap!!.width
            cfg.sourceType == MediaSourceType.TEST_PATTERN -> currentPbufW
            else -> cfg.mediaWidth
        }.coerceAtLeast(1)

        val rawH = when {
            isVideoOrStream && actualVideoH > 0 -> actualVideoH
            cfg.sourceType == MediaSourceType.IMAGE && cachedBitmap != null && !cachedBitmap!!.isRecycled -> cachedBitmap!!.height
            cfg.sourceType == MediaSourceType.TEST_PATTERN -> currentPbufH
            else -> cfg.mediaHeight
        }.coerceAtLeast(1)

        val effW = (if (rot == 90 || rot == 270) rawH else rawW).toFloat()
        val effH = (if (rot == 90 || rot == 270) rawW else rawH).toFloat()
        val srcAspect = effW / effH
        val dstAspect = targetW.toFloat() / targetH.toFloat()

        val live = LivenessMotion.sample(cfg.livenessEnabled, cfg.livenessSpeed)
        val screenOffX = (cfg.panOffsetX + live.offsetX).coerceIn(-0.48f, 0.48f)
        val screenOffY = (cfg.panOffsetY + live.offsetY).coerceIn(-0.48f, 0.48f)
        val (bufOffX, bufOffY) = screenOffsetToBufferOffset(screenOffX, screenOffY, targetW, targetH)
        val zoom = cfg.zoomLevel.coerceIn(0.5f, 3.0f) * live.zoom

        var sx = 1f
        var sy = 1f
        when (cfg.scaleMode) {
            ScaleMode.CENTER_CROP -> {
                if (srcAspect > dstAspect) sx = srcAspect / dstAspect else sy = dstAspect / srcAspect
            }
            ScaleMode.FIT_CENTER -> {
                if (srcAspect > dstAspect) sy = dstAspect / srcAspect else sx = srcAspect / dstAspect
            }
            ScaleMode.STRETCH -> Unit
        }
        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.translateM(mvpMatrix, 0, bufOffX * 2f, bufOffY * 2f, 0f)
        Matrix.scaleM(mvpMatrix, 0, sx * zoom, sy * zoom, 1f)

        // Build userTexMatrix in upright [0,1]x[0,1] coordinate space:
        // inverse of (MirrorFlip_screen * Rotate_CW(rot + tilt)) = Rotate_CCW(rot + tilt) * MirrorFlip_screen
        Matrix.setIdentityM(userTexMatrix, 0)
        val totalRot = rot.toFloat() + live.tiltDeg
        if (totalRot != 0f || cfg.mirrorHorizontal || cfg.flipVertical) {
            Matrix.translateM(userTexMatrix, 0, 0.5f, 0.5f, 0f)
            if (totalRot != 0f) {
                Matrix.rotateM(userTexMatrix, 0, totalRot, 0f, 0f, 1f)
            }
            if (cfg.mirrorHorizontal || cfg.flipVertical) {
                Matrix.scaleM(
                    userTexMatrix,
                    0,
                    if (cfg.mirrorHorizontal) -1f else 1f,
                    if (cfg.flipVertical) -1f else 1f,
                    1f
                )
            }
            Matrix.translateM(userTexMatrix, 0, -0.5f, -0.5f, 0f)
        }

        if (isVideoOrStream) {
            System.arraycopy(decoderTexMatrix, 0, baseTexMatrix, 0, 16)
        } else {
            Matrix.setIdentityM(baseTexMatrix, 0)
            Matrix.translateM(baseTexMatrix, 0, 0f, 1f, 0f)
            Matrix.scaleM(baseTexMatrix, 0, 1f, -1f, 1f)
        }
        Matrix.multiplyMM(texMatrix, 0, baseTexMatrix, 0, userTexMatrix, 0)
    }

    private fun screenOffsetToBufferOffset(
        screenX: Float,
        screenY: Float,
        targetW: Int,
        targetH: Int
    ): Pair<Float, Float> {
        // Portrait EGL SurfaceView targets do not undergo camera sensor->display rotation.
        if (targetH > targetW) {
            return screenX to screenY
        }
        val displayDeg = readDisplayRotationDegrees()
        val sensor = ((cameraSensorOrientation % 360) + 360) % 360
        val totalCw = if (cameraIsFront) {
            (sensor + displayDeg) % 360
        } else {
            (sensor - displayDeg + 360) % 360
        }
        val unmirroredX = if (cameraIsFront) -screenX else screenX
        val unmirroredY = screenY
        return when (totalCw) {
            90 -> -unmirroredY to unmirroredX
            180 -> -unmirroredX to -unmirroredY
            270 -> unmirroredY to -unmirroredX
            else -> unmirroredX to unmirroredY
        }
    }

    private fun readDisplayRotationDegrees(): Int {
        val now = SystemClock.uptimeMillis()
        if ((now - lastDisplayRotCheckMs) < 350L) {
            return cachedDisplayRotDeg
        }
        lastDisplayRotCheckMs = now
        val deg = runCatching {
            val ctx = RemoteConfigClient.resolveContext() ?: return@runCatching cachedDisplayRotDeg
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            when (dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        }.getOrDefault(cachedDisplayRotDeg)
        cachedDisplayRotDeg = deg
        return deg
    }

    private fun ensureMediaSource(cfg: VirtualCamConfig) {
        val key = "${cfg.sourceType}|${cfg.mediaPath}|${cfg.streamUrl}"
        val now = System.currentTimeMillis()
        val needsRetry = when (cfg.sourceType) {
            MediaSourceType.VIDEO -> mediaPlayer == null
            MediaSourceType.STREAM -> cfg.streamUrl.isNotBlank() && mediaPlayer == null
            MediaSourceType.IMAGE -> cachedBitmap == null
            MediaSourceType.TEST_PATTERN -> false
        }
        if (key == cachedSourceKey && (!needsRetry || now < nextMediaRetryAtMs)) {
            if (lastAudioEnabled != cfg.audioEnabled) {
                val vol = if (cfg.audioEnabled) 1f else 0f
                runCatching { mediaPlayer?.setVolume(vol, vol) }
                lastAudioEnabled = cfg.audioEnabled
            }
            return
        }
        cachedSourceKey = key
        nextMediaRetryAtMs = now + 1500L

        releaseMediaPlayer()
        decoderHasFirstFrame.set(false)
        decoderFrameReady.set(false)
        actualVideoW = 0
        actualVideoH = 0
        lastAudioEnabled = cfg.audioEnabled
        uploadedBitmapRef = null
        cachedBitmap?.recycle()
        cachedBitmap = null
        lastRgbaConfigVersion = -1L

        decoderSurfaceTexture?.setDefaultBufferSize(
            cfg.mediaWidth.coerceIn(320, 1920),
            cfg.mediaHeight.coerceIn(240, 1080)
        )

        when (cfg.sourceType) {
            MediaSourceType.VIDEO -> {
                val pfd = RemoteConfigClient.openMediaFd(cfg.mediaPath)
                if (pfd != null) {
                    startVideoFromFd(pfd, cfg.audioEnabled)
                } else {
                    startVideoFromBridge(cfg.audioEnabled)
                }
            }
            MediaSourceType.STREAM -> {
                if (cfg.streamUrl.isBlank()) return
                val player = MediaPlayer()
                runCatching {
                    player.setSurface(decoderSurface)
                    player.setDataSource(cfg.streamUrl)
                    startLoopingPlayer(player, cfg.audioEnabled)
                }.onFailure {
                    runCatching { player.release() }
                }
            }
            MediaSourceType.IMAGE -> {
                val pfd = RemoteConfigClient.openMediaFd(cfg.mediaPath)
                if (pfd != null) {
                    runCatching {
                        pfd.use {
                            cachedBitmap = BitmapFactory.decodeFileDescriptor(it.fileDescriptor)
                        }
                    }
                } else {
                    RemoteConfigClient.readImageBytesViaBridge()?.let { bytes ->
                        cachedBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                }
            }
            MediaSourceType.TEST_PATTERN -> Unit
        }
    }

    private fun startVideoFromFd(pfd: ParcelFileDescriptor, audioEnabled: Boolean) {
        val player = MediaPlayer()
        currentPfd = pfd
        runCatching {
            player.setSurface(decoderSurface)
            player.setDataSource(pfd.fileDescriptor)
            player.setOnErrorListener { _, what, extra ->
                LibXposedBridge.log("MinatiVCam FD MediaPlayer error ($what/$extra), retrying via Bridge")
                releaseMediaPlayer()
                startVideoFromBridge(audioEnabled)
                true
            }
            startLoopingPlayer(player, audioEnabled)
        }.onFailure {
            runCatching { player.release() }
            startVideoFromBridge(audioEnabled)
        }
    }

    private fun startVideoFromBridge(audioEnabled: Boolean) {
        val ds = RemoteConfigClient.openBridgeDataSource()
        if (ds == null) {
            LibXposedBridge.log("MinatiVCam: Neither FD nor 127.0.0.1 Bridge available for video")
            return
        }
        val player = MediaPlayer()
        currentBridgeDs = ds
        runCatching {
            player.setSurface(decoderSurface)
            player.setDataSource(ds)
            player.setOnErrorListener { _, what, extra ->
                LibXposedBridge.log("MinatiVCam Bridge MediaPlayer error ($what/$extra)")
                true
            }
            startLoopingPlayer(player, audioEnabled)
        }.onFailure {
            runCatching { player.release() }
            LibXposedBridge.log("MinatiVCam Bridge MediaPlayer exception: ${it.message}")
        }
    }

    private fun startLoopingPlayer(player: MediaPlayer, audioEnabled: Boolean) {
        player.isLooping = true
        val vol = if (audioEnabled) 1f else 0f
        player.setVolume(vol, vol)
        player.setOnVideoSizeChangedListener { _, vw, vh ->
            if (vw > 0 && vh > 0) {
                actualVideoW = vw
                actualVideoH = vh
            }
        }
        player.setOnPreparedListener { it.start() }
        player.prepareAsync()
        mediaPlayer = player
    }

    private fun releaseMediaPlayer() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { currentPfd?.close() }
        currentPfd = null
        runCatching { currentBridgeDs?.close() }
        currentBridgeDs = null
    }

    private fun obtainRgbaBackBuffer(needed: Int): ByteArray {
        rgbaPoolIdx = 1 - rgbaPoolIdx
        val cur = if (rgbaPoolIdx == 0) rgbaPoolA else rgbaPoolB
        val out = if (cur != null && cur.size == needed) cur else ByteArray(needed)
        if (rgbaPoolIdx == 0) rgbaPoolA = out else rgbaPoolB = out
        return out
    }

    private fun capturePbufferRgba(w: Int, h: Int, configVersion: Long) {
        val needed = w * h * 4
        val buf = readPixelsBuf?.takeIf { it.capacity() >= needed }?.also { it.clear() }
            ?: ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also { readPixelsBuf = it }
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        val bytes = obtainRgbaBackBuffer(needed)
        buf.rewind()
        buf.get(bytes)
        lastRgbaWidth = w
        lastRgbaHeight = h
        lastRgbaBuffer = bytes
        lastRgbaUpdateTimeMs = SystemClock.uptimeMillis()
        lastRgbaConfigVersion = configVersion
    }

    private fun ensureFreshRgbaSnapshotIfNeeded() {
        val now = SystemClock.uptimeMillis()
        lastCpuReadTimeMs = now
        val cfg = RemoteConfigClient.getConfig()
        val isStale = lastRgbaBuffer == null ||
            lastRgbaConfigVersion != cfg.configVersion ||
            (now - lastRgbaUpdateTimeMs) > 100L
        if (!isStale) return

        val handler = glHandler ?: return
        if (Thread.currentThread() === glThread) {
            if (cfg.enabled) {
                renderStep(cfg, forceCpuSnapshot = true)
            } else {
                renderRealCameraPassthrough(cfg, forceCpuSnapshot = true)
            }
            return
        }

        val latch = CountDownLatch(1)
        val posted = handler.postAtFrontOfQueue {
            try {
                val latestCfg = RemoteConfigClient.getConfig()
                if (latestCfg.enabled) {
                    renderStep(latestCfg, forceCpuSnapshot = true)
                } else {
                    renderRealCameraPassthrough(latestCfg, forceCpuSnapshot = true)
                }
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(75, TimeUnit.MILLISECONDS) }
        }
    }

    fun getNv21Frame(reqWidth: Int, reqHeight: Int): ByteArray {
        ensureFreshRgbaSnapshotIfNeeded()
        val w = reqWidth.coerceAtLeast(2)
        val h = reqHeight.coerceAtLeast(2)
        val rgba = lastRgbaBuffer
        val srcW = lastRgbaWidth
        val srcH = lastRgbaHeight
        val nv21 = ByteArray(w * h * 3 / 2)

        if (rgba == null || srcW <= 0 || srcH <= 0 || rgba.size < srcW * srcH * 4) {
            val bmp = cachedBitmap
            if (bmp != null && !bmp.isRecycled) {
                return encodeBitmapToNv21(bmp, w, h, RemoteConfigClient.getConfig())
            }
            java.util.Arrays.fill(nv21, 0, w * h, 24.toByte())
            java.util.Arrays.fill(nv21, w * h, nv21.size, 128.toByte())
            return nv21
        }

        val ySize = w * h
        var yIndex = 0
        var uvIndex = ySize

        for (j in 0 until h) {
            val sy = (j * srcH / h).coerceIn(0, srcH - 1)
            val flippedSy = srcH - 1 - sy
            for (i in 0 until w) {
                val sx = (i * srcW / w).coerceIn(0, srcW - 1)
                val offset = (flippedSy * srcW + sx) * 4
                val r = rgba[offset].toInt() and 0xFF
                val g = rgba[offset + 1].toInt() and 0xFF
                val b = rgba[offset + 2].toInt() and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                nv21[yIndex++] = y.coerceIn(0, 255).toByte()

                if ((j and 1) == 0 && (i and 1) == 0 && uvIndex + 1 < nv21.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    nv21[uvIndex++] = v.coerceIn(0, 255).toByte()
                    nv21[uvIndex++] = u.coerceIn(0, 255).toByte()
                }
            }
        }
        return nv21
    }

    private fun encodeBitmapToNv21(bmp: Bitmap, w: Int, h: Int, cfg: VirtualCamConfig): ByteArray {
        val rot = ((cfg.effectiveRotationDegrees() % 360) + 360) % 360
        val transformed: Bitmap = if (rot != 0 || cfg.mirrorHorizontal || cfg.flipVertical) {
            val m = android.graphics.Matrix()
            if (rot != 0) m.postRotate(rot.toFloat())
            if (cfg.mirrorHorizontal || cfg.flipVertical) {
                m.postScale(
                    if (cfg.mirrorHorizontal) -1f else 1f,
                    if (cfg.flipVertical) -1f else 1f
                )
            }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        } else {
            bmp
        }
        val scaled = if (transformed.width == w && transformed.height == h) {
            transformed
        } else {
            Bitmap.createScaledBitmap(transformed, w, h, true)
        }
        val argb = IntArray(w * h)
        scaled.getPixels(argb, 0, w, 0, 0, w, h)
        if (scaled !== transformed) scaled.recycle()
        if (transformed !== bmp) transformed.recycle()

        val nv21 = ByteArray(w * h * 3 / 2)
        var yIdx = 0
        var uvIdx = w * h
        for (j in 0 until h) {
            for (i in 0 until w) {
                val px = argb[j * w + i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                nv21[yIdx++] = y.coerceIn(0, 255).toByte()
                if ((j and 1) == 0 && (i and 1) == 0 && uvIdx + 1 < nv21.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    nv21[uvIdx++] = v.coerceIn(0, 255).toByte()
                    nv21[uvIdx++] = u.coerceIn(0, 255).toByte()
                }
            }
        }
        return nv21
    }

    fun getJpegFrame(reqWidth: Int, reqHeight: Int, quality: Int = 92): ByteArray {
        val w = reqWidth.coerceAtLeast(64)
        val h = reqHeight.coerceAtLeast(64)
        val nv21 = getNv21Frame(w, h)
        val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }

    private fun generateStudioTestPattern(w: Int, h: Int, frame: Long): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val barColors = intArrayOf(
            Color.rgb(18, 28, 46),
            Color.rgb(6, 214, 160),
            Color.rgb(34, 211, 238),
            Color.rgb(59, 130, 246),
            Color.rgb(16, 185, 129),
            Color.rgb(15, 23, 42)
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val barW = w.toFloat() / barColors.size
        barColors.forEachIndexed { idx, col ->
            paint.color = col
            paint.alpha = 70
            canvas.drawRect(idx * barW, 0f, (idx + 1) * barW, h.toFloat(), paint)
        }
        paint.alpha = 255
        paint.color = Color.rgb(9, 13, 22)
        canvas.drawRect(24f, h * 0.25f, w - 24f, h * 0.75f, paint)

        paint.color = Color.rgb(34, 211, 238)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        canvas.drawRect(24f, h * 0.25f, w - 24f, h * 0.75f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = min(w, h) * 0.08f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("MINATI VCAM • VIRTUAL FEED", w / 2f, h * 0.46f, paint)

        paint.color = Color.rgb(6, 214, 160)
        paint.textSize = min(w, h) * 0.048f
        canvas.drawText("Dev: @professorminati • Frame #$frame", w / 2f, h * 0.58f, paint)

        val dotX = ((frame * 14) % max(1, w - 80)).toFloat() + 40f
        paint.color = Color.rgb(34, 211, 238)
        canvas.drawCircle(dotX, h * 0.68f, 8f, paint)
        return bmp
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }
}
