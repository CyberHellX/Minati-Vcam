package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.RotationMode
import com.example.model.ScaleMode
import com.example.model.VirtualCamConfig
import com.example.ui.MinatiUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HooksScreen(
    state: MinatiUiState,
    onUpdateConfig: ((VirtualCamConfig) -> VirtualCamConfig) -> Unit,
    onSelectRotation: (RotationMode) -> Unit,
    onSelectScale: (ScaleMode) -> Unit,
    onSelectFps: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val cfg = state.config
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.hooks_pipelines_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.hooks_pipelines_description),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    PipelineToggleRow(
                        title = stringResource(R.string.hook_camera2_title),
                        subtitle = stringResource(R.string.hook_camera2_subtitle),
                        checked = cfg.hookCamera2SessionConfig,
                        testTag = "hook_camera2_switch",
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(hookCamera2SessionConfig = checked) }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    PipelineToggleRow(
                        title = stringResource(R.string.hook_imagereader_title),
                        subtitle = stringResource(R.string.hook_imagereader_subtitle),
                        checked = cfg.hookImageReaderYuv,
                        testTag = "hook_imagereader_switch",
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(hookImageReaderYuv = checked) }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    PipelineToggleRow(
                        title = stringResource(R.string.hook_mediacodec_title),
                        subtitle = stringResource(R.string.hook_mediacodec_subtitle),
                        checked = cfg.hookMediaCodecInput,
                        testTag = "hook_mediacodec_switch",
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(hookMediaCodecInput = checked) }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    PipelineToggleRow(
                        title = stringResource(R.string.hook_camera1_title),
                        subtitle = stringResource(R.string.hook_camera1_subtitle),
                        checked = cfg.hookCamera1Legacy,
                        testTag = "hook_camera1_switch",
                        onCheckedChange = { checked ->
                            onUpdateConfig { it.copy(hookCamera1Legacy = checked) }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    PipelineToggleRow(
                        title = stringResource(R.string.hook_autorotate_title),
                        subtitle = stringResource(R.string.hook_autorotate_subtitle),
                        checked = cfg.autoRotateMetadata && cfg.spoofCharacteristics,
                        testTag = "hook_autorotate_switch",
                        onCheckedChange = { checked ->
                            onUpdateConfig {
                                it.copy(autoRotateMetadata = checked, spoofCharacteristics = checked)
                            }
                        }
                    )
                }
            }
        }

        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.gl_matrix_fps_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Text(
                        text = stringResource(R.string.output_rotation),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        RotationMode.entries.forEach { mode ->
                            FilterChip(
                                selected = cfg.rotationMode == mode,
                                onClick = { onSelectRotation(mode) },
                                label = { Text(stringResource(mode.labelRes)) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("rotation_chip_${mode.name.lowercase()}")
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.aspect_scale_mode),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ScaleMode.entries.forEach { mode ->
                            FilterChip(
                                selected = cfg.scaleMode == mode,
                                onClick = { onSelectScale(mode) },
                                label = { Text(stringResource(mode.labelRes)) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("scale_chip_${mode.name.lowercase()}")
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.target_render_fps),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(24, 30, 60).forEach { fps ->
                            FilterChip(
                                selected = cfg.targetFps == fps,
                                onClick = { onSelectFps(fps) },
                                label = { Text(stringResource(R.string.fps_value, fps)) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
                                ),
                                modifier = Modifier.testTag("fps_chip_$fps")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PipelineToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
