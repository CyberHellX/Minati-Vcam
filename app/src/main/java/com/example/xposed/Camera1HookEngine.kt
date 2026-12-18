@file:Suppress("DEPRECATION")

package com.example.xposed

import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Legacy Camera1 API Hook Engine (android.hardware.Camera).
 * Handles setPreviewTexture, setPreviewDisplay, autoFocus shutter trigger,
 * resolution-matched NV21 preview callbacks (+ callback buffers), and takePicture.
 */
object Camera1HookEngine {

    private val cameraSurfaces = Collections.synchronizedMap(WeakHashMap<Camera, Surface>())
    private val previewCallbacks = Collections.synchronizedMap(WeakHashMap<Camera, Camera.PreviewCallback>())
    private val callbackBuffers = Collections.synchronizedMap(WeakHashMap<Camera, MutableList<ByteArray>>())
    private val previewSizes = Collections.synchronizedMap(WeakHashMap<Camera, Pair<Int, Int>>())
    private val previewActive = AtomicBoolean(false)
    private val internalCallGuard = ThreadLocal<Boolean>()
    private var cbThread: HandlerThread? = null
    private var cbHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var hooked = false

    fun install(packageName: String) {
        if (hooked) return
        hooked = true

        val camClass = Camera::class.java

        LibXposedBridge.hookAllMethods(camClass, "open", object : MethodHookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    val camId = if (param.args.isNotEmpty() && param.args[0] is Int) {
                        param.args[0] as Int
                    } else {
                        val count = Camera.getNumberOfCameras()
                        var backId = 0
                        val tmp = Camera.CameraInfo()
                        for (i in 0 until count) {
                            Camera.getCameraInfo(i, tmp)
                            if (tmp.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                                backId = i
                                break
                            }
                        }
                        backId
                    }
                    val info = Camera.CameraInfo()
                    Camera.getCameraInfo(camId, info)
                    VirtualFrameRenderer.setCameraOrientation(
                        info.orientation,
                        info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                    )
                }
            }
        })

        LibXposedBridge.hookAllMethods(camClass, "setPreviewTexture", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (internalCallGuard.get() == true) return
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.enabled || !cfg.hookCamera1Legacy) return

                val cam = param.thisObject as? Camera ?: return
                val st = param.args.firstOrNull() as? SurfaceTexture ?: return
                val realSurf = Surface(st)
                cameraSurfaces[cam] = realSurf
                updateCameraPreviewSize(cam)
                VirtualFrameRenderer.attachSurface(realSurf)

                val (pw, ph) = previewSizes[cam] ?: (640 to 480)
                val realCamSt = VirtualFrameRenderer.getRealCamSurfaceTexture(pw, ph)
                param.args[0] = realCamSt ?: SurfaceTexture(0)
                RemoteConfigClient.reportHook(packageName, "Camera1", "setPreviewTexture redirected", "SUCCESS")
            }
        })

        LibXposedBridge.hookAllMethods(camClass, "setPreviewDisplay", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.enabled || !cfg.hookCamera1Legacy) return

                val cam = param.thisObject as? Camera ?: return
                val holder = param.args.firstOrNull() as? SurfaceHolder ?: return
                val realSurf = holder.surface
                cameraSurfaces[cam] = realSurf
                updateCameraPreviewSize(cam)
                VirtualFrameRenderer.attachSurface(realSurf)

                val (pw, ph) = previewSizes[cam] ?: (640 to 480)
                val realCamSt = VirtualFrameRenderer.getRealCamSurfaceTexture(pw, ph)
                // Redirect HAL output to realCamSurfaceTexture so startPreview() never throws and REAL CAM stays live
                internalCallGuard.set(true)
                runCatching { cam.setPreviewTexture(realCamSt ?: SurfaceTexture(0)) }
                internalCallGuard.set(false)
                param.result = null
                RemoteConfigClient.reportHook(packageName, "Camera1", "setPreviewDisplay redirected", "SUCCESS")
            }
        })

        LibXposedBridge.hookAllMethods(camClass, "setParameters", object : MethodHookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cam = param.thisObject as? Camera ?: return
                val params = param.args.firstOrNull() as? Camera.Parameters ?: return
                runCatching {
                    val sz = params.previewSize
                    if (sz != null && sz.width > 0 && sz.height > 0) {
                        previewSizes[cam] = sz.width to sz.height
                        VirtualFrameRenderer.requestPbufferSize(sz.width, sz.height)
                    }
                }
            }
        })

        LibXposedBridge.hookAllMethods(camClass, "addCallbackBuffer", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cam = param.thisObject as? Camera ?: return
                val buf = param.args.firstOrNull() as? ByteArray ?: return
                val list = callbackBuffers.getOrPut(cam) { Collections.synchronizedList(mutableListOf()) }
                if (list.size < 4) list.add(buf)
            }
        })

        val cbHook = object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cam = param.thisObject as? Camera ?: return
                val cb = param.args.firstOrNull() as? Camera.PreviewCallback
                if (cb != null) {
                    previewCallbacks[cam] = cb
                    // Inject virtual NV21 frames whenever Camera1 hook is enabled
                    param.args[0] = Camera.PreviewCallback { data, camera ->
                        val cfg = RemoteConfigClient.getConfig()
                        if (!cfg.enabled || !cfg.hookCamera1Legacy) {
                            cb.onPreviewFrame(data, camera)
                        } else if (data != null && callbackBuffers[camera]?.contains(data) == true) {
                            val (w, h) = previewSizes[camera] ?: (640 to 480)
                            val nv21 = VirtualFrameRenderer.getNv21Frame(w, h)
                            if (data.size >= nv21.size) {
                                System.arraycopy(nv21, 0, data, 0, nv21.size)
                            }
                            cb.onPreviewFrame(data, camera)
                        }
                    }
                } else {
                    previewCallbacks.remove(cam)
                }
            }
        }
        LibXposedBridge.hookAllMethods(camClass, "setPreviewCallback", cbHook)
        LibXposedBridge.hookAllMethods(camClass, "setPreviewCallbackWithBuffer", cbHook)
        LibXposedBridge.hookAllMethods(camClass, "setOneShotPreviewCallback", cbHook)

        LibXposedBridge.hookAllMethods(camClass, "autoFocus", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.enabled || !cfg.hookCamera1Legacy) return
                val cam = param.thisObject as? Camera ?: return
                val cb = param.args.firstOrNull() as? Camera.AutoFocusCallback ?: return
                mainHandler.post { runCatching { cb.onAutoFocus(true, cam) } }
                param.result = null
            }
        })

        LibXposedBridge.hookAllMethods(camClass, "startPreview", object : MethodHookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.enabled || !cfg.hookCamera1Legacy) return
                val cam = param.thisObject as? Camera
                if (cam != null) updateCameraPreviewSize(cam)
                VirtualFrameRenderer.startIfNeeded()
                startPreviewCallbackLoop(packageName)
            }
        })

        val stopHook = object : MethodHookCallback() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cam = param.thisObject as? Camera ?: return
                cameraSurfaces.remove(cam)?.let { VirtualFrameRenderer.detachSurface(it) }
                previewCallbacks.remove(cam)
                callbackBuffers.remove(cam)
                if (cameraSurfaces.isEmpty()) {
                    previewActive.set(false)
                }
            }
        }
        LibXposedBridge.hookAllMethods(camClass, "stopPreview", stopHook)
        LibXposedBridge.hookAllMethods(camClass, "release", stopHook)

        LibXposedBridge.hookAllMethods(camClass, "takePicture", object : MethodHookCallback() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = RemoteConfigClient.getConfig()
                if (!cfg.enabled || !cfg.hookCamera1Legacy) return

                val cam = param.thisObject as? Camera ?: return
                val shutterCb = param.args.getOrNull(0) as? Camera.ShutterCallback
                val rawCb = param.args.getOrNull(1) as? Camera.PictureCallback
                val postviewOrJpeg = param.args.getOrNull(2) as? Camera.PictureCallback
                val jpegCb = (param.args.getOrNull(3) as? Camera.PictureCallback) ?: postviewOrJpeg

                val (picW, picH) = runCatching {
                    val ps = cam.parameters.pictureSize
                    ps.width to ps.height
                }.getOrElse { cfg.mediaWidth to cfg.mediaHeight }

                VirtualFrameRenderer.requestPbufferSize(picW, picH)
                val jpeg = VirtualFrameRenderer.getJpegFrame(picW, picH, 94)

                mainHandler.post {
                    runCatching { shutterCb?.onShutter() }
                    runCatching { rawCb?.onPictureTaken(null, cam) }
                    if (param.args.size >= 4) {
                        runCatching { postviewOrJpeg?.onPictureTaken(null, cam) }
                    }
                    runCatching { jpegCb?.onPictureTaken(jpeg, cam) }
                }
                RemoteConfigClient.reportHook(packageName, "Camera1", "takePicture JPEG (${picW}x$picH) injected", "SUCCESS")
                param.result = null
            }
        })
    }

    private fun updateCameraPreviewSize(cam: Camera) {
        runCatching {
            val sz = cam.parameters?.previewSize ?: return
            if (sz.width > 0 && sz.height > 0) {
                previewSizes[cam] = sz.width to sz.height
                VirtualFrameRenderer.requestPbufferSize(sz.width, sz.height)
            }
        }
    }

    private fun startPreviewCallbackLoop(packageName: String) {
        if (!previewActive.compareAndSet(false, true)) return
        if (cbThread == null) {
            cbThread = HandlerThread("MinatiVCam-Cam1CB").apply { start() }
            cbHandler = Handler(cbThread!!.looper)
        }
        val runnable = object : Runnable {
            override fun run() {
                if (!previewActive.get()) return
                val cfg = RemoteConfigClient.getConfig()
                if (cfg.enabled && cfg.hookCamera1Legacy) {
                    val snapshot = previewCallbacks.entries.toList()
                    snapshot.forEach { (cam, cb) ->
                        val (w, h) = previewSizes[cam] ?: (640 to 480)
                        val nv21 = VirtualFrameRenderer.getNv21Frame(w, h)
                        val bufs = callbackBuffers[cam]
                        val targetBuf = if (bufs != null && bufs.isNotEmpty()) {
                            synchronized(bufs) { bufs.removeAt(0) }
                        } else null
                        if (targetBuf != null && targetBuf.size >= nv21.size) {
                            System.arraycopy(nv21, 0, targetBuf, 0, nv21.size)
                            runCatching { cb.onPreviewFrame(targetBuf, cam) }
                        } else {
                            runCatching { cb.onPreviewFrame(nv21, cam) }
                        }
                    }
                }
                val delay = (1000L / cfg.targetFps.coerceIn(15, 60)).coerceAtLeast(16L)
                cbHandler?.postDelayed(this, delay)
            }
        }
        cbHandler?.post(runnable)
        RemoteConfigClient.reportHook(packageName, "Camera1", "NV21 PreviewCallback loop active", "INFO")
    }
}
