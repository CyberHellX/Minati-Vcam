package com.example.ui.components

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.R
import com.example.model.LivenessMotion
import com.example.model.MediaSourceType
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Composable
fun VirtualPreviewStage(
    config: VirtualCamConfig,
    modifier: Modifier = Modifier
) {
    val rotationDeg = config.effectiveRotationDegrees()
    val scaleX = if (config.mirrorHorizontal) -1f else 1f
    val scaleY = if (config.flipVertical) -1f else 1f
    val contentScale = when (config.scaleMode) {
        ScaleMode.CENTER_CROP -> ContentScale.Crop
        ScaleMode.FIT_CENTER -> ContentScale.Fit
        ScaleMode.STRETCH -> ContentScale.FillBounds
    }

    var livenessSample by remember(config.livenessEnabled, config.livenessSpeed) {
        mutableStateOf(LivenessMotion.sample(config.livenessEnabled, config.livenessSpeed))
    }
    LaunchedEffect(config.livenessEnabled, config.livenessSpeed) {
        if (!config.livenessEnabled) {
            livenessSample = LivenessMotion.sample(false, 1f)
            return@LaunchedEffect
        }
        while (true) {
            livenessSample = LivenessMotion.sample(true, config.livenessSpeed)
            delay(33L)
        }
    }

    val totalOffsetX = (config.panOffsetX + livenessSample.offsetX).coerceIn(-0.48f, 0.48f)
    val totalOffsetY = (config.panOffsetY + livenessSample.offsetY).coerceIn(-0.48f, 0.48f)
    val totalZoom = config.zoomLevel.coerceIn(0.5f, 3.0f) * livenessSample.zoom

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.background)
            .border(
                width = 1.dp,
                color = if (config.enabled) {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.outline
                },
                shape = RoundedCornerShape(20.dp)
            )
    ) {
        when (config.sourceType) {
            MediaSourceType.VIDEO -> {
                val file = remember(config.mediaPath) {
                    if (config.mediaPath.isNotBlank()) File(config.mediaPath) else null
                }
                if (file != null && file.exists()) {
                    key(file.absolutePath) {
                        VideoTexturePreview(
                            sourcePath = file.absolutePath,
                            fallbackWidth = config.mediaWidth,
                            fallbackHeight = config.mediaHeight,
                            rotationDeg = rotationDeg,
                            tiltDeg = livenessSample.tiltDeg,
                            mirrorHorizontal = config.mirrorHorizontal,
                            flipVertical = config.flipVertical,
                            zoom = totalZoom,
                            offsetX = totalOffsetX,
                            offsetY = totalOffsetY,
                            scaleMode = config.scaleMode,
                            audioEnabled = config.audioEnabled,
                            isStream = false
                        )
                    }
                } else {
                    EmptySourceHint(
                        title = stringResource(R.string.preview_no_video_title),
                        subtitle = stringResource(R.string.preview_no_video_subtitle)
                    )
                }
            }

            MediaSourceType.STREAM -> {
                if (config.streamUrl.isNotBlank()) {
                    key(config.streamUrl) {
                        VideoTexturePreview(
                            sourcePath = config.streamUrl,
                            fallbackWidth = config.mediaWidth,
                            fallbackHeight = config.mediaHeight,
                            rotationDeg = rotationDeg,
                            tiltDeg = livenessSample.tiltDeg,
                            mirrorHorizontal = config.mirrorHorizontal,
                            flipVertical = config.flipVertical,
                            zoom = totalZoom,
                            offsetX = totalOffsetX,
                            offsetY = totalOffsetY,
                            scaleMode = config.scaleMode,
                            audioEnabled = config.audioEnabled,
                            isStream = true
                        )
                    }
                } else {
                    EmptySourceHint(
                        title = stringResource(R.string.preview_no_stream_title),
                        subtitle = stringResource(R.string.preview_no_stream_subtitle)
                    )
                }
            }

            MediaSourceType.IMAGE -> {
                val context = LocalContext.current
                val file = remember(config.mediaPath) {
                    if (config.mediaPath.isNotBlank()) File(config.mediaPath) else null
                }
                if (file != null && file.exists()) {
                    val req = remember(file.absolutePath) {
                        ImageRequest.Builder(context)
                            .data(file)
                            .memoryCacheKey(file.absolutePath)
                            .diskCachePolicy(CachePolicy.DISABLED)
                            .crossfade(false)
                            .build()
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationX = totalOffsetX * size.width
                                translationY = -totalOffsetY * size.height
                                this.scaleX = scaleX * totalZoom
                                this.scaleY = scaleY * totalZoom
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        AsyncImage(
                            model = req,
                            contentDescription = stringResource(R.string.preview_image_content_description),
                            contentScale = contentScale,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { rotationZ = rotationDeg.toFloat() + livenessSample.tiltDeg }
                        )
                    }
                } else {
                    EmptySourceHint(
                        title = stringResource(R.string.preview_no_image_title),
                        subtitle = stringResource(R.string.preview_no_image_subtitle)
                    )
                }
            }

            MediaSourceType.TEST_PATTERN -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = totalOffsetX * size.width
                            translationY = -totalOffsetY * size.height
                            this.scaleX = scaleX * totalZoom
                            this.scaleY = scaleY * totalZoom
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { rotationZ = rotationDeg.toFloat() + livenessSample.tiltDeg }
                    ) {
                        AnimatedSmpteStudioCanvas(fps = config.targetFps)
                    }
                }
            }
        }

        // Top HUD bar (never rotated, mirrored, or shaken)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = if (config.enabled) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f)
                },
                shape = CircleShape
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Videocam,
                        contentDescription = null,
                        tint = if (config.enabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (config.livenessEnabled) stringResource(R.string.preview_virtual_liveness) else stringResource(R.string.mode_virtual),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (config.enabled) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                shape = CircleShape
            ) {
                val zoomSuffix = if (abs(config.zoomLevel - 1.0f) > 0.01f) {
                    " • ${String.format(Locale.US, "%.2fx", config.zoomLevel)}"
                } else ""
                Text(
                    text = "${config.targetFps} FPS • ${rotationDeg}°$zoomSuffix",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        // Bottom metadata bar
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sourceLabel = stringResource(config.sourceType.labelRes)
                val builtinPatternLabel = stringResource(R.string.preview_builtin_smpte_pattern)
                val liveStreamLabel = stringResource(R.string.source_stream)
                val displayName = when (config.mediaDisplayName) {
                    "Built-in SMPTE Studio Pattern" -> builtinPatternLabel
                    "Live Stream" -> liveStreamLabel
                    else -> config.mediaDisplayName.ifBlank { sourceLabel }
                }
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Text(
                    text = "${config.mediaWidth}×${config.mediaHeight}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun VideoTexturePreview(
    sourcePath: String,
    fallbackWidth: Int,
    fallbackHeight: Int,
    rotationDeg: Int,
    tiltDeg: Float,
    mirrorHorizontal: Boolean,
    flipVertical: Boolean,
    zoom: Float,
    offsetX: Float,
    offsetY: Float,
    scaleMode: ScaleMode,
    audioEnabled: Boolean,
    isStream: Boolean
) {
    val context = LocalContext.current
    var errorText by remember(sourcePath) { mutableStateOf<String?>(null) }
    var mediaPlayer by remember(sourcePath) { mutableStateOf<MediaPlayer?>(null) }
    var decoderSurface by remember(sourcePath) { mutableStateOf<Surface?>(null) }
    var videoWidth by remember(sourcePath) { mutableIntStateOf(fallbackWidth.coerceAtLeast(1)) }
    var videoHeight by remember(sourcePath) { mutableIntStateOf(fallbackHeight.coerceAtLeast(1)) }
    var textureViewRef by remember(sourcePath) { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(audioEnabled, mediaPlayer) {
        val vol = if (audioEnabled) 1f else 0f
        runCatching { mediaPlayer?.setVolume(vol, vol) }
    }

    LaunchedEffect(
        textureViewRef,
        videoWidth,
        videoHeight,
        rotationDeg,
        tiltDeg,
        mirrorHorizontal,
        flipVertical,
        zoom,
        offsetX,
        offsetY,
        scaleMode
    ) {
        textureViewRef?.let { tv ->
            applyTextureTransform(
                tv = tv,
                vidW = videoWidth,
                vidH = videoHeight,
                rotationDeg = rotationDeg,
                tiltDeg = tiltDeg,
                mirrorHorizontal = mirrorHorizontal,
                flipVertical = flipVertical,
                zoom = zoom,
                offsetX = offsetX,
                offsetY = offsetY,
                scaleMode = scaleMode
            )
        }
    }

    DisposableEffect(sourcePath) {
        onDispose {
            runCatching { mediaPlayer?.stop() }
            runCatching { mediaPlayer?.release() }
            mediaPlayer = null
            runCatching { decoderSurface?.release() }
            decoderSurface = null
        }
    }

    if (errorText != null) {
        EmptySourceHint(
            title = if (isStream) stringResource(R.string.preview_stream_unavailable_title) else stringResource(R.string.preview_video_unavailable_title),
            subtitle = errorText ?: ""
        )
    } else {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = false
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            textureViewRef = this@apply
                            applyTextureTransform(
                                tv = this@apply,
                                vidW = videoWidth,
                                vidH = videoHeight,
                                rotationDeg = rotationDeg,
                                tiltDeg = tiltDeg,
                                mirrorHorizontal = mirrorHorizontal,
                                flipVertical = flipVertical,
                                zoom = zoom,
                                offsetX = offsetX,
                                offsetY = offsetY,
                                scaleMode = scaleMode
                            )
                            runCatching {
                                val surf = Surface(st)
                                decoderSurface = surf
                                val mp = MediaPlayer().apply {
                                    setSurface(surf)
                                    setDataSource(sourcePath)
                                    isLooping = true
                                    val vol = if (audioEnabled) 1f else 0f
                                    setVolume(vol, vol)
                                    setOnVideoSizeChangedListener { _, vw, vh ->
                                        if (vw > 0 && vh > 0) {
                                            videoWidth = vw
                                            videoHeight = vh
                                        }
                                    }
                                    setOnPreparedListener { it.start() }
                                    setOnErrorListener { _, what, _ ->
                                        errorText = context.getString(R.string.preview_playback_error, what)
                                        true
                                    }
                                    prepareAsync()
                                }
                                mediaPlayer = mp
                            }.onFailure {
                                errorText = it.message ?: context.getString(R.string.preview_unable_open_media)
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                            applyTextureTransform(
                                tv = this@apply,
                                vidW = videoWidth,
                                vidH = videoHeight,
                                rotationDeg = rotationDeg,
                                tiltDeg = tiltDeg,
                                mirrorHorizontal = mirrorHorizontal,
                                flipVertical = flipVertical,
                                zoom = zoom,
                                offsetX = offsetX,
                                offsetY = offsetY,
                                scaleMode = scaleMode
                            )
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            runCatching { mediaPlayer?.stop() }
                            runCatching { mediaPlayer?.release() }
                            mediaPlayer = null
                            runCatching { decoderSurface?.release() }
                            decoderSurface = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }.also { textureViewRef = it }
            },
            update = { tv ->
                applyTextureTransform(
                    tv = tv,
                    vidW = videoWidth,
                    vidH = videoHeight,
                    rotationDeg = rotationDeg,
                    tiltDeg = tiltDeg,
                    mirrorHorizontal = mirrorHorizontal,
                    flipVertical = flipVertical,
                    zoom = zoom,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    scaleMode = scaleMode
                )
            }
        )
    }
}

private fun applyTextureTransform(
    tv: TextureView,
    vidW: Int,
    vidH: Int,
    rotationDeg: Int,
    tiltDeg: Float,
    mirrorHorizontal: Boolean,
    flipVertical: Boolean,
    zoom: Float,
    offsetX: Float,
    offsetY: Float,
    scaleMode: ScaleMode
) {
    val viewW = tv.width.toFloat()
    val viewH = tv.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || vidW <= 0 || vidH <= 0) return

    val cx = viewW / 2f
    val cy = viewH / 2f
    val rot = ((rotationDeg % 360) + 360) % 360

    val matrix = Matrix()
    matrix.setScale(vidW / viewW, vidH / viewH, cx, cy)

    val totalRot = rot.toFloat() + tiltDeg
    if (totalRot != 0f) {
        matrix.postRotate(totalRot, cx, cy)
    }

    val effW = (if (rot == 90 || rot == 270) vidH else vidW).toFloat()
    val effH = (if (rot == 90 || rot == 270) vidW else vidH).toFloat()
    var sx: Float
    var sy: Float
    when (scaleMode) {
        ScaleMode.CENTER_CROP -> {
            val s = max(viewW / effW, viewH / effH)
            sx = s
            sy = s
        }
        ScaleMode.FIT_CENTER -> {
            val s = min(viewW / effW, viewH / effH)
            sx = s
            sy = s
        }
        ScaleMode.STRETCH -> {
            sx = viewW / effW
            sy = viewH / effH
        }
    }

    sx *= zoom
    sy *= zoom
    if (mirrorHorizontal) sx = -sx
    if (flipVertical) sy = -sy
    matrix.postScale(sx, sy, cx, cy)
    matrix.postTranslate(offsetX * viewW, -offsetY * viewH)

    tv.setTransform(matrix)
}

@Composable
private fun AnimatedSmpteStudioCanvas(fps: Int) {
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(fps) {
        val delayMs = (1000L / fps.coerceIn(15, 60)).coerceAtLeast(16L)
        while (true) {
            tick++
            delay(delayMs)
        }
    }

    val cyan = MaterialTheme.colorScheme.primary
    val emerald = MaterialTheme.colorScheme.secondary
    val amber = MaterialTheme.colorScheme.tertiary
    val bg = MaterialTheme.colorScheme.background

    Box(modifier = Modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(color = bg)
            val cols = listOf(
                Color(0xFF1E293B),
                cyan.copy(alpha = 0.25f),
                emerald.copy(alpha = 0.25f),
                amber.copy(alpha = 0.2f),
                Color(0xFF0F172A)
            )
            val barW = size.width / cols.size
            cols.forEachIndexed { index, color ->
                drawRect(
                    color = color,
                    topLeft = Offset(index * barW, 0f),
                    size = Size(barW, size.height)
                )
            }

            val padX = size.width * 0.16f
            val padY = size.height * 0.22f
            drawRect(
                color = bg.copy(alpha = 0.85f),
                topLeft = Offset(padX, padY),
                size = Size(size.width - padX * 2, size.height - padY * 2)
            )
            drawRect(
                color = cyan.copy(alpha = 0.7f),
                topLeft = Offset(padX, padY),
                size = Size(size.width - padX * 2, size.height - padY * 2),
                style = Stroke(width = 2.5f)
            )

            val sweepX = padX + 24f + ((tick * 10f) % (size.width - padX * 2 - 48f).coerceAtLeast(1f))
            drawCircle(
                color = emerald,
                radius = 7f,
                center = Offset(sweepX, size.height - padY - 18f)
            )
        }

        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "MINATI VCAM STUDIO",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Dev: @professorminati • Frame #$tick",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

@Composable
private fun EmptySourceHint(title: String, subtitle: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}
