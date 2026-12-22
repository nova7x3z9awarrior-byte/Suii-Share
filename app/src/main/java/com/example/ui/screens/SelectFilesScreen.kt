package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.example.R
import com.example.data.media.AppSubTab
import com.example.data.media.InstalledAppItem
import com.example.data.media.LocalMediaItem
import com.example.data.media.LocalMediaRepository
import com.example.data.media.MediaSubTab
import com.example.data.media.SendCategory
import com.example.protocol.ManifestFileItem
import com.example.ui.components.EmptyStatePanel
import com.example.ui.components.SelectionCheckCircle
import com.example.ui.components.SuiiTopBar
import com.example.ui.viewmodel.MediaLibraryState
import com.example.util.FormatUtils
import com.example.util.PermissionHelper

@Composable
fun SelectFilesScreen(
    mediaState: MediaLibraryState,
    mediaRepo: LocalMediaRepository,
    selectedItems: Map<String, ManifestFileItem>,
    initialCategory: SendCategory = SendCategory.VIDEOS,
    initialFileFilter: String = "ALL",
    sendBackMode: Boolean = false,
    onRefresh: () -> Unit,
    onToggleMedia: (LocalMediaItem) -> Unit,
    onToggleApp: (InstalledAppItem) -> Unit,
    onToggleMediaBatch: (List<LocalMediaItem>, Boolean) -> Unit = { _, _ -> },
    onToggleAppsBatch: (List<InstalledAppItem>, Boolean) -> Unit = { _, _ -> },
    onPickedUris: (List<Uri>, SendCategory) -> Unit,
    onClearSelection: () -> Unit,
    onProceedToConnect: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var activeCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
    var activeFileFilter by remember(initialFileFilter) { mutableStateOf(initialFileFilter) }
    var mediaSubTab by remember { mutableStateOf(MediaSubTab.ALL) }
    var appSubTab by remember { mutableStateOf(AppSubTab.INSTALLED) }
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    var searchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var hasMediaPerm by remember { mutableStateOf(PermissionHelper.hasMediaAccess(context)) }

    val mediaPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasMediaPerm = grants.values.any { it }
        onRefresh()
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 50)
    ) { uris ->
        onPickedUris(uris, activeCategory)
    }

    val docPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        onPickedUris(uris, SendCategory.FILES)
    }

    LaunchedEffect(Unit) {
        onRefresh()
    }

    val totalSelectedBytes by remember(selectedItems) {
        derivedStateOf { selectedItems.values.sumOf { it.sizeBytes } }
    }

    Column(modifier = modifier.fillMaxSize()) {
        SuiiTopBar(
            title = "Select Files",
            subtitle = if (selectedItems.isNotEmpty()) {
                "${selectedItems.size} selected • ${FormatUtils.formatBytes(totalSelectedBytes)}"
            } else null,
            onBack = onBack,
            trailing = {
                IconButton(
                    onClick = {
                        searchVisible = !searchVisible
                        if (!searchVisible) searchQuery = ""
                    },
                    modifier = Modifier.testTag("select_search_toggle"),
                ) {
                    Icon(
                        imageVector = if (searchVisible) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = stringResource(R.string.cd_search),
                    )
                }
            },
        )

        if (searchVisible) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                placeholder = { Text("Search ${activeCategory.label.lowercase()}…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("select_search_input"),
                shape = RoundedCornerShape(14.dp),
            )
        }

        val selectedCountsByCat = remember(selectedItems) {
            SendCategory.entries.associateWith { cat ->
                if (cat == SendCategory.APPS) {
                    selectedItems.values
                        .filter { it.relativeCategory == cat.label }
                        .map { it.id.substringBefore("_base").substringBefore("_split_") }
                        .distinct()
                        .size
                } else {
                    selectedItems.values.count { it.relativeCategory == cat.label }
                }
            }
        }

        PrimaryScrollableTabRow(
            selectedTabIndex = SendCategory.entries.indexOf(activeCategory),
            edgePadding = 12.dp,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            SendCategory.entries.forEach { category ->
                val catCount = selectedCountsByCat[category] ?: 0
                Tab(
                    selected = activeCategory == category,
                    onClick = {
                        activeCategory = category
                        selectedFolder = null
                        if (category != SendCategory.FILES) {
                            activeFileFilter = "ALL"
                        }
                    },
                    text = {
                        Text(
                            text = if (catCount > 0) "${category.label} ($catCount)" else category.label,
                            fontWeight = if (activeCategory == category) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                    modifier = Modifier.testTag("tab_${category.name.lowercase()}"),
                )
            }
        }

        // Sub-tabs matching requested Videos/Photos (All, Folders, Received) and Apps (Installed, Not Installed)
        if (activeCategory == SendCategory.VIDEOS || activeCategory == SendCategory.PHOTOS) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MediaSubTab.entries.forEach { tab ->
                    FilterChip(
                        selected = mediaSubTab == tab && selectedFolder == null,
                        onClick = {
                            mediaSubTab = tab
                            selectedFolder = null
                        },
                        label = { Text(tab.label) },
                        modifier = Modifier.testTag("subtab_${tab.name.lowercase()}"),
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = {
                        val req = if (activeCategory == SendCategory.VIDEOS) {
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        } else {
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        }
                        photoPickerLauncher.launch(req)
                    },
                    modifier = Modifier.testTag("pick_media_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AddPhotoAlternate,
                        contentDescription = stringResource(R.string.action_pick_gallery),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        } else if (activeCategory == SendCategory.APPS) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppSubTab.entries.forEach { tab ->
                    FilterChip(
                        selected = appSubTab == tab,
                        onClick = { appSubTab = tab },
                        label = { Text(tab.label) },
                        modifier = Modifier.testTag("apps_subtab_${tab.name.lowercase()}"),
                    )
                }
            }
        }

        // Main content
        Box(modifier = Modifier.weight(1f)) {
            if (mediaState.isLoading && mediaState.videos.isEmpty() && mediaState.photos.isEmpty()) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            } else {
                val query = searchQuery.trim().lowercase()
                when (activeCategory) {
                    SendCategory.VIDEOS, SendCategory.PHOTOS -> {
                        val source = if (activeCategory == SendCategory.VIDEOS) mediaState.videos else mediaState.photos
                        val filtered = remember(source, mediaSubTab, selectedFolder, query) {
                            source.filter { item ->
                                val matchesSub = when {
                                    selectedFolder != null -> item.folderName == selectedFolder
                                    mediaSubTab == MediaSubTab.RECEIVED -> item.isReceived
                                    else -> true
                                }
                                val matchesQuery = query.isBlank() || item.name.lowercase().contains(query)
                                matchesSub && matchesQuery
                            }
                        }
                        if (source.isEmpty() && !hasMediaPerm) {
                            EmptyStatePanel(
                                icon = Icons.Rounded.AddPhotoAlternate,
                                title = "Browse ${activeCategory.label}",
                                subtitle = "Allow media access to view date-grouped grids, or use the zero-permission picker.",
                                action = {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Button(onClick = {
                                            mediaPermLauncher.launch(PermissionHelper.mediaReadPermissions())
                                        }) {
                                            Text("Allow Access")
                                        }
                                        OutlinedButton(onClick = {
                                            val req = if (activeCategory == SendCategory.VIDEOS) {
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                                            } else {
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            }
                                            photoPickerLauncher.launch(req)
                                        }) {
                                            Text(stringResource(R.string.action_pick_gallery))
                                        }
                                    }
                                },
                            )
                        } else if (mediaSubTab == MediaSubTab.FOLDERS && selectedFolder == null) {
                            val folders = remember(source, query) {
                                mediaRepo.groupByFolder(source.filter {
                                    query.isBlank() || it.folderName.lowercase().contains(query)
                                })
                            }
                            if (folders.isEmpty()) {
                                EmptyStatePanel(
                                    icon = Icons.Rounded.FolderOpen,
                                    title = "No folders found",
                                    subtitle = "Use Pick Media to select files directly.",
                                )
                            } else {
                                LazyColumn(
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(folders, key = { "fld_${it.name}" }, contentType = { "folder_row" }) { folder ->
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(16.dp))
                                                .clickable { selectedFolder = folder.name },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(14.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Folder,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(36.dp),
                                                )
                                                Spacer(modifier = Modifier.width(12.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(folder.name, style = MaterialTheme.typography.titleSmall)
                                                    Text(
                                                        "${folder.count} items • ${FormatUtils.formatBytes(folder.totalBytes)}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (filtered.isEmpty()) {
                            EmptyStatePanel(
                                icon = Icons.Rounded.FolderOpen,
                                title = "No ${activeCategory.label.lowercase()} found",
                                subtitle = "Pick files from system gallery or switch tabs.",
                                action = {
                                    OutlinedButton(onClick = {
                                        photoPickerLauncher.launch(
                                            PickVisualMediaRequest(
                                                if (activeCategory == SendCategory.VIDEOS)
                                                    ActivityResultContracts.PickVisualMedia.VideoOnly
                                                else ActivityResultContracts.PickVisualMedia.ImageOnly
                                            )
                                        )
                                    }) {
                                        Text(stringResource(R.string.action_pick_gallery))
                                    }
                                },
                            )
                        } else {
                            val grouped = remember(filtered) { mediaRepo.groupByDate(filtered) }
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(3),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                grouped.forEach { (bucket, list) ->
                                    val allBucketSelected = list.all { selectedItems.containsKey(it.id) }
                                    item(
                                        key = "hdr_${activeCategory}_${bucket.name}",
                                        span = { GridItemSpan(3) },
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = "${bucket.label} (${list.size})",
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            TextButton(
                                                onClick = { onToggleMediaBatch(list, !allBucketSelected) },
                                                modifier = Modifier.testTag("select_all_${activeCategory.name.lowercase()}_${bucket.name.lowercase()}"),
                                            ) {
                                                Text(if (allBucketSelected) "Unselect all" else "Select all")
                                            }
                                        }
                                    }
                                    items(
                                        items = list,
                                        key = { it.id },
                                        contentType = { activeCategory.name },
                                    ) { item ->
                                        MediaGridCell(
                                            item = item,
                                            selected = selectedItems.containsKey(item.id),
                                            onClick = { onToggleMedia(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SendCategory.APPS -> {
                        val apps = remember(mediaState.installedApps, mediaState.notInstalledApks, appSubTab, query) {
                            val src = if (appSubTab == AppSubTab.INSTALLED) mediaState.installedApps else mediaState.notInstalledApks
                            if (query.isBlank()) src else src.filter { it.label.lowercase().contains(query) }
                        }
                        if (apps.isEmpty()) {
                            EmptyStatePanel(
                                icon = Icons.Rounded.Android,
                                title = if (appSubTab == AppSubTab.INSTALLED) "No apps found" else "No standalone APKs",
                                subtitle = "APK files saved in Downloads or SUiiShare appear here.",
                            )
                        } else {
                            val allAppsSelected = apps.all { app ->
                                selectedItems.containsKey(app.selectionKey()) ||
                                    selectedItems.containsKey("${app.selectionKey()}_base")
                            }
                            Column(modifier = Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "${apps.size} app(s)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(
                                        onClick = { onToggleAppsBatch(apps, !allAppsSelected) },
                                        modifier = Modifier.testTag("select_all_apps"),
                                    ) {
                                        Text(if (allAppsSelected) "Unselect all" else "Select all")
                                    }
                                }
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(3),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    items(apps, key = { "${it.isInstalled}_${it.packageName}" }, contentType = { "app_cell" }) { app ->
                                        val selected = selectedItems.containsKey(app.selectionKey()) ||
                                            selectedItems.containsKey("${app.selectionKey()}_base")
                                        AppGridCell(app = app, selected = selected, onClick = { onToggleApp(app) })
                                    }
                                }
                            }
                        }
                    }

                    SendCategory.FILES, SendCategory.MUSIC -> {
                        val src = if (activeCategory == SendCategory.MUSIC) mediaState.music else mediaState.files
                        val filtered = remember(src, query, activeCategory, activeFileFilter) {
                            val typeFiltered = if (activeCategory == SendCategory.FILES) {
                                when (activeFileFilter) {
                                    "DOCUMENTS" -> src.filter { mediaRepo.isDocument(it.name) }
                                    "ZIP" -> src.filter { mediaRepo.isArchive(it.name) }
                                    else -> src
                                }
                            } else {
                                src
                            }
                            if (query.isBlank()) typeFiltered else typeFiltered.filter { it.name.lowercase().contains(query) }
                        }
                        Column(modifier = Modifier.fillMaxSize()) {
                            if (activeCategory == SendCategory.FILES) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    listOf("ALL" to "All", "DOCUMENTS" to "Docs", "ZIP" to "ZIP").forEach { (key, label) ->
                                        FilterChip(
                                            selected = activeFileFilter == key,
                                            onClick = { activeFileFilter = key },
                                            label = { Text(label) },
                                            modifier = Modifier.testTag("files_filter_${key.lowercase()}"),
                                        )
                                    }
                                    Spacer(modifier = Modifier.weight(1f))
                                    OutlinedButton(
                                        onClick = { docPickerLauncher.launch(arrayOf("*/*")) },
                                        modifier = Modifier.testTag("pick_docs_button"),
                                    ) {
                                        Text(stringResource(R.string.action_pick_documents))
                                    }
                                }
                            }
                            if (filtered.isEmpty()) {
                                EmptyStatePanel(
                                    icon = if (activeCategory == SendCategory.MUSIC) Icons.Rounded.MusicNote else Icons.Rounded.Description,
                                    title = "No ${activeCategory.label.lowercase()} yet",
                                    subtitle = "Tap Browse Docs to select any file with zero extra permissions.",
                                    action = {
                                        Button(onClick = { docPickerLauncher.launch(arrayOf("*/*")) }) {
                                            Text(stringResource(R.string.action_pick_documents))
                                        }
                                    },
                                )
                            } else {
                                val allFilesSelected = filtered.all { selectedItems.containsKey(it.id) }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "${filtered.size} item(s)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(
                                        onClick = { onToggleMediaBatch(filtered, !allFilesSelected) },
                                        modifier = Modifier.testTag("select_all_${activeCategory.name.lowercase()}"),
                                    ) {
                                        Text(if (allFilesSelected) "Unselect all" else "Select all")
                                    }
                                }
                                LazyColumn(
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(filtered, key = { it.id }, contentType = { "file_row" }) { item ->
                                        FileSelectRow(
                                            item = item,
                                            selected = selectedItems.containsKey(item.id),
                                            onClick = { onToggleMedia(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Send bar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${selectedItems.size} selected",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = FormatUtils.formatBytes(totalSelectedBytes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selectedItems.isNotEmpty()) {
                    OutlinedButton(onClick = onClearSelection) {
                        Text("Clear")
                    }
                }
                Button(
                    onClick = onProceedToConnect,
                    enabled = selectedItems.isNotEmpty(),
                    modifier = Modifier.height(48.dp).testTag("select_send_button"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    val actionText = if (sendBackMode) "Send Back" else stringResource(R.string.action_send)
                    Text("$actionText (${selectedItems.size})")
                }
            }
        }
    }
}

@Composable
private fun MediaGridCell(
    item: LocalMediaItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val request = remember(item.uriString, item.localPath) {
        ImageRequest.Builder(context)
            .data(item.uriString ?: item.localPath)
            .size(280)
            .crossfade(false)
            .build()
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .testTag("media_cell_${item.id}"),
    ) {
        AsyncImage(
            model = request,
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        SelectionCheckCircle(
            selected = selected,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp),
        )
        if (item.category == SendCategory.VIDEOS && item.durationMs > 0L) {
            Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = FormatUtils.formatDuration(item.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppGridCell(
    app: InstalledAppItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("app_cell_${app.packageName}"),
    ) {
        Box(modifier = Modifier.padding(10.dp)) {
            SelectionCheckCircle(
                selected = selected,
                modifier = Modifier.align(Alignment.TopEnd),
            )
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (app.icon != null) {
                    Image(
                        painter = rememberAsyncImagePainter(model = app.icon),
                        contentDescription = app.label,
                        modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Android,
                            contentDescription = app.label,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(FormatUtils.formatBytes(app.sizeBytes))
                        if (app.splitApkCount > 0) append(" • +${app.splitApkCount}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FileSelectRow(
    item: LocalMediaItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (item.category == SendCategory.MUSIC) Icons.Rounded.MusicNote else Icons.Rounded.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = buildString {
                        append(FormatUtils.formatBytes(item.sizeBytes))
                        if (item.durationMs > 0) append(" • ${FormatUtils.formatDuration(item.durationMs)}")
                        append(" • ${item.folderName}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            SelectionCheckCircle(selected = selected)
        }
    }
}
