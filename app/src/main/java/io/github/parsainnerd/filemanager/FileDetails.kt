package io.github.parsainnerd.filemanager

import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.FolderInfo
import io.github.parsainnerd.filemanager.core.SearchToken
import io.github.parsainnerd.filemanager.core.folderInfo
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Read-only facts about one file or folder. */
@Composable
fun DetailsDialog(entry: FileEntry, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val extension = if (entry.isDir) "" else entry.name.substringAfterLast('.', "").lowercase()
    val mime = remember(extension) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }
    val type = when {
        entry.isDir -> "Folder"
        extension.isEmpty() -> "File (no extension)"
        mime == null -> ".$extension file"
        else -> ".$extension file ($mime)"
    }
    val modified = Date(entry.modifiedUnixSeconds * 1000)
    val date = "${DateFormat.getMediumDateFormat(context).format(modified)}, " +
        DateFormat.getTimeFormat(context).format(modified)

    fun size(bytes: Long) = "${Formatter.formatFileSize(context, bytes)} ($bytes bytes)"

    // Counted in Rust; closing the dialog stops the count.
    var folder by remember(entry.path) { mutableStateOf<Result<FolderInfo>?>(null) }
    LaunchedEffect(entry.path) {
        if (!entry.isDir) return@LaunchedEffect
        val token = SearchToken()
        try {
            coroutineScope {
                val count = async(Dispatchers.IO) {
                    runCatching { folderInfo(entry.path, token) }
                }
                try {
                    folder = count.await()
                } finally {
                    token.cancel()
                }
            }
        } finally {
            token.close()
        }
    }

    val media by produceState(emptyList<Pair<String, String>>(), entry.path) {
        if (!entry.isDir && mime != null) {
            value = withContext(Dispatchers.IO) { mediaDetails(entry.path, mime) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Details") },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Detail("Name", entry.name)
                    Detail("Path", entry.path)
                    Detail("Type", type)
                    if (entry.isDir) {
                        val info = folder?.getOrNull()
                        when {
                            folder == null -> Detail("Size", "Calculating…")
                            info == null -> Detail("Size", "Cannot read this folder")
                            else -> {
                                val total = size(info.sizeBytes.toLong())
                                Detail(
                                    "Size",
                                    if (info.incomplete) "At least $total" else total,
                                )
                                val files = info.files.toLong()
                                val folders = info.folders.toLong()
                                Detail(
                                    "Contains",
                                    "${files + folders} items (files: $files, folders: $folders)",
                                )
                            }
                        }
                    } else {
                        Detail("Size", size(entry.sizeBytes.toLong()))
                    }
                    Detail("Modified", date)
                    media.forEach { (label, value) -> Detail(label, value) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Detail(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Dimensions or duration. Empty if the file cannot be read. Blocking. */
private fun mediaDetails(path: String, mime: String): List<Pair<String, String>> =
    runCatching {
        when (mime.substringBefore('/')) {
            "image" -> imageDetails(path)
            "video", "audio" -> playableDetails(path, video = mime.startsWith("video/"))
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

private fun imageDetails(path: String): List<Pair<String, String>> {
    val options = BitmapFactory.Options()
    options.inJustDecodeBounds = true
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return emptyList()
    // Photos are often stored sideways with a note to turn them.
    val turned = runCatching {
        ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) in 5..8
    }.getOrDefault(false)
    return listOf(dimensions(options.outWidth, options.outHeight, turned))
}

private fun playableDetails(path: String, video: Boolean): List<Pair<String, String>> {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(path)
        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull()
        val found = mutableListOf<Pair<String, String>>()
        if (video) {
            val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val rotation = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            if (width != null && height != null) {
                val turned = rotation == 90L || rotation == 270L
                found.add(dimensions(width.toInt(), height.toInt(), turned))
            }
        }
        number(MediaMetadataRetriever.METADATA_KEY_DURATION)?.let {
            found.add("Duration" to DateUtils.formatElapsedTime(it / 1000))
        }
        return found
    } finally {
        retriever.release()
    }
}

private fun dimensions(width: Int, height: Int, turned: Boolean): Pair<String, String> =
    "Dimensions" to if (turned) "$height × $width" else "$width × $height"
