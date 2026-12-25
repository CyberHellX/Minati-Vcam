package com.example.model

import android.os.SystemClock
import androidx.annotation.StringRes
import com.example.R
import kotlin.math.cos
import kotlin.math.sin

enum class MediaSourceType(@StringRes val labelRes: Int) {
    VIDEO(R.string.source_video),
    IMAGE(R.string.source_image),
    STREAM(R.string.source_stream),
    TEST_PATTERN(R.string.source_pattern)
}

enum class RotationMode(val degrees: Int, @StringRes val labelRes: Int) {
    AUTO(-1, R.string.rotation_auto),
    DEG_0(0, R.string.rotation_0),
    DEG_90(90, R.string.rotation_90),
    DEG_180(180, R.string.rotation_180),
    DEG_270(270, R.string.rotation_270)
}

enum class ScaleMode(@StringRes val labelRes: Int) {
    CENTER_CROP(R.string.scale_center_crop),
    FIT_CENTER(R.string.scale_fit),
    STRETCH(R.string.scale_stretch)
}

data class LivenessSample(
    val offsetX: Float,
    val offsetY: Float,
    val tiltDeg: Float,
    val zoom: Float
)

object LivenessMotion {
    fun sample(enabled: Boolean, speed: Float, timeMs: Long = SystemClock.uptimeMillis()): LivenessSample {
        if (!enabled) {
            return LivenessSample(offsetX = 0f, offsetY = 0f, tiltDeg = 0f, zoom = 1f)
        }
        val clampedSpeed = speed.coerceIn(0.3f, 3.0f)
        val t = (timeMs / 1000.0) * clampedSpeed
        val dx = (0.0085 * sin(2.1 * t) + 0.0055 * sin(5.3 * t + 1.1) + 0.0030 * cos(11.7 * t)).toFloat()
        val dy = (0.0095 * cos(1.7 * t + 0.4) + 0.0050 * sin(4.6 * t + 2.3) + 0.0030 * sin(9.8 * t)).toFloat()
        val tilt = (0.55 * sin(1.5 * t + 0.7) + 0.30 * cos(4.1 * t)).toFloat()
        return LivenessSample(offsetX = dx, offsetY = dy, tiltDeg = tilt, zoom = 1.06f)
    }
}

/**
 * Virtual camera configuration synchronized across processes via both
 * LibXposed RemotePreferences and VirtualCamProvider / LocalMediaBridgeServer IPC.
 * Scope filtering is handled directly by LSPosed Manager (unticking reverts to real camera).
 */
data class VirtualCamConfig(
    val enabled: Boolean = true,
    val sourceType: MediaSourceType = MediaSourceType.TEST_PATTERN,
    val mediaPath: String = "",
    val mediaDisplayName: String = "Built-in SMPTE Studio Pattern",
    val mediaWidth: Int = 1280,
    val mediaHeight: Int = 720,
    val mediaRotationMeta: Int = 0,
    val streamUrl: String = "",
    val rotationMode: RotationMode = RotationMode.AUTO,
    val mirrorHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val scaleMode: ScaleMode = ScaleMode.FIT_CENTER,
    val targetFps: Int = 30,
    val audioEnabled: Boolean = false,
    val autoRotateMetadata: Boolean = true,
    val livenessEnabled: Boolean = false,
    val livenessSpeed: Float = 1.0f,
    val panOffsetX: Float = 0f,
    val panOffsetY: Float = 0f,
    val zoomLevel: Float = 1.0f,
    val hookCamera2SessionConfig: Boolean = true,
    val hookImageReaderYuv: Boolean = true,
    val hookCamera1Legacy: Boolean = true,
    val hookMediaCodecInput: Boolean = true,
    val spoofCharacteristics: Boolean = true,
    val configVersion: Long = 1L
) {
    fun effectiveRotationDegrees(): Int {
        return when (rotationMode) {
            RotationMode.AUTO -> 0
            else -> rotationMode.degrees
        }
    }
}
