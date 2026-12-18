package com.example.xposed

import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.util.Size
import android.view.Surface
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * System-level Camera2 / CameraX / Snapchat / WebRTC / KYC Hook Engine (Android 12 - 17).
 * - Preserves Java JPEG & YUV_420_888 ImageReaders on cameraserver so shutter callbacks,
 *   TotalCaptureResult SENSOR_TIMESTAMP matching, and OnImageAvailableListener fire natively
 *   while ImageReaderHookEngine injects virtual frames.
 * - Unblocks 3A (AF/AE/AWB) pre-capture triggers so KYC photo click never hangs.
 * - Selects verified hardware-supported landscape sizes from StreamConfigurationMap for drain sinks
 *   so Portrait videos/photos never trigger onConfigureFailed() in Snapchat or KYC apps.
 */
object Camera2HookEngine {

    private data class DrainSpec(val surface: Surface, val width: Int, val height: Int, val format: Int)

    private val dummySurfaces = Collections.synchronizedSet(HashSet<Surface>())
    private val realToDrainMap = Collections.synchronizedMap(WeakHashMap<Surface, DrainSpec>())
    private val cameraPreviewSizes = ConcurrentHashMap<String, Size>()
    private val cameraOrientations = ConcurrentHashMap<String, Pair<Int, Boolean>>()

    @Volatile
    private var primaryRealCamOwner: Surface? = null

    @Volatile
    private var lastCameraId: String = "0"

    @Volatile
    private var hooked = false

    fun install(packageName: String, classLoader: ClassLoader) {
        if (hooked) return
        hooked = true

        runCatching { hookCameraManager(packageName, classLoader) }
        runCatching { hookCameraDeviceImpl(packageName, classLoader) }
        runCatching { hookOutputConfigurationDeferred(packageName) }
        runCatching { hookCaptureRequestBuilder(packageName) }
        runCatching { hookCaptureResult3A() }
        runCatching { hookCaptureSessionImpl(packageName, classLoader) }
    }

    private fun isEngineArmed(): Boolean = RemoteConfigClient.getConfig().enabled

    private fun shouldRedirectNow(): Boolean {
        return RemoteConfigClient.getConfig().enabled
    }

    private fun hookCameraManager(packageName: String, classLoader: ClassLoader) {
        runCatching {
            val cmClass = LibXposedHelpers.findClass("android.hardware.camera2.CameraManager", classLoader)

            LibXposedBridge.hookAllMethods(cmClass, "getCameraCharacteristics", object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val camId = param.args.firstOrNull() as? String ?: return
                    val chars = param.result as? CameraCharacteristics ?: return
                    cacheSupportedPreviewSize(camId, chars)
                    if (camId == lastCameraId) {
                        cameraOrientations[camId]?.let { (orient, isFront) ->
                            VirtualFrameRenderer.setCameraOrientation(orient, isFront)
                        }
                    }
                }
            })

            val openHook = object : MethodHookCallback() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cameraId = param.args.firstOrNull() as? String ?: "0"
                    lastCameraId = cameraId
                    if (!cameraOrientations.containsKey(cameraId)) {
                        runCatching {
                            val cm = param.thisObject as? android.hardware.camera2.CameraManager
                            val chars = cm?.getCameraCharacteristics(cameraId)
                            if (chars != null) cacheSupportedPreviewSize(cameraId, chars)
                        }
                    }
                    cameraOrientations[cameraId]?.let { (orient, isFront) ->
                        VirtualFrameRenderer.setCameraOrientation(orient, isFront)
                    }
                    if (!isEngineArmed()) return
                    VirtualFrameRenderer.startIfNeeded()
                    RemoteConfigClient.reportHook(
                        packageName,
                        "Camera2",
                        "CameraManager.openCamera(id=$cameraId) intercepted",
                        "INFO"
                    )
                }
            }
            LibXposedBridge.hookAllMethods(cmClass, "openCamera", openHook)
            LibXposedBridge.hookAllMethods(cmClass, "openCameraForUid", openHook)
        }
    }

    private fun cacheSupportedPreviewSize(camId: String, chars: CameraCharacteristics) {
        runCatching {
            val orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
            cameraOrientations[camId] = orient to (facing == CameraCharacteristics.LENS_FACING_FRONT)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return
            val preferred = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes.firstOrNull { it.width == 640 && it.height == 480 }
                ?: sizes.firstOrNull { it.width in 640..1920 && it.width >= it.height }
                ?: sizes.firstOrNull()
            if (preferred != null) {
                cameraPreviewSizes[camId] = preferred
            }
        }
    }

    private fun pickSafeHardwareSize(requestedW: Int, requestedH: Int): Size {
        // Real camera HALs require landscape StreamConfigurationMap dimensions (e.g. 1280x720 or 640x480)
        if (requestedW in 320..1920 && requestedH in 240..1440 && requestedW >= requestedH) {
            return Size(requestedW, requestedH)
        }
        return cameraPreviewSizes[lastCameraId] ?: Size(640, 480)
    }

    private fun hookCameraDeviceImpl(packageName: String, classLoader: ClassLoader) {
        val deviceImplClass = LibXposedHelpers.findClassIfExists(
            "android.hardware.camera2.impl.CameraDeviceImpl",
            classLoader
        ) ?: return

        LibXposedBridge.hookAllMethods(deviceImplClass, "createCaptureSession", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val cfg = RemoteConfigClient.getConfig()

                if (param.args.isNotEmpty() && param.args[0] is List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    val origSurfaces = param.args[0] as List<Surface>
                    param.args[0] = swapSurfaceList(origSurfaces, packageName, "Camera2-List")
                } else if (Build.VERSION.SDK_INT >= 28 && param.args.isNotEmpty() && param.args[0] is SessionConfiguration) {
                    if (!cfg.hookCamera2SessionConfig) return
                    val sessionConfig = param.args[0] as SessionConfiguration
                    sessionConfig.outputConfigurations.forEach { oc ->
                        hijackOutputConfiguration(oc, packageName, "Camera2-SessionCfg")
                    }
                }
            }
        })

        val outputCfgHook = object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.hookCamera2SessionConfig) return
                param.args.forEach { arg ->
                    if (arg is List<*>) {
                        arg.filterIsInstance<OutputConfiguration>().forEach { oc ->
                            hijackOutputConfiguration(oc, packageName, "Camera2-OutCfg")
                        }
                    }
                }
            }
        }
        LibXposedBridge.hookAllMethods(deviceImplClass, "createCaptureSessionByOutputConfigurations", outputCfgHook)
        LibXposedBridge.hookAllMethods(deviceImplClass, "createReprocessableCaptureSessionByConfigurations", outputCfgHook)

        LibXposedBridge.hookAllMethods(deviceImplClass, "createReprocessableCaptureSession", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                if (param.args.size > 1 && param.args[1] is List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    val orig = param.args[1] as List<Surface>
                    param.args[1] = swapSurfaceList(orig, packageName, "Camera2-Reproc")
                }
            }
        })

        LibXposedBridge.hookAllMethods(deviceImplClass, "createConstrainedHighSpeedCaptureSession", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                if (param.args.isNotEmpty() && param.args[0] is List<*>) {
                    @Suppress("UNCHECKED_CAST")
                    val orig = param.args[0] as List<Surface>
                    param.args[0] = swapSurfaceList(orig, packageName, "Camera2-HighSpeed")
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 31) {
            LibXposedBridge.hookAllMethods(deviceImplClass, "createExtensionSession", object : MethodHookCallback() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEngineArmed()) return
                    val cfg = RemoteConfigClient.getConfig()
                    if (!cfg.hookCamera2SessionConfig) return
                    val extConfig = param.args.firstOrNull() ?: return
                    runCatching {
                        val outputs = LibXposedHelpers.callMethod(extConfig, "getOutputConfigurations") as? List<*>
                        outputs?.filterIsInstance<OutputConfiguration>()?.forEach { oc ->
                            hijackOutputConfiguration(oc, packageName, "Camera2-Ext")
                        }
                    }
                }
            })
        }

        LibXposedBridge.hookAllMethods(deviceImplClass, "close", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching {
                    val realSurfaces = realToDrainMap.keys.toList()
                    realSurfaces.forEach { VirtualFrameRenderer.detachSurface(it) }
                    realToDrainMap.clear()
                    primaryRealCamOwner = null
                }
            }
        })
    }

    private fun hookOutputConfigurationDeferred(packageName: String) {
        if (Build.VERSION.SDK_INT < 26) return
        LibXposedBridge.hookAllMethods(OutputConfiguration::class.java, "addSurface", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val realSurface = param.args.firstOrNull() as? Surface ?: return
                if (dummySurfaces.contains(realSurface)) return
                if (shouldKeepJavaImageReaderSurface(realSurface, packageName, "Deferred-Reader")) return

                val oc = param.thisObject as? OutputConfiguration ?: return
                val (w, h, fmt) = readOutputConfigGeometry(oc)
                val safeFmt = if (fmt == ImageFormat.YUV_420_888 || fmt == ImageFormat.JPEG) fmt else ImageFormat.PRIVATE
                val dummy = getOrCreateDrainForReal(realSurface, w, h, safeFmt, packageName, "Camera2-Deferred")
                param.args[0] = dummy
            }
        })
    }

    private fun hookCaptureRequestBuilder(packageName: String) {
        val builderClass = CaptureRequest.Builder::class.java

        LibXposedBridge.hookAllMethods(builderClass, "addTarget", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val surface = param.args.firstOrNull() as? Surface ?: return
                if (dummySurfaces.contains(surface)) return
                if (shouldKeepJavaImageReaderSurface(surface, packageName, "Req-Reader")) return

                val existing = realToDrainMap[surface]
                if (existing != null && existing.surface.isValid) {
                    param.args[0] = existing.surface
                    return
                }
                if (!RemoteConfigClient.getConfig().hookMediaCodecInput) return

                val safeSize = pickSafeHardwareSize(0, 0)
                val dummy = getOrCreateDrainForReal(
                    surface,
                    safeSize.width,
                    safeSize.height,
                    ImageFormat.PRIVATE,
                    packageName,
                    "CaptureRequest-Add"
                )
                param.args[0] = dummy
            }
        })

        LibXposedBridge.hookAllMethods(builderClass, "removeTarget", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val surface = param.args.firstOrNull() as? Surface ?: return
                realToDrainMap[surface]?.let { param.args[0] = it.surface }
            }
        })

        LibXposedBridge.hookAllMethods(builderClass, "build", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val builder = param.thisObject ?: return
                val reqField = LibXposedHelpers.findFieldIfExists(CaptureRequest.Builder::class.java, "mRequest")
                    ?: return
                reqField.isAccessible = true
                val req = reqField.get(builder) as? CaptureRequest ?: return
                rewriteCaptureRequestSurfaces(req, packageName)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                val req = param.result as? CaptureRequest ?: return
                rewriteCaptureRequestSurfaces(req, packageName)
            }
        })
    }

    private fun hookCaptureResult3A() {
        runCatching {
            LibXposedBridge.hookAllMethods(CaptureResult::class.java, "get", object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!shouldRedirectNow()) return
                    val key = param.args.firstOrNull() ?: return
                    when (key) {
                        CaptureResult.CONTROL_AF_STATE -> {
                            val cur = param.result as? Int
                            if (cur == null ||
                                cur == CaptureResult.CONTROL_AF_STATE_INACTIVE ||
                                cur == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN ||
                                cur == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
                                cur == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED
                            ) {
                                param.result = CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            }
                        }

                        CaptureResult.CONTROL_AE_STATE -> {
                            val cur = param.result as? Int
                            if (cur == null ||
                                cur == CaptureResult.CONTROL_AE_STATE_INACTIVE ||
                                cur == CaptureResult.CONTROL_AE_STATE_SEARCHING ||
                                cur == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                                cur == CaptureResult.CONTROL_AE_STATE_PRECAPTURE
                            ) {
                                param.result = CaptureResult.CONTROL_AE_STATE_CONVERGED
                            }
                        }

                        CaptureResult.CONTROL_AWB_STATE -> {
                            param.result = CaptureResult.CONTROL_AWB_STATE_CONVERGED
                        }

                        CaptureResult.LENS_STATE -> {
                            param.result = CaptureResult.LENS_STATE_STATIONARY
                        }
                    }
                }
            })
        }
    }

    private fun hookCaptureSessionImpl(packageName: String, classLoader: ClassLoader) {
        val sessionClass = LibXposedHelpers.findClassIfExists(
            "android.hardware.camera2.impl.CameraCaptureSessionImpl",
            classLoader
        ) ?: return

        val requestMethodHook = object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                param.args.forEach { arg ->
                    when (arg) {
                        is CaptureRequest -> rewriteCaptureRequestSurfaces(arg, packageName)
                        is List<*> -> arg.filterIsInstance<CaptureRequest>().forEach {
                            rewriteCaptureRequestSurfaces(it, packageName)
                        }
                    }
                }
            }
        }

        LibXposedBridge.hookAllMethods(sessionClass, "setRepeatingRequest", requestMethodHook)
        LibXposedBridge.hookAllMethods(sessionClass, "setSingleRepeatingRequest", requestMethodHook)
        LibXposedBridge.hookAllMethods(sessionClass, "capture", requestMethodHook)
        LibXposedBridge.hookAllMethods(sessionClass, "captureBurst", requestMethodHook)

        LibXposedBridge.hookAllMethods(sessionClass, "finalizeOutputConfigurations", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEngineArmed()) return
                @Suppress("UNCHECKED_CAST")
                val outputs = param.args.firstOrNull() as? List<OutputConfiguration> ?: return
                outputs.forEach { oc ->
                    hijackOutputConfiguration(oc, packageName, "Camera2-Finalize")
                }
            }
        })

        LibXposedBridge.hookAllMethods(sessionClass, "close", object : MethodHookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                RemoteConfigClient.reportHook(packageName, "Camera2", "CaptureSession closed", "INFO")
            }
        })
    }

    private fun rewriteCaptureRequestSurfaces(req: CaptureRequest, packageName: String) {
        runCatching {
            val field = LibXposedHelpers.findFieldIfExists(CaptureRequest::class.java, "mSurfaceSet") ?: return
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val set = field.get(req) as? MutableSet<Surface> ?: return
            val snapshot = set.toList()
            var changed = false
            val updated = LinkedHashSet<Surface>(snapshot.size)
            snapshot.forEach { s ->
                if (dummySurfaces.contains(s) || shouldKeepJavaImageReaderSurface(s, packageName, "Req-Sync")) {
                    updated.add(s)
                } else {
                    val safeSize = pickSafeHardwareSize(0, 0)
                    val dummy = getOrCreateDrainForReal(
                        s,
                        safeSize.width,
                        safeSize.height,
                        ImageFormat.PRIVATE,
                        packageName,
                        "CaptureRequest-Sync"
                    )
                    updated.add(dummy)
                    changed = true
                }
            }
            if (changed) {
                set.clear()
                set.addAll(updated)
            }
        }
    }

    private fun hijackOutputConfiguration(
        oc: OutputConfiguration,
        packageName: String,
        pipeline: String
    ) {
        runCatching {
            val surfaces = if (Build.VERSION.SDK_INT >= 29) {
                oc.surfaces.toList()
            } else {
                listOfNotNull(oc.surface)
            }
            if (surfaces.isEmpty()) return

            val (cfgW, cfgH, cfgFmt) = readOutputConfigGeometry(oc)
            val hwSize = pickSafeHardwareSize(cfgW, cfgH)

            var hasSwappedSurface = false
            val newList = ArrayList<Surface>(surfaces.size)
            surfaces.forEach { realSurface ->
                if (dummySurfaces.contains(realSurface)) {
                    newList.add(realSurface)
                } else if (shouldKeepJavaImageReaderSurface(realSurface, packageName, pipeline)) {
                    // Keep Java JPEG & YUV ImageReaders directly on cameraserver so shutter & timestamps succeed
                    newList.add(realSurface)
                } else {
                    val dummy = getOrCreateDrainForReal(realSurface, hwSize.width, hwSize.height, cfgFmt, packageName, pipeline)
                    newList.add(dummy)
                    hasSwappedSurface = true
                }
            }

            if (!hasSwappedSurface) return

            val mSurfacesField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mSurfaces")
            if (mSurfacesField != null) {
                mSurfacesField.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val list = mSurfacesField.get(oc) as? MutableList<Surface>
                if (list != null) {
                    val replacedInPlace = runCatching {
                        list.clear()
                        list.addAll(newList)
                        true
                    }.getOrDefault(false)
                    if (!replacedInPlace) {
                        runCatching { mSurfacesField.set(oc, ArrayList(newList)) }
                    }
                }
            }

            alignNonDeferredOutputConfiguration(oc, cfgFmt)

            RemoteConfigClient.reportHook(
                packageName,
                pipeline,
                "Redirected preview/encoder surface(s) (${hwSize.width}x${hwSize.height})",
                "SUCCESS"
            )
        }.onFailure {
            LibXposedBridge.log("MinatiVCam hijackOutputConfiguration error: ${it.message}")
        }
    }

    private fun alignNonDeferredOutputConfiguration(oc: OutputConfiguration, origFmt: Int) {
        runCatching {
            val isDeferredField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mIsDeferred")
            val isDeferred = isDeferredField?.apply { isAccessible = true }?.getBoolean(oc) == true
            if (isDeferred) return

            val fmtField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mConfiguredFormat")
            if (fmtField != null) {
                fmtField.isAccessible = true
                if (origFmt != ImageFormat.YUV_420_888 &&
                    origFmt != ImageFormat.JPEG &&
                    origFmt != PixelFormat.RGBA_8888 &&
                    origFmt != PixelFormat.RGBX_8888
                ) {
                    fmtField.setInt(oc, ImageFormat.PRIVATE)
                }
            }
            val typeField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mSurfaceType")
            if (typeField != null) {
                typeField.isAccessible = true
                typeField.setInt(oc, -1)
            }
        }
    }

    private fun swapSurfaceList(
        orig: List<Surface>,
        packageName: String,
        pipeline: String
    ): List<Surface> {
        val result = ArrayList<Surface>(orig.size)
        val hwSize = pickSafeHardwareSize(0, 0)
        var swappedCount = 0
        orig.forEach { realSurface ->
            if (dummySurfaces.contains(realSurface) || shouldKeepJavaImageReaderSurface(realSurface, packageName, pipeline)) {
                result.add(realSurface)
            } else {
                result.add(getOrCreateDrainForReal(realSurface, hwSize.width, hwSize.height, ImageFormat.PRIVATE, packageName, pipeline))
                swappedCount++
            }
        }
        if (swappedCount > 0) {
            RemoteConfigClient.reportHook(
                packageName,
                pipeline,
                "Redirected $swappedCount preview/encoder surface(s) (${hwSize.width}x${hwSize.height})",
                "SUCCESS"
            )
        }
        return result
    }

    private fun shouldKeepJavaImageReaderSurface(surface: Surface, packageName: String, pipeline: String): Boolean {
        val cfg = RemoteConfigClient.getConfig()
        val reader = ImageReaderHookEngine.getReaderForSurface(surface) ?: return false
        val fmt = reader.imageFormat
        if (fmt == ImageFormat.JPEG || fmt == ImageFormat.YUV_420_888) {
            if (cfg.hookImageReaderYuv) {
                VirtualFrameRenderer.startIfNeeded()
                VirtualFrameRenderer.requestPbufferSize(reader.width, reader.height)
                ImageReaderHookEngine.markCameraTargetSurface(surface)
                RemoteConfigClient.reportHook(
                    packageName,
                    "ImageReader",
                    "Armed native $pipeline buffer injection (${reader.width}x${reader.height}, fmt=$fmt)",
                    "INFO"
                )
            }
            return true
        }
        return false
    }

    private fun getOrCreateDrainForReal(
        realSurface: Surface,
        w: Int,
        h: Int,
        format: Int,
        packageName: String,
        pipeline: String
    ): Surface {
        val reader = ImageReaderHookEngine.getReaderForSurface(realSurface)
        val rawW = reader?.width ?: w
        val rawH = reader?.height ?: h
        val hwSize = if (reader != null) Size(rawW.coerceIn(160, 3840), rawH.coerceIn(120, 2160)) else pickSafeHardwareSize(rawW, rawH)
        val effectiveFmt = reader?.imageFormat
            ?: if (format == ImageFormat.YUV_420_888 || format == PixelFormat.RGBA_8888 || format == PixelFormat.RGBX_8888) {
                format
            } else {
                ImageFormat.PRIVATE
            }

        val existing = realToDrainMap[realSurface]
        if (existing != null &&
            existing.surface.isValid &&
            existing.width == hwSize.width &&
            existing.height == hwSize.height &&
            existing.format == effectiveFmt
        ) {
            return existing.surface
        }

        VirtualFrameRenderer.startIfNeeded()

        if (reader == null && effectiveFmt == ImageFormat.YUV_420_888) {
            // Native C++ AImageReader fallback
            VirtualFrameRenderer.attachYuvImageReaderSurface(realSurface, hwSize.width, hwSize.height, 2)
        } else {
            // Preview SurfaceView / SurfaceTexture / MediaCodec / MediaRecorder / RGBA ImageReader
            VirtualFrameRenderer.attachSurface(realSurface)
            if (MediaCodecHookEngine.isEncoderSurface(realSurface)) {
                RemoteConfigClient.reportHook(packageName, "MediaCodec", "Attached encoder surface in $pipeline", "SUCCESS")
            }
        }

        val drainSink = if (reader == null &&
            effectiveFmt == ImageFormat.PRIVATE &&
            (primaryRealCamOwner == null || primaryRealCamOwner == realSurface)
        ) {
            VirtualFrameRenderer.getRealCamSinkSurface(hwSize.width, hwSize.height)?.also {
                primaryRealCamOwner = realSurface
            } ?: ImageReaderHookEngine.createDrainSink(hwSize.width, hwSize.height, effectiveFmt)
        } else {
            ImageReaderHookEngine.createDrainSink(hwSize.width, hwSize.height, effectiveFmt)
        }
        dummySurfaces.add(drainSink)
        realToDrainMap[realSurface] = DrainSpec(drainSink, hwSize.width, hwSize.height, effectiveFmt)
        return drainSink
    }

    private fun readOutputConfigGeometry(oc: OutputConfiguration): Triple<Int, Int, Int> {
        var w = 0
        var h = 0
        var fmt = ImageFormat.PRIVATE
        runCatching {
            val sizeField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mConfiguredSize")
            sizeField?.isAccessible = true
            val sz = sizeField?.get(oc) as? Size
            if (sz != null) {
                w = sz.width
                h = sz.height
            }
            val fmtField = LibXposedHelpers.findFieldIfExists(OutputConfiguration::class.java, "mConfiguredFormat")
            fmtField?.isAccessible = true
            val f = fmtField?.getInt(oc) ?: -1
            if (f > 0) fmt = f
        }
        return Triple(w, h, fmt)
    }
}
