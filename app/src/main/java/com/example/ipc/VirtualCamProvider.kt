package com.example.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.example.data.HookLogRepository
import com.example.data.MediaStorageHelper
import com.example.data.VirtualCamPreferences
import com.example.data.VirtualCamRuntimeCache
import com.example.model.LogSeverity
import com.example.model.MediaSourceType
import com.example.model.VirtualCamConfig
import kotlinx.coroutines.runBlocking
import java.io.File

class VirtualCamProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let {
            VirtualCamRuntimeCache.initializeAsync(it)
            LocalMediaBridgeServer.ensureStarted(it)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            VirtualCamContract.METHOD_GET_CONFIG -> {
                val cfg = getFreshConfig(ctx)
                configToBundle(cfg)
            }

            VirtualCamContract.METHOD_REPORT_HOOK -> {
                val pkg = extras?.getString(VirtualCamContract.KEY_LOG_PACKAGE) ?: arg ?: "unknown"
                val pipeline = extras?.getString(VirtualCamContract.KEY_LOG_PIPELINE) ?: "System"
                val msg = extras?.getString(VirtualCamContract.KEY_LOG_MESSAGE) ?: ""
                val sevName = extras?.getString(VirtualCamContract.KEY_LOG_SEVERITY) ?: "INFO"
                val sev = runCatching { LogSeverity.valueOf(sevName) }.getOrDefault(LogSeverity.INFO)
                if (msg.isNotBlank()) {
                    HookLogRepository.addLog(pkg, pipeline, msg, sev)
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            else -> super.call(method, arg, extras)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        if (!mode.startsWith("r")) return null

        val cfg = getFreshConfig(ctx)
        val isVideo = cfg.sourceType == MediaSourceType.VIDEO
        val targetFile = if (cfg.mediaPath.isNotBlank()) {
            File(cfg.mediaPath)
        } else {
            MediaStorageHelper.getActiveMediaFile(ctx, isVideo)
        }

        val mediaRoot = File(ctx.filesDir, "vcam_media").canonicalFile
        val canonicalTarget = runCatching { targetFile.canonicalFile }.getOrNull() ?: return null
        if (!canonicalTarget.path.startsWith(mediaRoot.path)) {
            return null
        }
        if (!canonicalTarget.exists() || !canonicalTarget.isFile) {
            return null
        }

        return ParcelFileDescriptor.open(canonicalTarget, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun getFreshConfig(ctx: Context): VirtualCamConfig {
        VirtualCamPreferences.readFromWorldPrefsSync(ctx)?.let {
            VirtualCamRuntimeCache.update(it)
            return it
        }
        return runBlocking { VirtualCamPreferences(ctx).getSnapshot() }
    }

    private fun configToBundle(cfg: VirtualCamConfig): Bundle {
        return Bundle().apply {
            putBoolean(VirtualCamContract.KEY_ENABLED, cfg.enabled)
            putString(VirtualCamContract.KEY_SOURCE_TYPE, cfg.sourceType.name)
            putString(VirtualCamContract.KEY_MEDIA_PATH, cfg.mediaPath)
            putString(VirtualCamContract.KEY_MEDIA_DISPLAY_NAME, cfg.mediaDisplayName)
            putInt(VirtualCamContract.KEY_MEDIA_WIDTH, cfg.mediaWidth)
            putInt(VirtualCamContract.KEY_MEDIA_HEIGHT, cfg.mediaHeight)
            putInt(VirtualCamContract.KEY_MEDIA_ROTATION_META, cfg.mediaRotationMeta)
            putString(VirtualCamContract.KEY_STREAM_URL, cfg.streamUrl)
            putString(VirtualCamContract.KEY_ROTATION_MODE, cfg.rotationMode.name)
            putInt(VirtualCamContract.KEY_ROTATION_DEGREES, cfg.effectiveRotationDegrees())
            putBoolean(VirtualCamContract.KEY_MIRROR_HORIZONTAL, cfg.mirrorHorizontal)
            putBoolean(VirtualCamContract.KEY_FLIP_VERTICAL, cfg.flipVertical)
            putString(VirtualCamContract.KEY_SCALE_MODE, cfg.scaleMode.name)
            putInt(VirtualCamContract.KEY_TARGET_FPS, cfg.targetFps)
            putBoolean(VirtualCamContract.KEY_AUDIO_ENABLED, cfg.audioEnabled)
            putBoolean(VirtualCamContract.KEY_AUTO_ROTATE_META, cfg.autoRotateMetadata)
            putBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, cfg.livenessEnabled)
            putFloat(VirtualCamContract.KEY_LIVENESS_SPEED, cfg.livenessSpeed)
            putFloat(VirtualCamContract.KEY_PAN_OFFSET_X, cfg.panOffsetX)
            putFloat(VirtualCamContract.KEY_PAN_OFFSET_Y, cfg.panOffsetY)
            putFloat(VirtualCamContract.KEY_ZOOM_LEVEL, cfg.zoomLevel)
            putBoolean(VirtualCamContract.KEY_HOOK_CAMERA2_SESSION, cfg.hookCamera2SessionConfig)
            putBoolean(VirtualCamContract.KEY_HOOK_IMAGE_READER, cfg.hookImageReaderYuv)
            putBoolean(VirtualCamContract.KEY_HOOK_CAMERA1, cfg.hookCamera1Legacy)
            putBoolean(VirtualCamContract.KEY_HOOK_MEDIACODEC, cfg.hookMediaCodecInput)
            putBoolean(VirtualCamContract.KEY_SPOOF_CHARACTERISTICS, cfg.spoofCharacteristics)
            putLong(VirtualCamContract.KEY_CONFIG_VERSION, cfg.configVersion)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
