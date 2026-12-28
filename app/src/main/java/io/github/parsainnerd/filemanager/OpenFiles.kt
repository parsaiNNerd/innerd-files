package io.github.parsainnerd.filemanager

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.parsainnerd.filemanager.core.FileEntry
import java.io.File

internal val imageExtensions = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
)

internal val videoExtensions = setOf(
    "mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v",
)

internal val audioExtensions = setOf(
    "mp3", "m4a", "flac", "ogg", "wav", "aac", "opus", "amr",
)

/** The old binary formats are listed so they get a clear message. */
internal val officeExtensions = setOf("docx", "pptx", "xlsx", "rtf", "doc", "ppt", "xls")

internal val textExtensions = setOf(
    "txt", "md", "log", "json", "xml", "csv", "html", "htm", "css",
    "js", "mjs", "ts", "tsx", "jsx", "kt", "kts", "java", "rs", "py",
    "c", "h", "cpp", "hpp", "cc", "go", "sh", "bash", "zsh", "ini",
    "cfg", "conf", "toml", "yaml", "yml", "sql", "gradle", "properties",
    "gitignore", "gitattributes", "pro",
)

internal fun isImageFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in imageExtensions

internal fun isVideoFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in videoExtensions

internal fun isArchiveFile(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".zip") || lower.endsWith(".tar") || lower.endsWith(".tar.gz") ||
        lower.endsWith(".tgz") || lower.endsWith(".tar.xz") || lower.endsWith(".txz") ||
        lower.endsWith(".7z") || lower.endsWith(".rar")
}

internal fun isAudioFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in audioExtensions

internal fun isTextFile(file: File): Boolean {
    val name = file.name
    val dot = name.lastIndexOf('.')
    val ext = if (dot > 0) name.substring(dot + 1).lowercase() else ""
    if (ext in textExtensions) return true
    if (ext.isNotEmpty()) return false
    return isLikelyPlainText(file)
}

/** Sniffs the first 4 KiB to decide if an extensionless file is plain text. */
private fun isLikelyPlainText(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() == 0L) return@runCatching true
    val buffer = ByteArray(4096)
    val count = file.inputStream().use { it.read(buffer) }
    if (count <= 0) return@runCatching true
    var controlCount = 0
    for (i in 0 until count) {
        val b = buffer[i].toInt() and 0xFF
        if (b == 0) return@runCatching false
        if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) controlCount++
    }
    controlCount * 20 < count
}.getOrDefault(false)

internal fun mimeType(name: String): String =
    when (val extension = name.substringAfterLast('.', "").lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "md", "log" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
    }

/** The exact type if all match, else the shared group (all images, all videos…), else any. */
private fun shareType(files: List<File>): String {
    val types = files.map {
        val type = mimeType(it.name)
        if (type == "*/*") "application/octet-stream" else type
    }.distinct()
    types.singleOrNull()?.let { return it }
    val group = types.map { it.substringBefore('/') }.distinct().singleOrNull()
    return if (group == null) "*/*" else "$group/*"
}

/** Sends one or more files to another app. */
fun shareFiles(context: Context, paths: List<String>) {
    val res = localizedContext(context)
    FileOps.selection = null
    val files = paths.map { File(it) }
    if (files.isEmpty() || files.any { !it.isFile }) {
        FileOps.error = res.getString(R.string.error_file_not_found)
        return
    }
    val noApp = res.getString(R.string.error_no_app_receive)
    try {
        val uris = ArrayList<Uri>()
        files.forEach {
            uris.add(FileProvider.getUriForFile(context, "${context.packageName}.files", it))
        }
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        send.setType(shareType(files))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The read permission for every file passes through the chooser.
        val clip = ClipData.newRawUri(files[0].name, uris[0])
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        send.clipData = clip
        if (context.packageManager.queryIntentActivities(send, 0).isEmpty()) {
            FileOps.error = noApp
        } else {
            context.startActivity(
                Intent.createChooser(send, res.getString(R.string.action_share))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }
    } catch (e: ActivityNotFoundException) {
        FileOps.error = noApp
    } catch (e: Exception) {
        // Also covers a selection too large to hand to another app.
        FileOps.error = res.getString(R.string.error_cannot_share)
    }
}

/**
 * Opens a file. Built-in viewers handle PDFs, images, videos, audio, and plain
 * text/code files; "Open with" still offers external apps.
 */
fun openFile(
    context: Context,
    path: String,
    chooser: Boolean = false,
    listEntries: List<FileEntry> = emptyList(),
) {
    val res = localizedContext(context)
    val file = File(path)
    if (!file.isFile) {
        FileOps.error = res.getString(R.string.error_file_not_found)
        return
    }
    if (!chooser) {
        val flags = if (context is Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK
        when {
            file.extension.equals("pdf", ignoreCase = true) -> {
                context.startActivity(
                    Intent(context, PdfActivity::class.java)
                        .putExtra(PdfActivity.EXTRA_PATH, path)
                        .addFlags(flags),
                )
                return
            }
            isImageFile(file.name) -> {
                val peers = listEntries.filter { !it.isDir && isImageFile(it.name) }
                    .ifEmpty { listOf(entryFromFile(file)) }
                val index = peers.indexOfFirst { it.path == path }.coerceAtLeast(0)
                ViewerSession.set(peers, index, MediaKind.IMAGE)
                context.startActivity(
                    Intent(context, MediaViewerActivity::class.java)
                        .putExtra(MediaViewerActivity.EXTRA_PATH, path)
                        .putExtra(MediaViewerActivity.EXTRA_KIND, MediaKind.IMAGE.name)
                        .addFlags(flags),
                )
                return
            }
            isVideoFile(file.name) -> {
                val peers = listEntries.filter { !it.isDir && isVideoFile(it.name) }
                    .ifEmpty { listOf(entryFromFile(file)) }
                val index = peers.indexOfFirst { it.path == path }.coerceAtLeast(0)
                ViewerSession.set(peers, index, MediaKind.VIDEO)
                context.startActivity(
                    Intent(context, MediaViewerActivity::class.java)
                        .putExtra(MediaViewerActivity.EXTRA_PATH, path)
                        .putExtra(MediaViewerActivity.EXTRA_KIND, MediaKind.VIDEO.name)
                        .addFlags(flags),
                )
                return
            }
            isAudioFile(file.name) -> {
                val peers = listEntries.filter { !it.isDir && isAudioFile(it.name) }
                    .ifEmpty { listOf(entryFromFile(file)) }
                val index = peers.indexOfFirst { it.path == path }.coerceAtLeast(0)
                ViewerSession.set(peers, index, MediaKind.AUDIO)
                context.startActivity(
                    Intent(context, MediaViewerActivity::class.java)
                        .putExtra(MediaViewerActivity.EXTRA_PATH, path)
                        .putExtra(MediaViewerActivity.EXTRA_KIND, MediaKind.AUDIO.name)
                        .addFlags(flags),
                )
                return
            }
            isArchiveFile(file.name) -> {
                context.startActivity(
                    Intent(context, ArchiveViewerActivity::class.java)
                        .putExtra(ArchiveViewerActivity.EXTRA_PATH, path)
                        .addFlags(flags),
                )
                return
            }
            file.extension.lowercase() in officeExtensions -> {
                context.startActivity(
                    Intent(context, OfficeActivity::class.java)
                        .putExtra(OfficeActivity.EXTRA_PATH, path)
                        .addFlags(flags),
                )
                return
            }
            isTextFile(file) -> {
                context.startActivity(
                    Intent(context, TextViewerActivity::class.java)
                        .putExtra(TextViewerActivity.EXTRA_PATH, path)
                        .addFlags(flags),
                )
                return
            }
        }
    }
    val noApp = res.getString(R.string.error_no_app_open)
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeType(file.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Lets the read permission pass through the chooser too.
        view.clipData = ClipData.newRawUri(file.name, uri)
        if (!chooser) {
            context.startActivity(view)
        } else if (context.packageManager.queryIntentActivities(view, 0).isEmpty()) {
            FileOps.error = noApp
        } else {
            context.startActivity(
                Intent.createChooser(view, res.getString(R.string.action_open_with_short)),
            )
        }
    } catch (e: ActivityNotFoundException) {
        FileOps.error = noApp
    } catch (e: Exception) {
        FileOps.error = e.message ?: res.getString(R.string.error_cannot_open_file)
    }
}

internal fun entryFromFile(file: File): FileEntry = FileEntry(
    name = file.name,
    path = file.absolutePath,
    isDir = file.isDirectory,
    sizeBytes = file.length().coerceAtLeast(0L).toULong(),
    modifiedUnixSeconds = file.lastModified() / 1000L,
)
