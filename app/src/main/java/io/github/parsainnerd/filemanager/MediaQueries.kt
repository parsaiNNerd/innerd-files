package io.github.parsainnerd.filemanager

import android.content.Context
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import io.github.parsainnerd.filemanager.core.FileEntry

private const val RECENT_COUNT = 50

private val documentExtensions = listOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt",
    "rtf", "csv", "md", "odt", "ods", "odp", "epub",
)

/** The lists that come from the MediaStore index. */
enum class MediaList(val title: String) {
    RECENT("Recent files"),
    IMAGES("Images"),
    VIDEOS("Videos"),
    AUDIO("Audio files"),
    DOCUMENTS("Documents"),
    APKS("Installation files"),
}

/**
 * Newest first. MediaStore only supplies the paths: size and date are read
 * from the file itself, and paths that no longer exist are dropped.
 * Hidden files and files in hidden folders are left out.
 * Blocking; call off the UI thread.
 */
fun queryMedia(context: Context, list: MediaList): List<FileEntry> {
    val type = MediaStore.Files.FileColumns.MEDIA_TYPE
    val data = MediaStore.MediaColumns.DATA
    fun ofType(value: Int) = "$type = $value"
    fun endingIn(extensions: List<String>) =
        extensions.joinToString(" OR ") { "$data LIKE '%.$it'" }

    val selection = when (list) {
        MediaList.RECENT -> null
        MediaList.IMAGES -> ofType(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
        MediaList.VIDEOS -> ofType(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        MediaList.AUDIO -> ofType(MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO)
        MediaList.DOCUMENTS -> endingIn(documentExtensions)
        MediaList.APKS -> endingIn(listOf("apk"))
    }
    // Recent reads some extra rows in case the indexed dates are out of date.
    val limit = if (list == MediaList.RECENT) RECENT_COUNT * 2 else Int.MAX_VALUE

    val found = LinkedHashMap<String, FileEntry>()
    val cursor = context.contentResolver.query(
        MediaStore.Files.getContentUri("external"),
        arrayOf(data),
        selection,
        null,
        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
    ) ?: error("The media index is not available")
    cursor.use {
        while (found.size < limit && it.moveToNext()) {
            val path = it.getString(0) ?: continue
            if (path.contains("/.")) continue
            val stat = runCatching { Os.stat(path) }.getOrNull() ?: continue
            if (!OsConstants.S_ISREG(stat.st_mode)) continue
            found[path] = FileEntry(
                name = path.substringAfterLast('/'),
                path = path,
                isDir = false,
                sizeBytes = stat.st_size.toULong(),
                modifiedUnixSeconds = stat.st_mtime,
            )
        }
    }
    val sorted = found.values.sortedByDescending { it.modifiedUnixSeconds }
    return if (list == MediaList.RECENT) sorted.take(RECENT_COUNT) else sorted
}
