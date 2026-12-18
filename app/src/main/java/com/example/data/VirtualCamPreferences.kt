package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ipc.VirtualCamContract
import com.example.model.MediaSourceType
import com.example.model.RotationMode
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.vcamDataStore: DataStore<Preferences> by preferencesDataStore(name = "minati_vcam_prefs")

class VirtualCamPreferences(private val context: Context) {

    private object Keys {
        val ENABLED = booleanPreferencesKey("enabled")
        val SOURCE_TYPE = stringPreferencesKey("source_type")
        val MEDIA_PATH = stringPreferencesKey("media_path")
        val MEDIA_DISPLAY_NAME = stringPreferencesKey("media_display_name")
        val MEDIA_WIDTH = intPreferencesKey("media_width")
        val MEDIA_HEIGHT = intPreferencesKey("media_height")
        val MEDIA_ROTATION_META = intPreferencesKey("media_rotation_meta")
        val STREAM_URL = stringPreferencesKey("stream_url")
        val ROTATION_MODE = stringPreferencesKey("rotation_mode")
        val MIRROR_HORIZONTAL = booleanPreferencesKey("mirror_horizontal")
        val FLIP_VERTICAL = booleanPreferencesKey("flip_vertical")
        val SCALE_MODE = stringPreferencesKey("scale_mode")
        val TARGET_FPS = intPreferencesKey("target_fps")
        val AUDIO_ENABLED = booleanPreferencesKey("audio_enabled")
        val AUTO_ROTATE_META = booleanPreferencesKey("auto_rotate_meta")
        val LIVENESS_ENABLED = booleanPreferencesKey("liveness_enabled")
        val LIVENESS_SPEED = floatPreferencesKey("liveness_speed")
        val PAN_OFFSET_X = floatPreferencesKey("pan_offset_x")
        val PAN_OFFSET_Y = floatPreferencesKey("pan_offset_y")
        val ZOOM_LEVEL = floatPreferencesKey("zoom_level")
        val HOOK_CAMERA2_SESSION = booleanPreferencesKey("hook_camera2_session")
        val HOOK_IMAGE_READER = booleanPreferencesKey("hook_image_reader")
        val HOOK_CAMERA1 = booleanPreferencesKey("hook_camera1")
        val HOOK_MEDIACODEC = booleanPreferencesKey("hook_mediacodec")
        val SPOOF_CHARACTERISTICS = booleanPreferencesKey("spoof_characteristics")
        val CONFIG_VERSION = longPreferencesKey("config_version")
    }

    val configFlow: Flow<VirtualCamConfig> = context.vcamDataStore.data.map { prefs ->
        VirtualCamConfig(
            enabled = prefs[Keys.ENABLED] ?: true,
            sourceType = prefs[Keys.SOURCE_TYPE]?.let { runCatching { MediaSourceType.valueOf(it) }.getOrNull() }
                ?: MediaSourceType.TEST_PATTERN,
            mediaPath = prefs[Keys.MEDIA_PATH] ?: "",
            mediaDisplayName = prefs[Keys.MEDIA_DISPLAY_NAME] ?: "Built-in SMPTE Studio Pattern",
            mediaWidth = prefs[Keys.MEDIA_WIDTH] ?: 1280,
            mediaHeight = prefs[Keys.MEDIA_HEIGHT] ?: 720,
            mediaRotationMeta = prefs[Keys.MEDIA_ROTATION_META] ?: 0,
            streamUrl = prefs[Keys.STREAM_URL] ?: "",
            rotationMode = prefs[Keys.ROTATION_MODE]?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
                ?: RotationMode.AUTO,
            mirrorHorizontal = prefs[Keys.MIRROR_HORIZONTAL] ?: false,
            flipVertical = prefs[Keys.FLIP_VERTICAL] ?: false,
            scaleMode = prefs[Keys.SCALE_MODE]?.let { runCatching { ScaleMode.valueOf(it) }.getOrNull() }
                ?: ScaleMode.FIT_CENTER,
            targetFps = prefs[Keys.TARGET_FPS] ?: 30,
            audioEnabled = prefs[Keys.AUDIO_ENABLED] ?: false,
            autoRotateMetadata = prefs[Keys.AUTO_ROTATE_META] ?: true,
            livenessEnabled = prefs[Keys.LIVENESS_ENABLED] ?: false,
            livenessSpeed = prefs[Keys.LIVENESS_SPEED] ?: 1.0f,
            panOffsetX = prefs[Keys.PAN_OFFSET_X] ?: 0f,
            panOffsetY = prefs[Keys.PAN_OFFSET_Y] ?: 0f,
            zoomLevel = prefs[Keys.ZOOM_LEVEL] ?: 1.0f,
            hookCamera2SessionConfig = prefs[Keys.HOOK_CAMERA2_SESSION] ?: true,
            hookImageReaderYuv = prefs[Keys.HOOK_IMAGE_READER] ?: true,
            hookCamera1Legacy = prefs[Keys.HOOK_CAMERA1] ?: true,
            hookMediaCodecInput = prefs[Keys.HOOK_MEDIACODEC] ?: true,
            spoofCharacteristics = prefs[Keys.SPOOF_CHARACTERISTICS] ?: true,
            configVersion = prefs[Keys.CONFIG_VERSION] ?: 1L
        )
    }

    suspend fun getSnapshot(): VirtualCamConfig {
        val current = configFlow.first()
        VirtualCamRuntimeCache.update(current)
        writeWorldPrefs(context, current)
        return current
    }

    suspend fun update(transform: (VirtualCamConfig) -> VirtualCamConfig) {
        var latest = VirtualCamConfig()
        context.vcamDataStore.edit { prefs ->
            val current = VirtualCamConfig(
                enabled = prefs[Keys.ENABLED] ?: true,
                sourceType = prefs[Keys.SOURCE_TYPE]?.let { runCatching { MediaSourceType.valueOf(it) }.getOrNull() }
                    ?: MediaSourceType.TEST_PATTERN,
                mediaPath = prefs[Keys.MEDIA_PATH] ?: "",
                mediaDisplayName = prefs[Keys.MEDIA_DISPLAY_NAME] ?: "Built-in SMPTE Studio Pattern",
                mediaWidth = prefs[Keys.MEDIA_WIDTH] ?: 1280,
                mediaHeight = prefs[Keys.MEDIA_HEIGHT] ?: 720,
                mediaRotationMeta = prefs[Keys.MEDIA_ROTATION_META] ?: 0,
                streamUrl = prefs[Keys.STREAM_URL] ?: "",
                rotationMode = prefs[Keys.ROTATION_MODE]?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
                    ?: RotationMode.AUTO,
                mirrorHorizontal = prefs[Keys.MIRROR_HORIZONTAL] ?: false,
                flipVertical = prefs[Keys.FLIP_VERTICAL] ?: false,
                scaleMode = prefs[Keys.SCALE_MODE]?.let { runCatching { ScaleMode.valueOf(it) }.getOrNull() }
                    ?: ScaleMode.FIT_CENTER,
                targetFps = prefs[Keys.TARGET_FPS] ?: 30,
                audioEnabled = prefs[Keys.AUDIO_ENABLED] ?: false,
                autoRotateMetadata = prefs[Keys.AUTO_ROTATE_META] ?: true,
                livenessEnabled = prefs[Keys.LIVENESS_ENABLED] ?: false,
                livenessSpeed = prefs[Keys.LIVENESS_SPEED] ?: 1.0f,
                panOffsetX = prefs[Keys.PAN_OFFSET_X] ?: 0f,
                panOffsetY = prefs[Keys.PAN_OFFSET_Y] ?: 0f,
                zoomLevel = prefs[Keys.ZOOM_LEVEL] ?: 1.0f,
                hookCamera2SessionConfig = prefs[Keys.HOOK_CAMERA2_SESSION] ?: true,
                hookImageReaderYuv = prefs[Keys.HOOK_IMAGE_READER] ?: true,
                hookCamera1Legacy = prefs[Keys.HOOK_CAMERA1] ?: true,
                hookMediaCodecInput = prefs[Keys.HOOK_MEDIACODEC] ?: true,
                spoofCharacteristics = prefs[Keys.SPOOF_CHARACTERISTICS] ?: true,
                configVersion = prefs[Keys.CONFIG_VERSION] ?: 1L
            )
            val transformed = transform(current)
            val next = transformed.copy(configVersion = System.currentTimeMillis())
            latest = next
            prefs[Keys.ENABLED] = next.enabled
            prefs[Keys.SOURCE_TYPE] = next.sourceType.name
            prefs[Keys.MEDIA_PATH] = next.mediaPath
            prefs[Keys.MEDIA_DISPLAY_NAME] = next.mediaDisplayName
            prefs[Keys.MEDIA_WIDTH] = next.mediaWidth
            prefs[Keys.MEDIA_HEIGHT] = next.mediaHeight
            prefs[Keys.MEDIA_ROTATION_META] = next.mediaRotationMeta
            prefs[Keys.STREAM_URL] = next.streamUrl
            prefs[Keys.ROTATION_MODE] = next.rotationMode.name
            prefs[Keys.MIRROR_HORIZONTAL] = next.mirrorHorizontal
            prefs[Keys.FLIP_VERTICAL] = next.flipVertical
            prefs[Keys.SCALE_MODE] = next.scaleMode.name
            prefs[Keys.TARGET_FPS] = next.targetFps
            prefs[Keys.AUDIO_ENABLED] = next.audioEnabled
            prefs[Keys.AUTO_ROTATE_META] = next.autoRotateMetadata
            prefs[Keys.LIVENESS_ENABLED] = next.livenessEnabled
            prefs[Keys.LIVENESS_SPEED] = next.livenessSpeed
            prefs[Keys.PAN_OFFSET_X] = next.panOffsetX
            prefs[Keys.PAN_OFFSET_Y] = next.panOffsetY
            prefs[Keys.ZOOM_LEVEL] = next.zoomLevel
            prefs[Keys.HOOK_CAMERA2_SESSION] = next.hookCamera2SessionConfig
            prefs[Keys.HOOK_IMAGE_READER] = next.hookImageReaderYuv
            prefs[Keys.HOOK_CAMERA1] = next.hookCamera1Legacy
            prefs[Keys.HOOK_MEDIACODEC] = next.hookMediaCodecInput
            prefs[Keys.SPOOF_CHARACTERISTICS] = next.spoofCharacteristics
            prefs[Keys.CONFIG_VERSION] = next.configVersion
        }
        VirtualCamRuntimeCache.update(latest)
        writeWorldPrefs(context, latest)
        runCatching {
            context.contentResolver.notifyChange(Uri.withAppendedPath(VirtualCamContract.BASE_URI, "config"), null)
        }
    }

    companion object {
        fun getWorldPrefs(context: Context): SharedPreferences {
            return context.getSharedPreferences(VirtualCamContract.XPREFS_NAME, Context.MODE_PRIVATE)
        }

        fun writeWorldPrefs(context: Context, cfg: VirtualCamConfig) {
            runCatching {
                getWorldPrefs(context).edit()
                    .putBoolean(VirtualCamContract.KEY_ENABLED, cfg.enabled)
                    .putString(VirtualCamContract.KEY_SOURCE_TYPE, cfg.sourceType.name)
                    .putString(VirtualCamContract.KEY_MEDIA_PATH, cfg.mediaPath)
                    .putString(VirtualCamContract.KEY_MEDIA_DISPLAY_NAME, cfg.mediaDisplayName)
                    .putInt(VirtualCamContract.KEY_MEDIA_WIDTH, cfg.mediaWidth)
                    .putInt(VirtualCamContract.KEY_MEDIA_HEIGHT, cfg.mediaHeight)
                    .putInt(VirtualCamContract.KEY_MEDIA_ROTATION_META, cfg.mediaRotationMeta)
                    .putString(VirtualCamContract.KEY_STREAM_URL, cfg.streamUrl)
                    .putString(VirtualCamContract.KEY_ROTATION_MODE, cfg.rotationMode.name)
                    .putInt(VirtualCamContract.KEY_ROTATION_DEGREES, cfg.effectiveRotationDegrees())
                    .putBoolean(VirtualCamContract.KEY_MIRROR_HORIZONTAL, cfg.mirrorHorizontal)
                    .putBoolean(VirtualCamContract.KEY_FLIP_VERTICAL, cfg.flipVertical)
                    .putString(VirtualCamContract.KEY_SCALE_MODE, cfg.scaleMode.name)
                    .putInt(VirtualCamContract.KEY_TARGET_FPS, cfg.targetFps)
                    .putBoolean(VirtualCamContract.KEY_AUDIO_ENABLED, cfg.audioEnabled)
                    .putBoolean(VirtualCamContract.KEY_AUTO_ROTATE_META, cfg.autoRotateMetadata)
                    .putBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, cfg.livenessEnabled)
                    .putFloat(VirtualCamContract.KEY_LIVENESS_SPEED, cfg.livenessSpeed)
                    .putFloat(VirtualCamContract.KEY_PAN_OFFSET_X, cfg.panOffsetX)
                    .putFloat(VirtualCamContract.KEY_PAN_OFFSET_Y, cfg.panOffsetY)
                    .putFloat(VirtualCamContract.KEY_ZOOM_LEVEL, cfg.zoomLevel)
                    .putBoolean(VirtualCamContract.KEY_HOOK_CAMERA2_SESSION, cfg.hookCamera2SessionConfig)
                    .putBoolean(VirtualCamContract.KEY_HOOK_IMAGE_READER, cfg.hookImageReaderYuv)
                    .putBoolean(VirtualCamContract.KEY_HOOK_CAMERA1, cfg.hookCamera1Legacy)
                    .putBoolean(VirtualCamContract.KEY_HOOK_MEDIACODEC, cfg.hookMediaCodecInput)
                    .putBoolean(VirtualCamContract.KEY_SPOOF_CHARACTERISTICS, cfg.spoofCharacteristics)
                    .putLong(VirtualCamContract.KEY_CONFIG_VERSION, cfg.configVersion)
                    .commit()
            }
        }

        fun readFromWorldPrefsSync(context: Context): VirtualCamConfig? {
            return runCatching {
                val sp = getWorldPrefs(context)
                if (!sp.contains(VirtualCamContract.KEY_CONFIG_VERSION)) return null
                VirtualCamConfig(
                    enabled = sp.getBoolean(VirtualCamContract.KEY_ENABLED, true),
                    sourceType = sp.getString(VirtualCamContract.KEY_SOURCE_TYPE, null)
                        ?.let { runCatching { MediaSourceType.valueOf(it) }.getOrNull() }
                        ?: MediaSourceType.TEST_PATTERN,
                    mediaPath = sp.getString(VirtualCamContract.KEY_MEDIA_PATH, "") ?: "",
                    mediaDisplayName = sp.getString(VirtualCamContract.KEY_MEDIA_DISPLAY_NAME, "Built-in SMPTE Studio Pattern")
                        ?: "Built-in SMPTE Studio Pattern",
                    mediaWidth = sp.getInt(VirtualCamContract.KEY_MEDIA_WIDTH, 1280),
                    mediaHeight = sp.getInt(VirtualCamContract.KEY_MEDIA_HEIGHT, 720),
                    mediaRotationMeta = sp.getInt(VirtualCamContract.KEY_MEDIA_ROTATION_META, 0),
                    streamUrl = sp.getString(VirtualCamContract.KEY_STREAM_URL, "") ?: "",
                    rotationMode = sp.getString(VirtualCamContract.KEY_ROTATION_MODE, null)
                        ?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
                        ?: RotationMode.AUTO,
                    mirrorHorizontal = sp.getBoolean(VirtualCamContract.KEY_MIRROR_HORIZONTAL, false),
                    flipVertical = sp.getBoolean(VirtualCamContract.KEY_FLIP_VERTICAL, false),
                    scaleMode = sp.getString(VirtualCamContract.KEY_SCALE_MODE, null)
                        ?.let { runCatching { ScaleMode.valueOf(it) }.getOrNull() }
                        ?: ScaleMode.FIT_CENTER,
                    targetFps = sp.getInt(VirtualCamContract.KEY_TARGET_FPS, 30),
                    audioEnabled = sp.getBoolean(VirtualCamContract.KEY_AUDIO_ENABLED, false),
                    autoRotateMetadata = sp.getBoolean(VirtualCamContract.KEY_AUTO_ROTATE_META, true),
                    livenessEnabled = sp.getBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, false),
                    livenessSpeed = sp.getFloat(VirtualCamContract.KEY_LIVENESS_SPEED, 1.0f),
                    panOffsetX = sp.getFloat(VirtualCamContract.KEY_PAN_OFFSET_X, 0f),
                    panOffsetY = sp.getFloat(VirtualCamContract.KEY_PAN_OFFSET_Y, 0f),
                    zoomLevel = sp.getFloat(VirtualCamContract.KEY_ZOOM_LEVEL, 1.0f),
                    hookCamera2SessionConfig = sp.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA2_SESSION, true),
                    hookImageReaderYuv = sp.getBoolean(VirtualCamContract.KEY_HOOK_IMAGE_READER, true),
                    hookCamera1Legacy = sp.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA1, true),
                    hookMediaCodecInput = sp.getBoolean(VirtualCamContract.KEY_HOOK_MEDIACODEC, true),
                    spoofCharacteristics = sp.getBoolean(VirtualCamContract.KEY_SPOOF_CHARACTERISTICS, true),
                    configVersion = sp.getLong(VirtualCamContract.KEY_CONFIG_VERSION, 1L)
                )
            }.getOrNull()
        }
    }
}

object VirtualCamRuntimeCache {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _config = MutableStateFlow(VirtualCamConfig())
    val config: StateFlow<VirtualCamConfig> = _config.asStateFlow()

    @Volatile
    var latest: VirtualCamConfig = VirtualCamConfig()
        private set

    fun update(newConfig: VirtualCamConfig) {
        latest = newConfig
        _config.value = newConfig
    }

    fun initializeAsync(context: Context) {
        scope.launch {
            VirtualCamPreferences(context.applicationContext).getSnapshot()
        }
    }
}
