package com.example.xposed

import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.view.Surface
import java.util.Collections
import java.util.WeakHashMap

/**
 * Tracks MediaCodec & MediaRecorder encoder Surfaces (Video KYC, Snapchat video snaps, WebRTC)
 * so any encoder surface attached to Camera2 receives EGL frames with presentation timestamps.
 */
object MediaCodecHookEngine {

    private val encoderSurfaces = Collections.synchronizedMap(WeakHashMap<Surface, Boolean>())

    @Volatile
    private var hooked = false

    fun isEncoderSurface(surface: Surface?): Boolean {
        if (surface == null) return false
        return encoderSurfaces[surface] == true
    }

    fun install(packageName: String) {
        if (hooked) return
        hooked = true

        runCatching {
            val mcClass = MediaCodec::class.java
            LibXposedBridge.hookAllMethods(mcClass, "createInputSurface", object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!RemoteConfigClient.getConfig().hookMediaCodecInput) return
                    val surf = param.result as? Surface ?: return
                    encoderSurfaces[surf] = true
                }
            })

            if (Build.VERSION.SDK_INT >= 23) {
                LibXposedBridge.hookAllMethods(mcClass, "setInputSurface", object : MethodHookCallback() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!RemoteConfigClient.getConfig().hookMediaCodecInput) return
                        val surf = param.args.firstOrNull() as? Surface ?: return
                        encoderSurfaces[surf] = true
                    }
                })
            }

            val mrClass = MediaRecorder::class.java
            LibXposedBridge.hookAllMethods(mrClass, "getSurface", object : MethodHookCallback() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!RemoteConfigClient.getConfig().hookMediaCodecInput) return
                    val surf = param.result as? Surface ?: return
                    encoderSurfaces[surf] = true
                }
            })
        }.onFailure {
            LibXposedBridge.log("MinatiVCam MediaCodecHookEngine error in $packageName: ${it.message}")
        }
    }
}
