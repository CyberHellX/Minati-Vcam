package com.example.ipc

import android.net.Uri

object VirtualCamContract {
    const val SELF_PACKAGE = "io.github.cyberhellx.vcam"
    const val AUTHORITY = "io.github.cyberhellx.vcam.provider"
    const val XPREFS_NAME = "minati_vcam_xprefs"

    val BASE_URI: Uri = Uri.parse("content://$AUTHORITY")
    val MEDIA_URI: Uri = Uri.parse("content://$AUTHORITY/media")

    const val METHOD_GET_CONFIG = "get_config"
    const val METHOD_REPORT_HOOK = "report_hook"

    const val KEY_ENABLED = "enabled"
    const val KEY_SOURCE_TYPE = "source_type"
    const val KEY_MEDIA_PATH = "media_path"
    const val KEY_MEDIA_DISPLAY_NAME = "media_display_name"
    const val KEY_MEDIA_WIDTH = "media_width"
    const val KEY_MEDIA_HEIGHT = "media_height"
    const val KEY_MEDIA_ROTATION_META = "media_rotation_meta"
    const val KEY_STREAM_URL = "stream_url"
    const val KEY_ROTATION_MODE = "rotation_mode"
    const val KEY_ROTATION_DEGREES = "rotation_degrees"
    const val KEY_MIRROR_HORIZONTAL = "mirror_horizontal"
    const val KEY_FLIP_VERTICAL = "flip_vertical"
    const val KEY_SCALE_MODE = "scale_mode"
    const val KEY_TARGET_FPS = "target_fps"
    const val KEY_AUDIO_ENABLED = "audio_enabled"
    const val KEY_AUTO_ROTATE_META = "auto_rotate_meta"
    const val KEY_LIVENESS_ENABLED = "liveness_enabled"
    const val KEY_LIVENESS_SPEED = "liveness_speed"
    const val KEY_PAN_OFFSET_X = "pan_offset_x"
    const val KEY_PAN_OFFSET_Y = "pan_offset_y"
    const val KEY_ZOOM_LEVEL = "zoom_level"
    const val KEY_HOOK_CAMERA2_SESSION = "hook_camera2_session"
    const val KEY_HOOK_IMAGE_READER = "hook_image_reader"
    const val KEY_HOOK_CAMERA1 = "hook_camera1"
    const val KEY_HOOK_MEDIACODEC = "hook_mediacodec"
    const val KEY_SPOOF_CHARACTERISTICS = "spoof_characteristics"
    const val KEY_CONFIG_VERSION = "config_version"

    const val KEY_LOG_PACKAGE = "log_package"
    const val KEY_LOG_PIPELINE = "log_pipeline"
    const val KEY_LOG_MESSAGE = "log_message"
    const val KEY_LOG_SEVERITY = "log_severity"

    const val ACTION_OVERLAY_STOP = "com.example.action.OVERLAY_STOP"
    const val ACTION_START_BRIDGE = "com.example.action.START_BRIDGE"
    const val ACTION_SHOW_BUBBLE = "com.example.action.SHOW_BUBBLE"
    const val ACTION_HIDE_BUBBLE = "com.example.action.HIDE_BUBBLE"
    const val EXTRA_SHOW_BUBBLE = "extra_show_bubble"
}
