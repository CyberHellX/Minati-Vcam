package com.example.xposed

import android.app.Application
import android.content.ContentProviderClient
import android.content.Context
import android.media.MediaDataSource
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.example.ipc.LocalMediaBridgeServer
import com.example.ipc.VirtualCamContract
import com.example.model.MediaSourceType
import com.example.model.RotationMode
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class RemoteConfigSnapshot(
    val config: VirtualCamConfig,
    val fetchedAtMs: Long
)

object RemoteConfigClient {
    private const val CACHE_TTL_MS = 350L

    @Volatile
    private var cached: RemoteConfigSnapshot? = null

    @Volatile
    private var appContext: Context? = null

    private val refreshInFlight = AtomicBoolean(false)
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MinatiVCam-IPC").apply { isDaemon = true }
    }

    fun setContext(context: Context?) {
        if (context != null && appContext == null) {
            appContext = context.applicationContext ?: context
        }
    }

    fun resolveContext(): Context? {
        appContext?.let { return it }
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentApp = activityThreadClass.getMethod("currentApplication").invoke(null) as? Application
            currentApp?.applicationContext?.also { appContext = it }
        }.getOrNull()
    }

    fun getConfig(forceRefresh: Boolean = false): VirtualCamConfig {
        val now = android.os.SystemClock.uptimeMillis()
        val snap = cached
        if (!forceRefresh && snap != null) {
            if ((now - snap.fetchedAtMs) >= CACHE_TTL_MS && refreshInFlight.compareAndSet(false, true)) {
                bgExecutor.execute {
                    try {
                        fetchAndStoreConfig()
                    } finally {
                        refreshInFlight.set(false)
                    }
                }
            }
            return snap.config
        }

        return fetchAndStoreConfig()
            ?: snap?.config
            ?: VirtualCamConfig(enabled = true)
    }

    private fun fetchAndStoreConfig(): VirtualCamConfig? {
        val now = android.os.SystemClock.uptimeMillis()

        // Priority 1: ContentProvider IPC
        val ctx = resolveContext()
        val providerCfg = if (ctx != null) fetchConfigFromProvider(ctx) else null
        if (providerCfg != null) {
            cached = RemoteConfigSnapshot(providerCfg, now)
            return providerCfg
        }

        // Priority 2: 127.0.0.1 LocalMediaBridgeServer (never blocked by <queries>)
        val bridgeCfg = fetchConfigFromBridge()
        if (bridgeCfg != null) {
            cached = RemoteConfigSnapshot(bridgeCfg, now)
            return bridgeCfg
        }

        // Priority 3: Modern LibXposed RemotePreferences (API 101/102)
        val xprefsCfg = fetchConfigFromRemotePrefs()
        if (xprefsCfg != null) {
            cached = RemoteConfigSnapshot(xprefsCfg, now)
            return xprefsCfg
        }

        return null
    }

    private fun fetchConfigFromProvider(ctx: Context): VirtualCamConfig? {
        var client: ContentProviderClient? = null
        return try {
            client = ctx.contentResolver.acquireUnstableContentProviderClient(VirtualCamContract.AUTHORITY)
            val bundle = client?.call(VirtualCamContract.METHOD_GET_CONFIG, null, null)
                ?: ctx.contentResolver.call(
                    VirtualCamContract.BASE_URI,
                    VirtualCamContract.METHOD_GET_CONFIG,
                    null,
                    null
                )
            bundle?.let { bundleToConfig(it) }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { client?.close() }
        }
    }

    private fun fetchConfigFromBridge(): VirtualCamConfig? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (refreshInFlight.compareAndSet(false, true)) {
                bgExecutor.execute {
                    try {
                        fetchConfigFromBridgeSync()?.let { cfg ->
                            cached = RemoteConfigSnapshot(cfg, android.os.SystemClock.uptimeMillis())
                        }
                    } finally {
                        refreshInFlight.set(false)
                    }
                }
            }
            return null
        }
        return fetchConfigFromBridgeSync()
    }

    private fun fetchConfigFromBridgeSync(): VirtualCamConfig? {
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", LocalMediaBridgeServer.PORT), 250)
                s.soTimeout = 1000
                val out = DataOutputStream(s.getOutputStream())
                val inp = DataInputStream(s.getInputStream())
                out.writeInt(LocalMediaBridgeServer.CMD_GET_CONFIG)
                out.flush()
                LocalMediaBridgeServer.readConfigFromStream(inp)
            }
        }.getOrNull()
    }

    private fun fetchConfigFromRemotePrefs(): VirtualCamConfig? {
        return runCatching {
            val prefs = LibXposedBridge.getRemotePreferences(VirtualCamContract.XPREFS_NAME) ?: return null
            if (!prefs.contains(VirtualCamContract.KEY_CONFIG_VERSION)) return null

            val srcName = prefs.getString(VirtualCamContract.KEY_SOURCE_TYPE, MediaSourceType.TEST_PATTERN.name)
            val sourceType = runCatching { MediaSourceType.valueOf(srcName ?: "") }
                .getOrDefault(MediaSourceType.TEST_PATTERN)
            val rotName = prefs.getString(VirtualCamContract.KEY_ROTATION_MODE, RotationMode.AUTO.name)
            val rotMode = runCatching { RotationMode.valueOf(rotName ?: "") }
                .getOrDefault(RotationMode.AUTO)
            val scaleName = prefs.getString(VirtualCamContract.KEY_SCALE_MODE, ScaleMode.FIT_CENTER.name)
            val scaleMode = runCatching { ScaleMode.valueOf(scaleName ?: "") }
                .getOrDefault(ScaleMode.FIT_CENTER)

            VirtualCamConfig(
                enabled = prefs.getBoolean(VirtualCamContract.KEY_ENABLED, true),
                sourceType = sourceType,
                mediaPath = prefs.getString(VirtualCamContract.KEY_MEDIA_PATH, "") ?: "",
                mediaDisplayName = prefs.getString(VirtualCamContract.KEY_MEDIA_DISPLAY_NAME, "") ?: "",
                mediaWidth = prefs.getInt(VirtualCamContract.KEY_MEDIA_WIDTH, 1280),
                mediaHeight = prefs.getInt(VirtualCamContract.KEY_MEDIA_HEIGHT, 720),
                mediaRotationMeta = prefs.getInt(VirtualCamContract.KEY_MEDIA_ROTATION_META, 0),
                streamUrl = prefs.getString(VirtualCamContract.KEY_STREAM_URL, "") ?: "",
                rotationMode = rotMode,
                mirrorHorizontal = prefs.getBoolean(VirtualCamContract.KEY_MIRROR_HORIZONTAL, false),
                flipVertical = prefs.getBoolean(VirtualCamContract.KEY_FLIP_VERTICAL, false),
                scaleMode = scaleMode,
                targetFps = prefs.getInt(VirtualCamContract.KEY_TARGET_FPS, 30),
                audioEnabled = prefs.getBoolean(VirtualCamContract.KEY_AUDIO_ENABLED, false),
                autoRotateMetadata = prefs.getBoolean(VirtualCamContract.KEY_AUTO_ROTATE_META, true),
                livenessEnabled = prefs.getBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, false),
                livenessSpeed = prefs.getFloat(VirtualCamContract.KEY_LIVENESS_SPEED, 1.0f),
                panOffsetX = prefs.getFloat(VirtualCamContract.KEY_PAN_OFFSET_X, 0f),
                panOffsetY = prefs.getFloat(VirtualCamContract.KEY_PAN_OFFSET_Y, 0f),
                zoomLevel = prefs.getFloat(VirtualCamContract.KEY_ZOOM_LEVEL, 1.0f),
                hookCamera2SessionConfig = prefs.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA2_SESSION, true),
                hookImageReaderYuv = prefs.getBoolean(VirtualCamContract.KEY_HOOK_IMAGE_READER, true),
                hookCamera1Legacy = prefs.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA1, true),
                hookMediaCodecInput = prefs.getBoolean(VirtualCamContract.KEY_HOOK_MEDIACODEC, true),
                spoofCharacteristics = prefs.getBoolean(VirtualCamContract.KEY_SPOOF_CHARACTERISTICS, true),
                configVersion = prefs.getLong(VirtualCamContract.KEY_CONFIG_VERSION, 1L)
            )
        }.getOrNull()
    }

    fun openMediaFd(mediaPathHint: String = ""): ParcelFileDescriptor? {
        val ctx = resolveContext()
        if (ctx != null) {
            runCatching {
                ctx.contentResolver.openFileDescriptor(VirtualCamContract.MEDIA_URI, "r")
            }.getOrNull()?.let { return it }

            var client: ContentProviderClient? = null
            try {
                client = ctx.contentResolver.acquireUnstableContentProviderClient(VirtualCamContract.AUTHORITY)
                client?.openFile(VirtualCamContract.MEDIA_URI, "r")?.let { return it }
            } catch (_: Throwable) {
            } finally {
                runCatching { client?.close() }
            }
        }

        if (mediaPathHint.isNotBlank()) {
            val f = File(mediaPathHint)
            if (f.exists() && f.canRead()) {
                return runCatching {
                    ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                }.getOrNull()
            }
        }
        return null
    }

    fun openBridgeDataSource(): MediaDataSource? {
        val ds = BridgeMediaDataSource()
        return if (ds.size > 0) ds else null
    }

    fun readImageBytesViaBridge(): ByteArray? {
        return BridgeMediaDataSource().use { ds ->
            val total = ds.size
            if (total <= 0 || total > 24 * 1024 * 1024) return@use null
            val out = ByteArrayOutputStream(total.toInt())
            val chunk = ByteArray(64 * 1024)
            var pos = 0L
            while (pos < total) {
                val r = ds.readAt(pos, chunk, 0, chunk.size)
                if (r <= 0) break
                out.write(chunk, 0, r)
                pos += r
            }
            out.toByteArray()
        }
    }

    fun reportHook(packageName: String, pipeline: String, message: String, severity: String = "INFO") {
        LibXposedBridge.log("MinatiVCam [$packageName][$pipeline]: $message")
        bgExecutor.execute {
            val ctx = resolveContext()
            var reported = false
            if (ctx != null) {
                reported = runCatching {
                    val extras = Bundle().apply {
                        putString(VirtualCamContract.KEY_LOG_PACKAGE, packageName)
                        putString(VirtualCamContract.KEY_LOG_PIPELINE, pipeline)
                        putString(VirtualCamContract.KEY_LOG_MESSAGE, message)
                        putString(VirtualCamContract.KEY_LOG_SEVERITY, severity)
                    }
                    ctx.contentResolver.call(
                        VirtualCamContract.BASE_URI,
                        VirtualCamContract.METHOD_REPORT_HOOK,
                        packageName,
                        extras
                    ) != null
                }.getOrDefault(false)
            }
            if (!reported) {
                runCatching {
                    Socket().use { s ->
                        s.connect(InetSocketAddress("127.0.0.1", LocalMediaBridgeServer.PORT), 250)
                        s.soTimeout = 600
                        val out = DataOutputStream(s.getOutputStream())
                        val inp = DataInputStream(s.getInputStream())
                        out.writeInt(LocalMediaBridgeServer.CMD_REPORT_HOOK)
                        out.writeUTF(packageName)
                        out.writeUTF(pipeline)
                        out.writeUTF(message)
                        out.writeUTF(severity)
                        out.flush()
                        inp.readInt()
                    }
                }
            }
        }
    }

    private fun bundleToConfig(b: Bundle): VirtualCamConfig {
        val sourceType = b.getString(VirtualCamContract.KEY_SOURCE_TYPE)
            ?.let { runCatching { MediaSourceType.valueOf(it) }.getOrNull() }
            ?: MediaSourceType.TEST_PATTERN
        val rotMode = b.getString(VirtualCamContract.KEY_ROTATION_MODE)
            ?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
            ?: RotationMode.AUTO
        val scaleMode = b.getString(VirtualCamContract.KEY_SCALE_MODE)
            ?.let { runCatching { ScaleMode.valueOf(it) }.getOrNull() }
            ?: ScaleMode.FIT_CENTER

        return VirtualCamConfig(
            enabled = b.getBoolean(VirtualCamContract.KEY_ENABLED, true),
            sourceType = sourceType,
            mediaPath = b.getString(VirtualCamContract.KEY_MEDIA_PATH, ""),
            mediaDisplayName = b.getString(VirtualCamContract.KEY_MEDIA_DISPLAY_NAME, ""),
            mediaWidth = b.getInt(VirtualCamContract.KEY_MEDIA_WIDTH, 1280),
            mediaHeight = b.getInt(VirtualCamContract.KEY_MEDIA_HEIGHT, 720),
            mediaRotationMeta = b.getInt(VirtualCamContract.KEY_MEDIA_ROTATION_META, 0),
            streamUrl = b.getString(VirtualCamContract.KEY_STREAM_URL, ""),
            rotationMode = rotMode,
            mirrorHorizontal = b.getBoolean(VirtualCamContract.KEY_MIRROR_HORIZONTAL, false),
            flipVertical = b.getBoolean(VirtualCamContract.KEY_FLIP_VERTICAL, false),
            scaleMode = scaleMode,
            targetFps = b.getInt(VirtualCamContract.KEY_TARGET_FPS, 30),
            audioEnabled = b.getBoolean(VirtualCamContract.KEY_AUDIO_ENABLED, false),
            autoRotateMetadata = b.getBoolean(VirtualCamContract.KEY_AUTO_ROTATE_META, true),
            livenessEnabled = b.getBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, false),
            livenessSpeed = b.getFloat(VirtualCamContract.KEY_LIVENESS_SPEED, 1.0f),
            panOffsetX = b.getFloat(VirtualCamContract.KEY_PAN_OFFSET_X, 0f),
            panOffsetY = b.getFloat(VirtualCamContract.KEY_PAN_OFFSET_Y, 0f),
            zoomLevel = b.getFloat(VirtualCamContract.KEY_ZOOM_LEVEL, 1.0f),
            hookCamera2SessionConfig = b.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA2_SESSION, true),
            hookImageReaderYuv = b.getBoolean(VirtualCamContract.KEY_HOOK_IMAGE_READER, true),
            hookCamera1Legacy = b.getBoolean(VirtualCamContract.KEY_HOOK_CAMERA1, true),
            hookMediaCodecInput = b.getBoolean(VirtualCamContract.KEY_HOOK_MEDIACODEC, true),
            spoofCharacteristics = b.getBoolean(VirtualCamContract.KEY_SPOOF_CHARACTERISTICS, true),
            configVersion = b.getLong(VirtualCamContract.KEY_CONFIG_VERSION, 1L)
        )
    }

    private class BridgeMediaDataSource : MediaDataSource() {
        private var socket: Socket? = null
        private var input: DataInputStream? = null
        private var output: DataOutputStream? = null
        private val cachedSize: Long by lazy { querySize() }

        @Synchronized
        private fun ensureConnected(): Boolean {
            if (socket != null && socket?.isConnected == true && socket?.isClosed == false) return true
            return runCatching {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", LocalMediaBridgeServer.PORT), 600)
                s.soTimeout = 3000
                socket = s
                input = DataInputStream(s.getInputStream())
                output = DataOutputStream(s.getOutputStream())
                true
            }.getOrDefault(false)
        }

        @Synchronized
        private fun querySize(): Long {
            if (!ensureConnected()) return -1L
            return runCatching {
                output!!.writeInt(LocalMediaBridgeServer.CMD_SIZE)
                output!!.flush()
                input!!.readLong()
            }.getOrElse {
                close()
                -1L
            }
        }

        override fun getSize(): Long = cachedSize

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size <= 0) return 0
            if (!ensureConnected()) return -1
            return runCatching {
                output!!.writeInt(LocalMediaBridgeServer.CMD_READ)
                output!!.writeLong(position)
                output!!.writeInt(size)
                output!!.flush()
                val read = input!!.readInt()
                if (read <= 0) return@runCatching -1
                input!!.readFully(buffer, offset, read)
                read
            }.getOrElse {
                close()
                -1
            }
        }

        @Synchronized
        override fun close() {
            runCatching { socket?.close() }
            socket = null
            input = null
            output = null
        }
    }
}
