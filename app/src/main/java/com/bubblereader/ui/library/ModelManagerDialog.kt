package com.bubblereader.ui.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bubblereader.data.repository.ModelDownloadState
import com.bubblereader.data.repository.ModelSource
import com.bubblereader.data.repository.ModelUiState
import com.bubblereader.ui.theme.Spacing
import com.bubblereader.ui.theme.monoSmallStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModelManagerDialog(
    modelUiState: ModelUiState,
    onImportFromUri: (Uri) -> Unit,
    onDownloadFromUrl: (String) -> Unit,
    onDeleteCustomModel: () -> Unit,
    onDismiss: () -> Unit
) {
    var urlText by rememberSaveable { mutableStateOf("") }
    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onImportFromUri(uri)
        }
    }
    val isDownloading = modelUiState.downloadState is ModelDownloadState.Downloading

    AlertDialog(
        onDismissRequest = {
            if (!isDownloading) {
                onDismiss()
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
                enabled = !isDownloading
            ) {
                Text("Close")
            }
        },
        title = {
            Text(
                text = "On-device model",
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.m)
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    Row(
                        modifier = Modifier.padding(Spacing.m),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.m)
                    ) {
                        Surface(
                            modifier = Modifier.size(40.dp),
                            shape = if (modelUiState.isYoloActive) {
                                MaterialShapes.Sunny.toShape()
                            } else {
                                MaterialShapes.Cookie6Sided.toShape()
                            },
                            color = if (modelUiState.isYoloActive) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            contentColor = if (modelUiState.isYoloActive) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (modelUiState.isYoloActive) {
                                        Icons.Rounded.AutoAwesome
                                    } else {
                                        Icons.Rounded.Tune
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when (modelUiState.activeSource) {
                                    ModelSource.CUSTOM_FILE -> "YOLOv8 custom model"
                                    ModelSource.BUNDLED_ASSET -> "YOLOv8 bundled asset"
                                    ModelSource.CLASSICAL_CV -> "On-device classical CV"
                                },
                                style = MaterialTheme.typography.titleSmallEmphasized
                            )
                            val detail = if (modelUiState.activeFileSizeBytes > 0) {
                                val mb = modelUiState.activeFileSizeBytes / 1048576.0
                                String.format(Locale.US, "%.2f MB • 100%% offline", mb)
                            } else {
                                "Pure-Kotlin detector • 100% offline"
                            }
                            Text(
                                text = detail,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = monoSmallStyle()
                            )
                        }
                    }
                }

                FilledTonalButton(
                    onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDownloading
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text("Import .tflite file")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Text(
                    text = "Download over HTTPS",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmallEmphasized
                )

                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDownloading,
                    label = { Text("HTTPS model URL") },
                    placeholder = { Text("https://.../bubble_detector.tflite") },
                    singleLine = true
                )

                Button(
                    onClick = { onDownloadFromUrl(urlText) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDownloading && urlText.isNotBlank()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.s))
                    Text(if (isDownloading) "Downloading" else "Download model")
                }

                when (val state = modelUiState.downloadState) {
                    is ModelDownloadState.Downloading -> {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            if (state.progress == null) {
                                LinearWavyProgressIndicator(
                                    modifier = Modifier.fillMaxWidth()
                                )
                                val dlMb = state.downloadedBytes / 1048576.0
                                Text(
                                    text = String.format(Locale.US, "%.1f MB downloaded", dlMb),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = monoSmallStyle()
                                )
                            } else {
                                LinearWavyProgressIndicator(
                                    progress = { state.progress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                val pct = (state.progress * 100).toInt()
                                val dlMb = state.downloadedBytes / 1048576.0
                                val totMb = state.totalBytes / 1048576.0
                                Text(
                                    text = String.format(Locale.US, "%d%% (%.1f / %.1f MB)", pct, dlMb, totMb),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = monoSmallStyle()
                                )
                            }
                        }
                    }

                    is ModelDownloadState.Error -> {
                        Text(
                            text = state.message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    is ModelDownloadState.Success -> {
                        Text(
                            text = state.message,
                            color = MaterialTheme.colorScheme.tertiary,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    ModelDownloadState.Idle -> Unit
                }

                if (modelUiState.hasCustomModel) {
                    OutlinedButton(
                        onClick = onDeleteCustomModel,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isDownloading,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(Spacing.s))
                        Text("Remove custom model")
                    }
                }
            }
        }
    )
}
