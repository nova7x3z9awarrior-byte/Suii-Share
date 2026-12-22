package com.example.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.media.LocalMediaItem
import com.example.data.media.SendCategory
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.SuiiTopBar
import com.example.ui.theme.SuiiAmber
import com.example.ui.theme.SuiiBlue
import com.example.ui.theme.SuiiCoral
import com.example.ui.theme.SuiiCyan
import com.example.ui.theme.SuiiIndigo
import com.example.ui.theme.SuiiTeal
import com.example.ui.viewmodel.MediaLibraryState
import com.example.util.FormatUtils
import com.example.util.ShareHelper

private data class FileTileSpec(
    val label: String,
    val countText: String,
    val icon: ImageVector,
    val tint: Color,
    val category: SendCategory,
    val fileFilter: String = "ALL",
)

@Composable
fun FilesScreen(
    mediaState: MediaLibraryState,
    cleanupMessage: String?,
    onRefresh: () -> Unit,
    onOpenCategory: (SendCategory, String) -> Unit,
    onRunCleanup: () -> Unit,
    onConsumeCleanupMessage: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var showCleanupConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { onRefresh() }

    val allRecent = remember(mediaState) {
        (mediaState.videos + mediaState.photos + mediaState.music + mediaState.files)
            .sortedByDescending { it.dateAddedMs }
    }
    val filteredRecent = remember(allRecent, query) {
        val q = query.trim().lowercase()
        if (q.isBlank()) allRecent.take(20) else allRecent.filter { it.name.lowercase().contains(q) }.take(40)
    }

    val docsCount = remember(mediaState.files) {
        mediaState.files.count {
            val l = it.name.lowercase()
            l.endsWith(".pdf") || l.endsWith(".doc") || l.endsWith(".docx") ||
                l.endsWith(".xls") || l.endsWith(".xlsx") || l.endsWith(".ppt") ||
                l.endsWith(".pptx") || l.endsWith(".txt") || l.endsWith(".csv")
        }
    }
    val zipCount = remember(mediaState.files) {
        mediaState.files.count {
            val l = it.name.lowercase()
            l.endsWith(".zip") || l.endsWith(".rar") || l.endsWith(".7z") || l.endsWith(".tar")
        }
    }

    val tiles = remember(mediaState, docsCount, zipCount) {
        listOf(
            FileTileSpec("Videos", "${mediaState.videos.size}", Icons.Rounded.VideoLibrary, SuiiBlue, SendCategory.VIDEOS),
            FileTileSpec("Photos", "${mediaState.photos.size}", Icons.Rounded.Image, SuiiTeal, SendCategory.PHOTOS),
            FileTileSpec("Music", "${mediaState.music.size}", Icons.Rounded.MusicNote, SuiiAmber, SendCategory.MUSIC),
            FileTileSpec("Apps", "${mediaState.installedApps.size}", Icons.Rounded.Android, SuiiCyan, SendCategory.APPS),
            FileTileSpec("Documents", "$docsCount", Icons.Rounded.Description, SuiiIndigo, SendCategory.FILES, "DOCUMENTS"),
            FileTileSpec("Downloads", "${mediaState.files.size}", Icons.Rounded.Download, SuiiBlue, SendCategory.FILES, "ALL"),
            FileTileSpec("ZIP", "$zipCount", Icons.Rounded.FolderZip, SuiiCoral, SendCategory.FILES, "ZIP"),
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        SuiiTopBar(title = stringResource(R.string.home_files_title), onBack = onBack)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Search local files…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().testTag("files_search_input"),
                )
            }

            item(key = "storage_card") {
                val st = mediaState.storage
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Storage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Internal Shared Storage", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${FormatUtils.formatBytes(st.usedBytes)} used of ${FormatUtils.formatBytes(st.totalBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = "${(st.usedFraction * 100).toInt()}%",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { st.usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(50)),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Free: ${FormatUtils.formatBytes(st.freeBytes)} • Cleanable: ${FormatUtils.formatBytes(st.cleanableBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = { showCleanupConfirm = true },
                                modifier = Modifier.testTag("files_cleanup_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CleaningServices,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Cleanup")
                            }
                        }
                    }
                }
            }

            item(key = "categories_grid") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    tiles.chunked(4).forEach { rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            rowTiles.forEach { spec ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable { onOpenCategory(spec.category, spec.fileFilter) }
                                        .testTag("files_cat_${spec.label.lowercase()}"),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(spec.tint.copy(alpha = 0.14f)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = spec.icon,
                                                contentDescription = spec.label,
                                                tint = spec.tint,
                                                modifier = Modifier.size(22.dp),
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = spec.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = spec.countText,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            repeat(4 - rowTiles.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            item(key = "recent_title") {
                Text(
                    text = if (query.isBlank()) "Recent Files" else "Search Results (${filteredRecent.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (filteredRecent.isEmpty()) {
                item(key = "recent_empty") {
                    EmptyStatePanel(
                        icon = Icons.Rounded.Description,
                        title = "No matching files",
                        subtitle = "Grant media access from a category or try a different search term.",
                    )
                }
            } else {
                items(filteredRecent, key = { "rec_${it.id}" }, contentType = { "recent_file" }) { item ->
                    RecentLocalFileRow(item = item) {
                        ShareHelper.openFile(context, item.localPath ?: item.uriString, item.mimeType)
                    }
                }
            }
        }
    }

    if (showCleanupConfirm) {
        AlertDialog(
            onDismissRequest = { showCleanupConfirm = false },
            title = { Text("Cleanup temp files") },
            text = {
                Text("Remove incomplete `.suii.part` transfer files and cached thumbnails (${FormatUtils.formatBytes(mediaState.storage.cleanableBytes)})? Your personal photos, videos, and received files will not be touched.")
            },
            dismissButton = {
                TextButton(onClick = { showCleanupConfirm = false }) { Text("Cancel") }
            },
            confirmButton = {
                Button(onClick = {
                    showCleanupConfirm = false
                    onRunCleanup()
                }) { Text("Clean now") }
            },
        )
    }

    if (cleanupMessage != null) {
        AlertDialog(
            onDismissRequest = onConsumeCleanupMessage,
            title = { Text("Cleanup complete") },
            text = { Text(cleanupMessage) },
            confirmButton = {
                TextButton(onClick = onConsumeCleanupMessage) { Text("Done") }
            },
        )
    }
}

@Composable
private fun RecentLocalFileRow(
    item: LocalMediaItem,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (item.category == SendCategory.PHOTOS || item.category == SendCategory.VIDEOS) {
                val context = LocalContext.current
                val thumbRequest = remember(item.uriString, item.localPath) {
                    ImageRequest.Builder(context)
                        .data(item.uriString ?: item.localPath)
                        .size(140)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = thumbRequest,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (item.category == SendCategory.MUSIC) Icons.Rounded.MusicNote else Icons.Rounded.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${item.folderName} • ${FormatUtils.formatBytes(item.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}
