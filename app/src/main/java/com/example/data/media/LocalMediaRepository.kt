package com.example.data.media

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.example.protocol.ProtocolConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

/**
 * Off-main-thread MediaStore, filesystem, and PackageManager scanner optimized for smooth UI
 * and bounded memory usage on mid-range Android 14 devices (Infinix Hot 50i, 6 GB RAM).
 */
class LocalMediaRepository(private val context: Context) {

    suspend fun loadVideos(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<LocalMediaItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                var count = 0
                while (cursor.moveToNext() && count < 400) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val folder = if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty().ifBlank { "Videos" } else "Videos"
                    items.add(
                        LocalMediaItem(
                            id = "vid_$id",
                            name = cursor.getString(nameCol) ?: "video_$id.mp4",
                            sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                            mimeType = cursor.getString(mimeCol) ?: "video/mp4",
                            category = SendCategory.VIDEOS,
                            folderName = folder,
                            dateAddedMs = cursor.getLong(dateCol) * 1000L,
                            durationMs = cursor.getLong(durCol).coerceAtLeast(0L),
                            uriString = uri.toString(),
                            isReceived = folder.contains(ProtocolConstants.RECEIVED_SUBDIR, ignoreCase = true),
                        )
                    )
                    count++
                }
            }
        }
        items
    }

    suspend fun loadPhotos(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<LocalMediaItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                val bucketCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                var count = 0
                while (cursor.moveToNext() && count < 600) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val folder = if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty().ifBlank { "Photos" } else "Photos"
                    items.add(
                        LocalMediaItem(
                            id = "img_$id",
                            name = cursor.getString(nameCol) ?: "photo_$id.jpg",
                            sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                            mimeType = cursor.getString(mimeCol) ?: "image/jpeg",
                            category = SendCategory.PHOTOS,
                            folderName = folder,
                            dateAddedMs = cursor.getLong(dateCol) * 1000L,
                            uriString = uri.toString(),
                            isReceived = folder.contains(ProtocolConstants.RECEIVED_SUBDIR, ignoreCase = true),
                        )
                    )
                    count++
                }
            }
        }
        items
    }

    suspend fun loadMusic(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<LocalMediaItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM,
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                var count = 0
                while (cursor.moveToNext() && count < 400) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val folder = if (albumCol >= 0) cursor.getString(albumCol).orEmpty().ifBlank { "Music" } else "Music"
                    items.add(
                        LocalMediaItem(
                            id = "aud_$id",
                            name = cursor.getString(nameCol) ?: "audio_$id.mp3",
                            sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                            mimeType = cursor.getString(mimeCol) ?: "audio/mpeg",
                            category = SendCategory.MUSIC,
                            folderName = folder,
                            dateAddedMs = cursor.getLong(dateCol) * 1000L,
                            durationMs = cursor.getLong(durCol).coerceAtLeast(0L),
                            uriString = uri.toString(),
                        )
                    )
                    count++
                }
            }
        }
        items
    }

    suspend fun loadFiles(): List<LocalMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<LocalMediaItem>()
        // 1. Scan Downloads via MediaStore on API 29+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.RELATIVE_PATH,
            )
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC",
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                    val pathCol = cursor.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                    var count = 0
                    while (cursor.moveToNext() && count < 300) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        if (name.endsWith(ProtocolConstants.PARTIAL_SUFFIX)) continue
                        val rel = if (pathCol >= 0) cursor.getString(pathCol).orEmpty() else "Download"
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        items.add(
                            LocalMediaItem(
                                id = "dl_$id",
                                name = name,
                                sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                                mimeType = cursor.getString(mimeCol) ?: guessMime(name),
                                category = SendCategory.FILES,
                                folderName = rel.trimEnd('/').ifBlank { "Downloads" },
                                dateAddedMs = cursor.getLong(dateCol) * 1000L,
                                uriString = uri.toString(),
                                isReceived = rel.contains(ProtocolConstants.RECEIVED_SUBDIR, ignoreCase = true),
                            )
                        )
                        count++
                    }
                }
            }
        }
        // 2. Also include files received directly into app-specific SUiiShare directory
        val receivedDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            ProtocolConstants.RECEIVED_SUBDIR,
        )
        if (receivedDir.exists()) {
            receivedDir.listFiles()?.forEach { file ->
                if (file.isFile && !file.name.endsWith(ProtocolConstants.PARTIAL_SUFFIX)) {
                    items.add(
                        LocalMediaItem(
                            id = "rec_${file.absolutePath.hashCode()}",
                            name = file.name,
                            sizeBytes = file.length(),
                            mimeType = guessMime(file.name),
                            category = SendCategory.FILES,
                            folderName = ProtocolConstants.RECEIVED_SUBDIR,
                            dateAddedMs = file.lastModified(),
                            localPath = file.absolutePath,
                            isReceived = true,
                        )
                    )
                }
            }
        }
        items.sortedByDescending { it.dateAddedMs }
    }

    suspend fun loadInstalledApps(): List<InstalledAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }
        val seen = HashSet<String>()
        val result = ArrayList<InstalledAppItem>(resolved.size)
        for (info in resolved) {
            val appInfo = info.activityInfo?.applicationInfo ?: continue
            val pkg = appInfo.packageName ?: continue
            if (!seen.add(pkg)) continue
            val baseFile = File(appInfo.sourceDir ?: continue)
            if (!baseFile.exists()) continue
            val splitPaths = appInfo.splitSourceDirs.orEmpty()
            val totalSize = baseFile.length() + splitPaths.sumOf { File(it).length() }
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            val version = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0)).versionName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0).versionName
                }
            }.getOrNull().orEmpty()
            val icon = runCatching { info.loadIcon(pm) }.getOrNull()
            result.add(
                InstalledAppItem(
                    packageName = pkg,
                    label = label,
                    versionName = version,
                    apkPath = baseFile.absolutePath,
                    splitApkCount = splitPaths.size,
                    sizeBytes = totalSize,
                    isInstalled = true,
                    icon = icon,
                    splitApkPaths = splitPaths.toList(),
                )
            )
        }
        result.sortedBy { it.label.lowercase() }
    }

    suspend fun loadNotInstalledApks(files: List<LocalMediaItem>): List<InstalledAppItem> = withContext(Dispatchers.IO) {
        files.filter { it.name.endsWith(".apk", ignoreCase = true) || it.mimeType.contains("package-archive") }
            .map { file ->
                InstalledAppItem(
                    packageName = file.id,
                    label = file.name.replace(Regex("\\.apk$", RegexOption.IGNORE_CASE), ""),
                    versionName = "APK package",
                    apkPath = file.localPath.orEmpty(),
                    splitApkCount = 0,
                    sizeBytes = file.sizeBytes,
                    isInstalled = false,
                    icon = null,
                    sourceUri = file.uriString,
                )
            }
    }

    suspend fun loadStorageBreakdown(
        videos: List<LocalMediaItem>,
        photos: List<LocalMediaItem>,
        music: List<LocalMediaItem>,
        files: List<LocalMediaItem>,
    ): StorageBreakdown = withContext(Dispatchers.IO) {
        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val total = stat?.totalBytes ?: 0L
        val free = stat?.availableBytes ?: 0L
        val used = (total - free).coerceAtLeast(0L)

        val partialDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir, "suii_partial")
        val partialFiles = partialDir.listFiles().orEmpty().filter { it.isFile }
        val thumbCacheDir = context.cacheDir.resolve("suii_thumb_cache")
        val cacheBytes = dirSize(thumbCacheDir)
        val cleanableBytes = partialFiles.sumOf { it.length() } + cacheBytes
        val cleanableCount = partialFiles.size + if (cacheBytes > 0) 1 else 0

        val docsBytes = files.filter { isDocument(it.name) }.sumOf { it.sizeBytes }
        val zipBytes = files.filter { isArchive(it.name) }.sumOf { it.sizeBytes }

        StorageBreakdown(
            totalBytes = total,
            usedBytes = used,
            freeBytes = free,
            videosBytes = videos.sumOf { it.sizeBytes },
            photosBytes = photos.sumOf { it.sizeBytes },
            musicBytes = music.sumOf { it.sizeBytes },
            documentsBytes = docsBytes,
            downloadsBytes = files.sumOf { it.sizeBytes },
            zipBytes = zipBytes,
            cleanableBytes = cleanableBytes,
            cleanableFileCount = cleanableCount,
        )
    }

    suspend fun runCleanup(): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        val partialDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir, "suii_partial")
        partialDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                freed += file.length()
                file.delete()
            }
        }
        val thumbCacheDir = context.cacheDir.resolve("suii_thumb_cache")
        if (thumbCacheDir.exists()) {
            freed += dirSize(thumbCacheDir)
            thumbCacheDir.deleteRecursively()
        }
        freed
    }

    fun resolvePickedUri(uri: Uri, defaultCategory: SendCategory): LocalMediaItem? {
        return runCatching {
            val resolver = context.contentResolver
            var displayName = "picked_file"
            var size = 0L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
            val mime = resolver.getType(uri) ?: guessMime(displayName)
            val category = when {
                mime.startsWith("video/") -> SendCategory.VIDEOS
                mime.startsWith("image/") -> SendCategory.PHOTOS
                mime.startsWith("audio/") -> SendCategory.MUSIC
                else -> defaultCategory
            }
            LocalMediaItem(
                id = "pick_${uri.toString().hashCode()}",
                name = displayName,
                sizeBytes = size.coerceAtLeast(0L),
                mimeType = mime,
                category = category,
                folderName = "Selected",
                dateAddedMs = System.currentTimeMillis(),
                uriString = uri.toString(),
            )
        }.getOrNull()
    }

    fun groupByDate(items: List<LocalMediaItem>): Map<DateBucket, List<LocalMediaItem>> {
        val todayStart = startOfDayMs(0)
        val yesterdayStart = startOfDayMs(-1)
        val result = LinkedHashMap<DateBucket, MutableList<LocalMediaItem>>()
        for (item in items) {
            val bucket = when {
                item.dateAddedMs >= todayStart -> DateBucket.TODAY
                item.dateAddedMs >= yesterdayStart -> DateBucket.YESTERDAY
                else -> DateBucket.OLDER
            }
            result.getOrPut(bucket) { mutableListOf() }.add(item)
        }
        return result
    }

    fun groupByFolder(items: List<LocalMediaItem>): List<MediaFolder> {
        return items.groupBy { it.folderName }
            .map { (folder, list) ->
                MediaFolder(
                    name = folder,
                    count = list.size,
                    totalBytes = list.sumOf { it.sizeBytes },
                    coverItem = list.firstOrNull(),
                )
            }
            .sortedByDescending { it.count }
    }

    private fun startOfDayMs(offsetDays: Int): Long {
        return Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, offsetDays)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    fun isDocument(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".pdf") || lower.endsWith(".doc") || lower.endsWith(".docx") ||
            lower.endsWith(".xls") || lower.endsWith(".xlsx") || lower.endsWith(".ppt") ||
            lower.endsWith(".pptx") || lower.endsWith(".txt") || lower.endsWith(".csv")
    }

    fun isArchive(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z") || lower.endsWith(".tar")
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
