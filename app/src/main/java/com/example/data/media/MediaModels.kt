package com.example.data.media

import android.graphics.drawable.Drawable
import androidx.compose.runtime.Immutable
import com.example.protocol.ManifestFileItem

enum class SendCategory(val label: String) {
    VIDEOS("Videos"),
    PHOTOS("Photos"),
    APPS("Apps"),
    FILES("Files"),
    MUSIC("Music"),
}

enum class MediaSubTab(val label: String) {
    ALL("All"),
    FOLDERS("Folders"),
    RECEIVED("Received"),
}

enum class AppSubTab(val label: String) {
    INSTALLED("Installed"),
    NOT_INSTALLED("Not Installed"),
}

enum class DateBucket(val label: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    OLDER("Earlier"),
}

@Immutable
data class LocalMediaItem(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val category: SendCategory,
    val folderName: String,
    val dateAddedMs: Long,
    val durationMs: Long = 0L,
    val uriString: String? = null,
    val localPath: String? = null,
    val isReceived: Boolean = false,
) {
    fun toManifestItem(): ManifestFileItem = ManifestFileItem(
        id = id,
        name = name,
        sizeBytes = sizeBytes,
        mimeType = mimeType,
        sha256 = "",
        relativeCategory = category.label,
        sourceUri = uriString,
        localPath = localPath,
    )
}

@Immutable
data class MediaFolder(
    val name: String,
    val count: Int,
    val totalBytes: Long,
    val coverItem: LocalMediaItem?,
)

@Immutable
data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val versionName: String,
    val apkPath: String,
    val splitApkCount: Int,
    val sizeBytes: Long,
    val isInstalled: Boolean,
    val icon: Drawable? = null,
    val splitApkPaths: List<String> = emptyList(),
    val sourceUri: String? = null,
) {
    fun selectionKey(): String = "app_$packageName"

    fun toManifestItems(): List<ManifestFileItem> {
        val safeLabel = label.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "app" }
        if (!isInstalled || splitApkPaths.isEmpty()) {
            val resolvedSize = if (isInstalled && apkPath.isNotBlank()) {
                val f = java.io.File(apkPath)
                if (f.exists()) f.length() else sizeBytes
            } else sizeBytes
            val fileName = if (safeLabel.endsWith(".apk", ignoreCase = true)) safeLabel else "$safeLabel.apk"
            return listOf(
                ManifestFileItem(
                    id = selectionKey(),
                    name = fileName,
                    sizeBytes = resolvedSize,
                    mimeType = "application/vnd.android.package-archive",
                    sha256 = "",
                    relativeCategory = "Apps",
                    sourceUri = sourceUri,
                    localPath = apkPath.ifBlank { null },
                )
            )
        }
        val items = mutableListOf<ManifestFileItem>()
        val baseFile = java.io.File(apkPath)
        if (baseFile.exists()) {
            items.add(
                ManifestFileItem(
                    id = "${selectionKey()}_base",
                    name = "${safeLabel}_base.apk",
                    sizeBytes = baseFile.length(),
                    mimeType = "application/vnd.android.package-archive",
                    sha256 = "",
                    relativeCategory = "Apps",
                    localPath = baseFile.absolutePath,
                )
            )
        }
        splitApkPaths.forEachIndexed { idx, path ->
            val splitFile = java.io.File(path)
            if (splitFile.exists()) {
                val splitTag = splitFile.nameWithoutExtension
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .ifBlank { "split_$idx" }
                items.add(
                    ManifestFileItem(
                        id = "${selectionKey()}_split_$idx",
                        name = "${safeLabel}_${splitTag}.apk",
                        sizeBytes = splitFile.length(),
                        mimeType = "application/vnd.android.package-archive",
                        sha256 = "",
                        relativeCategory = "Apps",
                        localPath = splitFile.absolutePath,
                    )
                )
            }
        }
        return items
    }

    fun toManifestItem(): ManifestFileItem = toManifestItems().first()
}

@Immutable
data class StorageBreakdown(
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val videosBytes: Long = 0L,
    val photosBytes: Long = 0L,
    val musicBytes: Long = 0L,
    val documentsBytes: Long = 0L,
    val downloadsBytes: Long = 0L,
    val zipBytes: Long = 0L,
    val cleanableBytes: Long = 0L,
    val cleanableFileCount: Int = 0,
) {
    val usedFraction: Float
        get() = if (totalBytes <= 0L) 0f else (usedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}
