package com.ezviz.recorder

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class FileSortMode(val label: String) {
    NEWEST("Newest"),
    OLDEST("Oldest"),
    LARGEST("Largest"),
}

private data class RecordedClip(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isActive: Boolean,
)

private data class DateFolderItem(
    val folder: File,
    val dateName: String,
    val clips: List<RecordedClip>,
    val totalBytes: Long,
    val hasActiveClip: Boolean,
)

private data class RecordingsIndex(
    val folders: List<DateFolderItem> = emptyList(),
    val totalClips: Int = 0,
    val totalBytes: Long = 0L,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    recordingsDirPath: String,
    maxStorageGb: Int,
    activeFilePath: String,
    refreshSignal: Int,
    selectedDate: String?,
    onSelectDate: (String?) -> Unit,
    onFeedback: (message: String, isError: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val statusColors = LocalStatusColors.current

    var index by remember { mutableStateOf(RecordingsIndex()) }
    var loading by remember { mutableStateOf(false) }
    var sortMode by remember { mutableStateOf(FileSortMode.NEWEST) }
    var detailClip by remember { mutableStateOf<RecordedClip?>(null) }
    var pendingDeleteClip by remember { mutableStateOf<RecordedClip?>(null) }
    var pendingDeleteFolder by remember { mutableStateOf<DateFolderItem?>(null) }

    BackHandler(enabled = selectedDate != null) {
        onSelectDate(null)
    }

    suspend fun reload() {
        loading = true
        val scanned = withContext(Dispatchers.IO) {
            scanRecordings(recordingsDirPath, activeFilePath)
        }
        index = scanned
        if (selectedDate != null && scanned.folders.none { it.dateName == selectedDate }) {
            onSelectDate(null)
        }
        loading = false
    }

    LaunchedEffect(recordingsDirPath, activeFilePath, refreshSignal) {
        reload()
    }

    val currentFolder = selectedDate?.let { d -> index.folders.find { it.dateName == d } }
    val limitBytes = maxStorageGb.coerceAtLeast(0) * 1_000_000_000L

    val sortedFolders = remember(index.folders, sortMode) {
        when (sortMode) {
            FileSortMode.NEWEST -> index.folders.sortedByDescending { it.dateName }
            FileSortMode.OLDEST -> index.folders.sortedBy { it.dateName }
            FileSortMode.LARGEST -> index.folders.sortedByDescending { it.totalBytes }
        }
    }

    val sortedClips = remember(currentFolder, sortMode) {
        val list = currentFolder?.clips.orEmpty()
        when (sortMode) {
            FileSortMode.NEWEST -> list.sortedByDescending { it.name }
            FileSortMode.OLDEST -> list.sortedBy { it.name }
            FileSortMode.LARGEST -> list.sortedByDescending { it.sizeBytes }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(modifier = Modifier.height(2.dp))

        // Storage Summary Card (100% MaterialTheme.colorScheme)
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (currentFolder != null) {
                                currentFolder.dateName
                            } else if (limitBytes > 0L) {
                                "${formatFileBytes(index.totalBytes)} / $maxStorageGb GB"
                            } else {
                                formatFileBytes(index.totalBytes)
                            },
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (currentFolder != null) {
                                "${currentFolder.clips.size} clips • ${formatFileBytes(currentFolder.totalBytes)}"
                            } else {
                                "${index.totalClips} clips across ${index.folders.size} days"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            text = if (loading) "Scanning…" else if (limitBytes > 0L) "FIFO ON" else "NO CAP",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                if (limitBytes > 0L) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val ratio = (index.totalBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
                    val barColor = when {
                        ratio >= 0.9f -> MaterialTheme.colorScheme.error
                        ratio >= 0.75f -> statusColors.warning
                        else -> MaterialTheme.colorScheme.primary
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(ratio)
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(barColor),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = recordingsDirPath.ifBlank { "Waiting for :engine…" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Signature Material 3 SingleChoiceSegmentedButtonRow for sorting
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            FileSortMode.entries.forEachIndexed { idx, mode ->
                SegmentedButton(
                    selected = sortMode == mode,
                    onClick = { sortMode = mode },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = FileSortMode.entries.size),
                    label = {
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    },
                )
            }
        }

        // PullToRefreshBox + smooth Crossfade between folder & clip levels
        PullToRefreshBox(
            isRefreshing = loading,
            onRefresh = { scope.launch { reload() } },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Crossfade(
                targetState = currentFolder,
                label = "filesFolderTransition",
            ) { folder ->
                if (folder == null) {
                    if (sortedFolders.isEmpty()) {
                        EmptyFilesCard(
                            title = if (loading) "Scanning storage…" else "No recordings yet",
                            subtitle = "Pull down to refresh. Recorded fMP4 clips are grouped by date (YYYY-MM-DD).",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            items(sortedFolders, key = { it.dateName }) { item ->
                                DateFolderCard(
                                    item = item,
                                    onOpen = { onSelectDate(item.dateName) },
                                    onDelete = { pendingDeleteFolder = item },
                                )
                            }
                        }
                    }
                } else {
                    if (sortedClips.isEmpty()) {
                        EmptyFilesCard(
                            title = "Folder is empty",
                            subtitle = "No .mp4 files left inside ${folder.dateName}.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            items(sortedClips, key = { it.file.absolutePath }) { clip ->
                                ClipCard(
                                    clip = clip,
                                    onOpenDetails = { detailClip = clip },
                                    onPlay = {
                                        val err = openClip(context, clip.file, share = false)
                                        if (err != null) onFeedback(err, true)
                                    },
                                    onShare = {
                                        val err = openClip(context, clip.file, share = true)
                                        if (err != null) onFeedback(err, true)
                                    },
                                    onDelete = { pendingDeleteClip = clip },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // M3 ModalBottomSheet for clip metadata & actions
    val activeSheetClip = detailClip
    if (activeSheetClip != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val fullTimestamp = remember(activeSheetClip.lastModifiedMs) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(activeSheetClip.lastModifiedMs))
        }
        ModalBottomSheet(
            onDismissRequest = { detailClip = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = activeSheetClip.name,
                        style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeSheetClip.isActive) {
                        LiveTag()
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                ListItem(
                    headlineContent = { Text("Size") },
                    supportingContent = { Text(formatFileBytes(activeSheetClip.sizeBytes)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text("Last Updated") },
                    supportingContent = { Text(fullTimestamp) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text("Path") },
                    supportingContent = {
                        Text(
                            text = activeSheetClip.file.absolutePath,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            detailClip = null
                            val err = openClip(context, activeSheetClip.file, share = false)
                            if (err != null) onFeedback(err, true)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_play),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Play")
                    }
                    FilledTonalButton(
                        onClick = {
                            detailClip = null
                            val err = openClip(context, activeSheetClip.file, share = true)
                            if (err != null) onFeedback(err, true)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_share),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share")
                    }
                }

                OutlinedButton(
                    onClick = {
                        detailClip = null
                        pendingDeleteClip = activeSheetClip
                    },
                    enabled = !activeSheetClip.isActive,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    border = BorderStroke(
                        1.dp,
                        if (activeSheetClip.isActive) MaterialTheme.colorScheme.outlineVariant
                        else MaterialTheme.colorScheme.error.copy(alpha = 0.6f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (activeSheetClip.isActive) "Active Recording (Protected)" else "Delete Clip")
                }
            }
        }
    }

    val clipToDelete = pendingDeleteClip
    if (clipToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteClip = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete clip?") },
            text = {
                Text(
                    text = "${clipToDelete.name} (${formatFileBytes(clipToDelete.sizeBytes)}) will be permanently deleted.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteClip = null
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                deleteClipAndCleanup(clipToDelete.file, recordingsDirPath)
                            }
                            onFeedback(
                                if (ok) "Deleted ${clipToDelete.name}" else "Failed to delete ${clipToDelete.name}",
                                !ok,
                            )
                            reload()
                        }
                    },
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteClip = null }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
        )
    }

    val folderToDelete = pendingDeleteFolder
    if (folderToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteFolder = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete ${folderToDelete.dateName}?") },
            text = {
                Text(
                    text = "All ${folderToDelete.clips.size} clips (${formatFileBytes(folderToDelete.totalBytes)}) will be permanently deleted.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteFolder = null
                        scope.launch {
                            val deletedCount = withContext(Dispatchers.IO) {
                                deleteFolder(folderToDelete.folder)
                            }
                            onFeedback("Deleted $deletedCount clips from ${folderToDelete.dateName}", false)
                            reload()
                        }
                    },
                ) {
                    Text("Delete All", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteFolder = null }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
        )
    }
}

@Composable
private fun DateFolderCard(
    item: DateFolderItem,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(
            1.dp,
            if (item.hasActiveClip) statusColors.recording.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = if (item.hasActiveClip) statusColors.recordingContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder),
                        contentDescription = null,
                        tint = if (item.hasActiveClip) statusColors.recording
                        else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = item.dateName,
                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (item.hasActiveClip) {
                        LiveTag()
                    }
                }
                Text(
                    text = "${item.clips.size} clips • ${formatFileBytes(item.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = onDelete,
                enabled = !item.hasActiveClip,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = "Delete folder",
                    tint = if (item.hasActiveClip) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        }
    }
}

@Composable
private fun ClipCard(
    clip: RecordedClip,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusColors = LocalStatusColors.current
    val timeLabel = remember(clip.lastModifiedMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clip.lastModifiedMs))
    }

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(
            1.dp,
            if (clip.isActive) statusColors.recording.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDetails),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    color = if (clip.isActive) statusColors.recordingContainer
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.size(40.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_video_file),
                            contentDescription = null,
                            tint = if (clip.isActive) statusColors.recording
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = clip.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (clip.isActive) {
                            LiveTag()
                        }
                    }
                    Text(
                        text = "${formatFileBytes(clip.sizeBytes)} • updated $timeLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = onDelete,
                    enabled = !clip.isActive,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = "Delete clip",
                        tint = if (clip.isActive) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onPlay,
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_play),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Play")
                }
                FilledTonalButton(
                    onClick = onShare,
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_share),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Share")
                }
            }
        }
    }
}

@Composable
private fun LiveTag() {
    val statusColors = LocalStatusColors.current
    Surface(
        color = statusColors.recordingContainer,
        shape = RoundedCornerShape(999.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(statusColors.recording),
            )
            Text(
                text = "LIVE",
                style = MaterialTheme.typography.labelSmall,
                color = statusColors.onRecordingContainer,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun EmptyFilesCard(title: String, subtitle: String) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = CircleShape,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun scanRecordings(rootPath: String, activeFilePath: String): RecordingsIndex {
    if (rootPath.isBlank()) return RecordingsIndex()
    val root = File(rootPath)
    if (!root.exists() || !root.isDirectory) return RecordingsIndex()

    val activeCanonical = canonicalOrAbsolute(activeFilePath)
    val children = root.listFiles() ?: return RecordingsIndex()
    val folderItems = mutableListOf<DateFolderItem>()
    var totalClips = 0
    var totalBytes = 0L

    val rootMp4s = mutableListOf<RecordedClip>()

    for (entry in children) {
        if (entry.isDirectory) {
            val mp4s = entry.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".mp4", ignoreCase = true) }
                ?.map { file ->
                    val canon = canonicalOrAbsolute(file.absolutePath)
                    RecordedClip(
                        file = file,
                        name = file.name,
                        sizeBytes = file.length(),
                        lastModifiedMs = file.lastModified(),
                        isActive = activeCanonical.isNotEmpty() && canon == activeCanonical,
                    )
                }
                ?.sortedByDescending { it.name }
                .orEmpty()

            if (mp4s.isNotEmpty()) {
                val sum = mp4s.sumOf { it.sizeBytes }
                folderItems.add(
                    DateFolderItem(
                        folder = entry,
                        dateName = entry.name,
                        clips = mp4s,
                        totalBytes = sum,
                        hasActiveClip = mp4s.any { it.isActive },
                    ),
                )
                totalClips += mp4s.size
                totalBytes += sum
            }
        } else if (entry.isFile && entry.name.endsWith(".mp4", ignoreCase = true)) {
            val canon = canonicalOrAbsolute(entry.absolutePath)
            rootMp4s.add(
                RecordedClip(
                    file = entry,
                    name = entry.name,
                    sizeBytes = entry.length(),
                    lastModifiedMs = entry.lastModified(),
                    isActive = activeCanonical.isNotEmpty() && canon == activeCanonical,
                ),
            )
        }
    }

    if (rootMp4s.isNotEmpty()) {
        val sorted = rootMp4s.sortedByDescending { it.name }
        val sum = sorted.sumOf { it.sizeBytes }
        folderItems.add(
            DateFolderItem(
                folder = root,
                dateName = "Root",
                clips = sorted,
                totalBytes = sum,
                hasActiveClip = sorted.any { it.isActive },
            ),
        )
        totalClips += sorted.size
        totalBytes += sum
    }

    return RecordingsIndex(
        folders = folderItems.sortedByDescending { it.dateName },
        totalClips = totalClips,
        totalBytes = totalBytes,
    )
}

private fun deleteClipAndCleanup(file: File, rootPath: String): Boolean {
    val deleted = try {
        file.delete()
    } catch (_: Throwable) {
        false
    }
    if (deleted) {
        val parent = file.parentFile
        val root = File(rootPath)
        if (parent != null && parent.absolutePath != root.absolutePath && parent.listFiles()?.isEmpty() == true) {
            try {
                parent.delete()
            } catch (_: Throwable) {
            }
        }
    }
    return deleted
}

private fun deleteFolder(folder: File): Int {
    val files = folder.listFiles() ?: return 0
    var count = 0
    for (f in files) {
        if (f.isFile && f.name.endsWith(".mp4", ignoreCase = true)) {
            if (try { f.delete() } catch (_: Throwable) { false }) {
                count++
            }
        }
    }
    if (folder.listFiles()?.isEmpty() == true) {
        try {
            folder.delete()
        } catch (_: Throwable) {
        }
    }
    return count
}

private fun openClip(context: Context, file: File, share: Boolean): String? {
    if (!file.exists()) return "File no longer exists."
    val uri = try {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    } catch (_: IllegalArgumentException) {
        return "Cannot open file from this storage location."
    }

    return try {
        if (share) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(sendIntent, "Share ${file.name}"))
        } else {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(viewIntent)
        }
        null
    } catch (_: ActivityNotFoundException) {
        "No video player app found on this phone."
    } catch (_: Throwable) {
        "Unable to open ${file.name}."
    }
}

private fun canonicalOrAbsolute(path: String): String {
    if (path.isBlank()) return ""
    return try {
        File(path).canonicalPath
    } catch (_: IOException) {
        File(path).absolutePath
    }
}

private fun formatFileBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.US, "%d KB", bytes / 1_000L)
    else -> "$bytes B"
}
