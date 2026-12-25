package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.HookLogRepository
import com.example.data.MediaStorageHelper
import com.example.data.VirtualCamPreferences
import com.example.data.VirtualCamRuntimeCache
import com.example.ipc.LocalMediaBridgeServer
import com.example.ipc.VirtualCamContract
import com.example.model.HookLogEntry
import com.example.model.LogSeverity
import com.example.model.MediaSourceType
import com.example.model.RotationMode
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import com.example.overlay.FloatingControlService
import com.example.xposed.SelfHookStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MinatiUiState(
    val config: VirtualCamConfig = VirtualCamConfig(),
    val isModuleActive: Boolean = false,
    val isOverlayRunning: Boolean = false,
    val logs: List<HookLogEntry> = emptyList(),
    val statusBannerMessage: String? = null
)

class MinatiVCamViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = VirtualCamPreferences(application)
    private val statusMessage = MutableStateFlow<String?>(null)

    val uiState: StateFlow<MinatiUiState> = combine(
        prefs.configFlow,
        FloatingControlService.isRunning,
        HookLogRepository.logs,
        statusMessage,
        SelfHookStatus.isActiveFlow
    ) { config, overlayRunning, logs, banner, selfActive ->
        VirtualCamRuntimeCache.update(config)
        val selfPkg = application.packageName
        val remoteHookSeen = logs.any { it.packageName != selfPkg }
        MinatiUiState(
            config = config,
            isModuleActive = selfActive || SelfHookStatus.isModuleActive() || remoteHookSeen,
            isOverlayRunning = overlayRunning,
            logs = logs,
            statusBannerMessage = banner
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MinatiUiState(
            isModuleActive = SelfHookStatus.isModuleActive(),
            isOverlayRunning = FloatingControlService.isRunning.value
        )
    )

    init {
        LocalMediaBridgeServer.ensureStarted(application)
        viewModelScope.launch {
            val snap = prefs.getSnapshot()
            if (snap.enabled) {
                FloatingControlService.startBridge(application)
            }
        }
        HookLogRepository.addLog(
            packageName = application.packageName,
            pipeline = "System",
            message = "Minati VCam initialized (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}) • LSPosed Scope active • Dev @professorminati",
            severity = LogSeverity.INFO
        )
    }

    fun toggleMasterEnabled() {
        viewModelScope.launch {
            var armedNow = false
            prefs.update { cfg ->
                val next = !cfg.enabled
                armedNow = next
                HookLogRepository.addLog(
                    getApplication<Application>().packageName,
                    "Engine",
                    if (next) "Virtual Camera Engine ARMED (Bridge Active)" else "Virtual Camera Engine STANDBY",
                    if (next) LogSeverity.SUCCESS else LogSeverity.WARN
                )
                cfg.copy(enabled = next)
            }
            if (armedNow) {
                FloatingControlService.startBridge(getApplication())
            } else if (!FloatingControlService.isRunning.value) {
                FloatingControlService.stop(getApplication())
            }
        }
    }

    fun toggleLiveness() {
        viewModelScope.launch {
            prefs.update { cfg ->
                val next = !cfg.livenessEnabled
                HookLogRepository.addLog(
                    getApplication<Application>().packageName,
                    "Liveness",
                    if (next) "Liveness micro-shake ENABLED (${String.format("%.1f", cfg.livenessSpeed)}x)"
                    else "Liveness micro-shake DISABLED",
                    LogSeverity.SUCCESS
                )
                cfg.copy(livenessEnabled = next)
            }
        }
    }

    fun setLivenessSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.3f, 3.0f)
        viewModelScope.launch {
            prefs.update { cfg ->
                cfg.copy(livenessSpeed = clamped)
            }
        }
    }

    fun selectSourceType(type: MediaSourceType) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val probedVideo = if (type == MediaSourceType.VIDEO) {
                MediaStorageHelper.probeMediaFile(
                    MediaStorageHelper.getActiveMediaFile(app, isVideo = true),
                    isVideo = true
                )
            } else null
            val probedImage = if (type == MediaSourceType.IMAGE) {
                MediaStorageHelper.probeMediaFile(
                    MediaStorageHelper.getActiveMediaFile(app, isVideo = false),
                    isVideo = false
                )
            } else null

            prefs.update { cur ->
                val base = if (type != cur.sourceType) {
                    cur.resetFrameAdjustments()
                } else {
                    cur
                }
                when (type) {
                    MediaSourceType.VIDEO -> {
                        if (probedVideo != null) {
                            base.copy(
                                sourceType = type,
                                mediaPath = probedVideo.localPath,
                                mediaWidth = probedVideo.width,
                                mediaHeight = probedVideo.height,
                                mediaRotationMeta = probedVideo.rotationDegrees
                            )
                        } else {
                            base.copy(sourceType = type)
                        }
                    }
                    MediaSourceType.IMAGE -> {
                        if (probedImage != null) {
                            base.copy(
                                sourceType = type,
                                mediaPath = probedImage.localPath,
                                mediaWidth = probedImage.width,
                                mediaHeight = probedImage.height,
                                mediaRotationMeta = 0
                            )
                        } else {
                            base.copy(sourceType = type)
                        }
                    }
                    else -> base.copy(sourceType = type)
                }
            }
        }
    }

    fun importVideoUri(uri: Uri) {
        viewModelScope.launch {
            val info = MediaStorageHelper.importMedia(getApplication(), uri, isVideo = true)
            if (info != null) {
                prefs.update {
                    it.resetFrameAdjustments().copy(
                        sourceType = MediaSourceType.VIDEO,
                        mediaPath = info.localPath,
                        mediaDisplayName = info.displayName,
                        mediaWidth = info.width,
                        mediaHeight = info.height,
                        mediaRotationMeta = info.rotationDegrees
                    )
                }
                FloatingControlService.startBridge(getApplication())
                HookLogRepository.addLog(
                    getApplication<Application>().packageName,
                    "Media",
                    "Loaded video: ${info.displayName} (${info.width}x${info.height}, meta ${info.rotationDegrees}°)",
                    LogSeverity.SUCCESS
                )
                statusMessage.value = getApplication<Application>().getString(R.string.status_loaded, info.displayName)
            } else {
                statusMessage.value = getApplication<Application>().getString(R.string.status_failed_import_video)
            }
        }
    }

    fun importImageUri(uri: Uri) {
        viewModelScope.launch {
            val info = MediaStorageHelper.importMedia(getApplication(), uri, isVideo = false)
            if (info != null) {
                prefs.update {
                    it.resetFrameAdjustments().copy(
                        sourceType = MediaSourceType.IMAGE,
                        mediaPath = info.localPath,
                        mediaDisplayName = info.displayName,
                        mediaWidth = info.width,
                        mediaHeight = info.height,
                        mediaRotationMeta = 0
                    )
                }
                FloatingControlService.startBridge(getApplication())
                HookLogRepository.addLog(
                    getApplication<Application>().packageName,
                    "Media",
                    "Loaded image: ${info.displayName} (${info.width}x${info.height})",
                    LogSeverity.SUCCESS
                )
                statusMessage.value = getApplication<Application>().getString(R.string.status_loaded, info.displayName)
            } else {
                statusMessage.value = getApplication<Application>().getString(R.string.status_failed_import_image)
            }
        }
    }

    fun setStreamUrl(url: String) {
        val cleaned = url.trim()
        viewModelScope.launch {
            prefs.update {
                it.resetFrameAdjustments().copy(
                    sourceType = MediaSourceType.STREAM,
                    streamUrl = cleaned,
                    mediaDisplayName = if (cleaned.isNotEmpty()) cleaned else "Live Stream"
                )
            }
            HookLogRepository.addLog(
                getApplication<Application>().packageName,
                "Stream",
                "Configured stream source: $cleaned",
                LogSeverity.INFO
            )
        }
    }

    private fun VirtualCamConfig.resetFrameAdjustments(): VirtualCamConfig = copy(
        rotationMode = RotationMode.AUTO,
        mirrorHorizontal = false,
        flipVertical = false,
        scaleMode = ScaleMode.FIT_CENTER,
        panOffsetX = 0f,
        panOffsetY = 0f,
        zoomLevel = 1.0f
    )

    fun cycleRotation() {
        viewModelScope.launch {
            prefs.update { cfg ->
                val order = listOf(
                    RotationMode.DEG_0,
                    RotationMode.DEG_90,
                    RotationMode.DEG_180,
                    RotationMode.DEG_270
                )
                val currentIdx = order.indexOf(cfg.rotationMode)
                val nextMode = if (currentIdx < 0) RotationMode.DEG_90 else order[(currentIdx + 1) % order.size]
                cfg.copy(rotationMode = nextMode)
            }
        }
    }

    fun setRotationMode(mode: RotationMode) {
        viewModelScope.launch { prefs.update { it.copy(rotationMode = mode) } }
    }

    fun toggleMirror() {
        viewModelScope.launch { prefs.update { it.copy(mirrorHorizontal = !it.mirrorHorizontal) } }
    }

    fun toggleFlip() {
        viewModelScope.launch { prefs.update { it.copy(flipVertical = !it.flipVertical) } }
    }

    fun toggleAudio() {
        viewModelScope.launch { prefs.update { it.copy(audioEnabled = !it.audioEnabled) } }
    }

    fun setScaleMode(mode: ScaleMode) {
        viewModelScope.launch { prefs.update { it.copy(scaleMode = mode) } }
    }

    fun setTargetFps(fps: Int) {
        viewModelScope.launch { prefs.update { it.copy(targetFps = fps) } }
    }

    fun updateHookSetting(transform: (VirtualCamConfig) -> VirtualCamConfig) {
        viewModelScope.launch { prefs.update(transform) }
    }

    fun runIpcSelfDiagnostic() {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val bundle = runCatching {
                ctx.contentResolver.call(
                    VirtualCamContract.BASE_URI,
                    VirtualCamContract.METHOD_GET_CONFIG,
                    null,
                    null
                )
            }.getOrNull()

            if (bundle != null) {
                val live = bundle.getBoolean(VirtualCamContract.KEY_LIVENESS_ENABLED, false)
                val src = bundle.getString(VirtualCamContract.KEY_SOURCE_TYPE, "UNKNOWN")
                HookLogRepository.addLog(
                    ctx.packageName,
                    "IPC-Check",
                    "Provider + RemotePrefs + 127.0.0.1 Bridge READY (source=$src, liveness=$live)",
                    LogSeverity.SUCCESS
                )
                statusMessage.value = getApplication<Application>().getString(R.string.status_ipc_bridge_ok)
            } else {
                HookLogRepository.addLog(
                    ctx.packageName,
                    "IPC-Check",
                    "VirtualCamProvider call failed",
                    LogSeverity.WARN
                )
                statusMessage.value = getApplication<Application>().getString(R.string.status_ipc_check_failed)
            }
        }
    }

    fun clearLogs() {
        HookLogRepository.clear()
    }

    fun consumeBanner() {
        statusMessage.value = null
    }
}
