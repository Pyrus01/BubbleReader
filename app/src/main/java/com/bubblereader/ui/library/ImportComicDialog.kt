package com.bubblereader.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bubblereader.data.model.ReadingDirection
import com.bubblereader.data.model.ReadingMode
import com.bubblereader.ui.theme.Spacing
import com.bubblereader.ui.theme.monoSmallStyle
import com.bubblereader.worker.BatchImportProgress
import com.bubblereader.worker.PendingComicImport

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ImportComicDialog(
    pendingItems: List<PendingComicImport>,
    importProgress: BatchImportProgress?,
    onConfirm: (singleTitle: String?, readingDirection: ReadingDirection, readingMode: ReadingMode) -> Unit,
    onRemoveItem: (PendingComicImport) -> Unit,
    onDismiss: () -> Unit
) {
    val firstItem = pendingItems.firstOrNull() ?: return
    val isBatch = pendingItems.size > 1
    val isImporting = importProgress != null

    var title by rememberSaveable(firstItem.uri.toString()) { mutableStateOf(firstItem.suggestedTitle) }
    var direction by rememberSaveable { mutableStateOf(ReadingDirection.LTR) }
    var readingMode by rememberSaveable { mutableStateOf(ReadingMode.PAGED) }

    AlertDialog(
        onDismissRequest = {
            if (!isImporting) {
                onDismiss()
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(if (isBatch) null else title, direction, readingMode) },
                shapes = ButtonDefaults.shapes(),
                enabled = !isImporting && (isBatch || title.isNotBlank())
            ) {
                Text(if (isBatch) "Queue ${pendingItems.size}" else "Import")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
                enabled = !isImporting
            ) {
                Text("Cancel")
            }
        },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s)
            ) {
                Text(
                    text = if (isBatch) "Import ${pendingItems.size} comics" else "Import comic",
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.headlineSmall
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Text(
                        text = if (isBatch) "QUEUE" else firstItem.format,
                        modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
                        maxLines = 1,
                        style = monoSmallStyle()
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.l)
            ) {
                if (!isBatch) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isImporting,
                        label = { Text("Title") },
                        singleLine = true
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(
                        text = "Reading direction",
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleSmallEmphasized
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
                    ) {
                        ToggleButton(
                            checked = direction == ReadingDirection.LTR,
                            onCheckedChange = { if (it) direction = ReadingDirection.LTR },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton },
                            enabled = !isImporting,
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes()
                        ) {
                            Text(
                                text = "Western LTR",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        ToggleButton(
                            checked = direction == ReadingDirection.RTL,
                            onCheckedChange = { if (it) direction = ReadingDirection.RTL },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton },
                            enabled = !isImporting,
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes()
                        ) {
                            Text(
                                text = "Manga RTL",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Text(
                        text = if (isBatch) {
                            "Applies to all ${pendingItems.size} issues. Processed 1 at a time in the background."
                        } else if (direction == ReadingDirection.LTR) {
                            "Left-to-right speech bubble sequence"
                        } else {
                            "Right-to-left speech bubble sequence"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(
                        text = "Viewing mode",
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleSmallEmphasized
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
                    ) {
                        ToggleButton(
                            checked = readingMode == ReadingMode.PAGED,
                            onCheckedChange = { if (it) readingMode = ReadingMode.PAGED },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton },
                            enabled = !isImporting,
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes()
                        ) {
                            Text(
                                text = "Paged",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        ToggleButton(
                            checked = readingMode == ReadingMode.WEBTOON,
                            onCheckedChange = { if (it) readingMode = ReadingMode.WEBTOON },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton },
                            enabled = !isImporting,
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes()
                        ) {
                            Text(
                                text = "Webtoon",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Text(
                        text = if (readingMode == ReadingMode.WEBTOON) {
                            "Continuous vertical long-strip scroll with pinch zoom & tap-to-enlarge bubbles"
                        } else {
                            "Single-page view with guided speech bubble zoom"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (isBatch) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                    ) {
                        itemsIndexed(
                            items = pendingItems,
                            key = { _, item -> item.uri.toString() }
                        ) { index, item ->
                            val topCorner = if (index == 0) 16.dp else 4.dp
                            val bottomCorner = if (index == pendingItems.lastIndex) 16.dp else 4.dp
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(
                                    topStart = topCorner,
                                    topEnd = topCorner,
                                    bottomEnd = bottomCorner,
                                    bottomStart = bottomCorner
                                ),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = Spacing.m,
                                            top = Spacing.xs,
                                            end = Spacing.xs,
                                            bottom = Spacing.xs
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.s)
                                ) {
                                    Text(
                                        text = "#${index + 1}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = monoSmallStyle()
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = item.suggestedTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMediumEmphasized
                                        )
                                        Text(
                                            text = item.format,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            style = monoSmallStyle()
                                        )
                                    }
                                    IconButton(
                                        onClick = { onRemoveItem(item) },
                                        modifier = Modifier.size(48.dp),
                                        enabled = !isImporting
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Remove ${item.suggestedTitle}",
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (importProgress != null) {
                    if (isBatch) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(Spacing.s)
                        ) {
                            LinearWavyProgressIndicator(
                                progress = { importProgress.fraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "Copying ${importProgress.currentIndex} of ${importProgress.totalCount} • ${importProgress.currentTitle}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = monoSmallStyle()
                            )
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.m)
                        ) {
                            LoadingIndicator(modifier = Modifier.size(28.dp))
                            Text(
                                text = "Copying comic to library",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    )
}
