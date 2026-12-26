package io.github.parsainnerd.filemanager

import android.content.Context
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder

private const val RECENT_COUNT = 50

/** Large lists show this many items while the rest are still being read. */
const val FIRST_CHUNK = 200

private val documentExtensions = listOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt",
    "rtf", "csv", "md", "odt", "ods", "odp", "epub",
)

/** The lists that come from the MediaStore index. */
enum class MediaList(val titleRes: Int) {
    RECENT(R.string.category_recent),
    IMAGES(R.string.category_images),
    VIDEOS(R.string.category_videos),
    AUDIO(R.string.category_audio),
    DOCUMENTS(R.string.category_documents),
    APKS(R.string.category_apks),
}

/**
 * In the order of [sort]; "Recent" holds the newest files whatever the order.
 * MediaStore only supplies the paths: size and date are read
 * from the file itself, and paths that no longer exist are dropped.
 * Hidden files and files in hidden folders are left out.
 * With [onFirst], a large list also hands over its first [FIRST_CHUNK] items
 * early: the indexed size and date decide which files are read first.
 * Blocking; call off the UI thread.
 */
fun queryMedia(
    context: Context,
    list: MediaList,
    sort: SortOrder,
    onFirst: ((List<FileEntry>) -> Unit)? = null,
): List<FileEntry> {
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

    /** The file as it is now, or null if it is gone or not a regular file. */
    fun read(path: String): FileEntry? {
        val stat = runCatching { Os.stat(path) }.getOrNull() ?: return null
        if (!OsConstants.S_ISREG(stat.st_mode)) return null
        return FileEntry(
            name = path.substringAfterLast('/'),
            path = path,
            isDir = false,
            sizeBytes = stat.st_size.toULong(),
            modifiedUnixSeconds = stat.st_mtime,
        )
    }

    val found = LinkedHashMap<String, FileEntry>()
    // What the index says, when the list is to be read in sort order.
    val indexed = ArrayList<FileEntry>()
    val inOrder = onFirst != null && list != MediaList.RECENT
    val cursor = context.contentResolver.query(
        MediaStore.Files.getContentUri("external"),
        arrayOf(data, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED),
        selection,
        null,
        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
    ) ?: error(localizedContext(context).getString(R.string.error_media_index))
    cursor.use {
        while (found.size < limit && it.moveToNext()) {
            val path = it.getString(0) ?: continue
            if (path.contains("/.")) continue
            if (found.containsKey(path)) continue
            if (inOrder) {
                indexed.add(
                    FileEntry(
                        name = path.substringAfterLast('/'),
                        path = path,
                        isDir = false,
                        sizeBytes = it.getLong(1).coerceAtLeast(0).toULong(),
                        modifiedUnixSeconds = it.getLong(2),
                    ),
                )
            } else {
                read(path)?.let { entry -> found[path] = entry }
            }
        }
    }
    if (inOrder) {
        // The cursor is closed; only the files themselves are read from here.
        if (indexed.size > FIRST_CHUNK) indexed.sortWith(comparator(sort))
        var reported = false
        for ((index, row) in indexed.withIndex()) {
            val entry = read(row.path) ?: continue
            found[row.path] = entry
            if (!reported && found.size == FIRST_CHUNK && index < indexed.lastIndex) {
                reported = true
                onFirst?.invoke(found.values.sortedWith(comparator(sort)))
            }
        }
    }
    val files =
        if (list == MediaList.RECENT) {
            found.values.sortedByDescending { it.modifiedUnixSeconds }.take(RECENT_COUNT)
        } else {
            found.values.toList()
        }
    return files.sortedWith(comparator(sort))
}

/** Same order as the Rust side. These lists hold files only. */
fun comparator(sort: SortOrder): Comparator<FileEntry> {
    val byName = Comparator<FileEntry> { a, b -> naturalCompare(a.name, b.name) }
    val byKey: Comparator<FileEntry> = when (sort.key) {
        SortKey.NAME -> byName
        SortKey.DATE -> compareBy<FileEntry> { it.modifiedUnixSeconds }.then(byName)
        SortKey.SIZE -> compareBy<FileEntry> { it.sizeBytes }.then(byName)
        SortKey.TYPE ->
            compareBy<FileEntry> { it.name.substringAfterLast('.', "").lowercase() }.then(byName)
    }
    return (if (sort.ascending) byKey else byKey.reversed()).thenBy { it.path }
}

/** Ignores case and compares runs of digits as numbers: "file2" < "file10". */
private fun naturalCompare(first: String, second: String): Int {
    val a = first.lowercase()
    val b = second.lowercase()
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            var endA = i
            var endB = j
            while (endA < a.length && a[endA] in '0'..'9') endA++
            while (endB < b.length && b[endB] in '0'..'9') endB++
            val x = a.substring(i, endA).trimStart('0')
            val y = b.substring(j, endB).trimStart('0')
            val order = if (x.length != y.length) x.length - y.length else x.compareTo(y)
            if (order != 0) return order
            i = endA
            j = endB
        } else {
            if (a[i] != b[j]) return a[i].compareTo(b[j])
            i++
            j++
        }
    }
    return (a.length - i) - (b.length - j)
}
