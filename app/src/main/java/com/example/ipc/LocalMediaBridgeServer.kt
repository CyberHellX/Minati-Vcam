package com.example.ipc

import android.content.Context
import com.example.data.HookLogRepository
import com.example.data.MediaStorageHelper
import com.example.data.VirtualCamPreferences
import com.example.data.VirtualCamRuntimeCache
import com.example.model.LogSeverity
import com.example.model.MediaSourceType
import com.example.model.RotationMode
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Localhost-only (127.0.0.1:47391) binary IPC & media bridge.
 * Bypasses Android 11-17 <queries> Package Visibility and Scoped Storage restrictions
 * so every hooked app (WhatsApp, Telegram, KYC, WebRTC, browsers) receives live config,
 * video/image byte ranges, and can report hook telemetry.
 */
object LocalMediaBridgeServer {

    const val PORT = 47391
    const val CMD_PING = 1
    const val CMD_SIZE = 2
    const val CMD_READ = 3
    const val CMD_GET_CONFIG = 4
    const val CMD_REPORT_HOOK = 5

    private val started = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        Thread({
            try {
                val server = ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))
                while (true) {
                    val client = server.accept()
                    pool.execute { handleClient(appCtx, client) }
                }
            } catch (_: Throwable) {
                started.set(false)
            }
        }, "MinatiVCam-Bridge").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(ctx: Context, socket: Socket) {
        var openRaf: RandomAccessFile? = null
        var openRafPath: String? = null
        try {
            socket.use { s ->
                s.soTimeout = 5000
                val input = DataInputStream(s.getInputStream())
                val output = DataOutputStream(s.getOutputStream())
                var cachedFile: File? = null
                var cachedFileAtMs = 0L
                var readBuf = ByteArray(256 * 1024)

                fun getActiveFileFast(force: Boolean = false): File? {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (force || cachedFile == null || (now - cachedFileAtMs) >= 400L) {
                        cachedFile = resolveActiveFile(ctx)
                        cachedFileAtMs = now
                    }
                    return cachedFile
                }

                while (true) {
                    val cmd = try {
                        input.readInt()
                    } catch (_: Throwable) {
                        break
                    }
                    when (cmd) {
                        CMD_PING -> {
                            output.writeInt(1)
                            output.flush()
                        }

                        CMD_GET_CONFIG -> {
                            val cfg = resolveFreshConfig(ctx)
                            writeConfig(output, cfg)
                            output.flush()
                        }

                        CMD_REPORT_HOOK -> {
                            val pkg = input.readUTF()
                            val pipeline = input.readUTF()
                            val msg = input.readUTF()
                            val sevName = input.readUTF()
                            val sev = runCatching { LogSeverity.valueOf(sevName) }.getOrDefault(LogSeverity.INFO)
                            if (msg.isNotBlank()) {
                                HookLogRepository.addLog(pkg, pipeline, msg, sev)
                            }
                            output.writeInt(1)
                            output.flush()
                        }

                        CMD_SIZE -> {
                            val file = getActiveFileFast(force = true)
                            output.writeLong(if (file != null && file.exists()) file.length() else -1L)
                            output.flush()
                        }

                        CMD_READ -> {
                            val pos = input.readLong()
                            val reqLen = input.readInt().coerceIn(0, 1024 * 1024)
                            val file = getActiveFileFast(force = false)
                            val fileLen = if (file != null && file.exists()) file.length() else -1L
                            if (file == null || fileLen <= 0L || pos < 0 || pos >= fileLen) {
                                output.writeInt(-1)
                                output.flush()
                            } else {
                                if (openRafPath != file.absolutePath || openRaf == null) {
                                    runCatching { openRaf?.close() }
                                    openRaf = RandomAccessFile(file, "r")
                                    openRafPath = file.absolutePath
                                }
                                val avail = (fileLen - pos).coerceAtMost(reqLen.toLong()).toInt()
                                if (avail > readBuf.size) {
                                    readBuf = ByteArray(avail)
                                }
                                val raf = openRaf!!
                                raf.seek(pos)
                                val read = raf.read(readBuf, 0, avail)
                                if (read <= 0) {
                                    output.writeInt(-1)
                                } else {
                                    output.writeInt(read)
                                    output.write(readBuf, 0, read)
                                }
                                output.flush()
                            }
                        }

                        else -> break
                    }
                }
            }
        } finally {
            runCatching { openRaf?.close() }
        }
    }

    private fun resolveFreshConfig(ctx: Context): VirtualCamConfig {
        VirtualCamPreferences.readFromWorldPrefsSync(ctx)?.let {
            VirtualCamRuntimeCache.update(it)
            return it
        }
        val cached = VirtualCamRuntimeCache.latest
        if (cached.mediaPath.isNotBlank() || cached.streamUrl.isNotBlank()) return cached
        return runCatching {
            runBlocking { VirtualCamPreferences(ctx).getSnapshot() }
        }.getOrDefault(cached)
    }

    private fun writeConfig(out: DataOutputStream, cfg: VirtualCamConfig) {
        out.writeBoolean(cfg.enabled)
        out.writeUTF(cfg.sourceType.name)
        out.writeUTF(cfg.mediaPath)
        out.writeUTF(cfg.mediaDisplayName)
        out.writeInt(cfg.mediaWidth)
        out.writeInt(cfg.mediaHeight)
        out.writeInt(cfg.mediaRotationMeta)
        out.writeUTF(cfg.streamUrl)
        out.writeUTF(cfg.rotationMode.name)
        out.writeBoolean(cfg.mirrorHorizontal)
        out.writeBoolean(cfg.flipVertical)
        out.writeUTF(cfg.scaleMode.name)
        out.writeInt(cfg.targetFps)
        out.writeBoolean(cfg.audioEnabled)
        out.writeBoolean(cfg.autoRotateMetadata)
        out.writeBoolean(cfg.livenessEnabled)
        out.writeFloat(cfg.livenessSpeed)
        out.writeFloat(cfg.panOffsetX)
        out.writeFloat(cfg.panOffsetY)
        out.writeFloat(cfg.zoomLevel)
        out.writeBoolean(cfg.hookCamera2SessionConfig)
        out.writeBoolean(cfg.hookImageReaderYuv)
        out.writeBoolean(cfg.hookCamera1Legacy)
        out.writeBoolean(cfg.hookMediaCodecInput)
        out.writeBoolean(cfg.spoofCharacteristics)
        out.writeLong(cfg.configVersion)
    }

    fun readConfigFromStream(input: DataInputStream): VirtualCamConfig {
        val enabled = input.readBoolean()
        val sourceType = runCatching { MediaSourceType.valueOf(input.readUTF()) }
            .getOrDefault(MediaSourceType.TEST_PATTERN)
        val mediaPath = input.readUTF()
        val mediaDisplayName = input.readUTF()
        val mediaWidth = input.readInt()
        val mediaHeight = input.readInt()
        val mediaRotationMeta = input.readInt()
        val streamUrl = input.readUTF()
        val rotationMode = runCatching { RotationMode.valueOf(input.readUTF()) }
            .getOrDefault(RotationMode.AUTO)
        val mirrorHorizontal = input.readBoolean()
        val flipVertical = input.readBoolean()
        val scaleMode = runCatching { ScaleMode.valueOf(input.readUTF()) }
            .getOrDefault(ScaleMode.FIT_CENTER)
        val targetFps = input.readInt()
        val audioEnabled = input.readBoolean()
        val autoRotateMetadata = input.readBoolean()
        val livenessEnabled = input.readBoolean()
        val livenessSpeed = input.readFloat()
        val panOffsetX = input.readFloat()
        val panOffsetY = input.readFloat()
        val zoomLevel = input.readFloat()
        val hookCamera2 = input.readBoolean()
        val hookImageReader = input.readBoolean()
        val hookCamera1 = input.readBoolean()
        val hookMediaCodec = input.readBoolean()
        val spoofChars = input.readBoolean()
        val configVersion = input.readLong()

        return VirtualCamConfig(
            enabled = enabled,
            sourceType = sourceType,
            mediaPath = mediaPath,
            mediaDisplayName = mediaDisplayName,
            mediaWidth = mediaWidth,
            mediaHeight = mediaHeight,
            mediaRotationMeta = mediaRotationMeta,
            streamUrl = streamUrl,
            rotationMode = rotationMode,
            mirrorHorizontal = mirrorHorizontal,
            flipVertical = flipVertical,
            scaleMode = scaleMode,
            targetFps = targetFps,
            audioEnabled = audioEnabled,
            autoRotateMetadata = autoRotateMetadata,
            livenessEnabled = livenessEnabled,
            livenessSpeed = livenessSpeed,
            panOffsetX = panOffsetX,
            panOffsetY = panOffsetY,
            zoomLevel = zoomLevel,
            hookCamera2SessionConfig = hookCamera2,
            hookImageReaderYuv = hookImageReader,
            hookCamera1Legacy = hookCamera1,
            hookMediaCodecInput = hookMediaCodec,
            spoofCharacteristics = spoofChars,
            configVersion = configVersion
        )
    }

    private fun resolveActiveFile(ctx: Context): File? {
        val cfg = resolveFreshConfig(ctx)
        val isVideo = cfg.sourceType == MediaSourceType.VIDEO
        val f = if (cfg.mediaPath.isNotBlank()) File(cfg.mediaPath) else MediaStorageHelper.getActiveMediaFile(ctx, isVideo)
        val root = File(ctx.filesDir, "vcam_media").canonicalFile
        val canonical = runCatching { f.canonicalFile }.getOrNull() ?: return null
        if (!canonical.path.startsWith(root.path)) return null
        return canonical
    }
}
