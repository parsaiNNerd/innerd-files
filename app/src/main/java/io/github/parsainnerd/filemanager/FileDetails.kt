package io.github.parsainnerd.filemanager

import android.content.Context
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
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
        entry.isDir -> stringResource(R.string.details_folder)
        extension.isEmpty() -> stringResource(R.string.details_file_no_ext)
        mime == null -> stringResource(R.string.details_file_ext, extension)
        else -> stringResource(R.string.details_file_ext_mime, extension, mime)
    }
    val date = "${formatDate(entry.modifiedUnixSeconds, context)}, " +
        DateFormat.getTimeFormat(context).format(Date(entry.modifiedUnixSeconds * 1000))

    fun size(bytes: Long) = context.getString(
        R.string.details_size_bytes,
        Formatter.formatFileSize(context, bytes),
        bytes,
    )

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
            value = withContext(Dispatchers.IO) { mediaDetails(context, entry.path, mime) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_details)) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Detail(stringResource(R.string.details_name), entry.name, TextDirection.Content)
                    Detail(stringResource(R.string.details_path), entry.path, TextDirection.Ltr)
                    Detail(stringResource(R.string.details_type), type)
                    if (entry.isDir) {
                        val info = folder?.getOrNull()
                        val sizeLabel = stringResource(R.string.details_size)
                        when {
                            folder == null -> Detail(sizeLabel, stringResource(R.string.details_calculating))
                            info == null -> Detail(sizeLabel, stringResource(R.string.details_cannot_read_folder))
                            else -> {
                                val total = size(info.sizeBytes.toLong())
                                Detail(
                                    sizeLabel,
                                    if (info.incomplete) stringResource(R.string.details_size_at_least, total) else total,
                                )
                                val files = info.files.toLong()
                                val folders = info.folders.toLong()
                                Detail(
                                    stringResource(R.string.details_contains),
                                    stringResource(R.string.details_contains_value, files + folders, files, folders),
                                )
                            }
                        }
                    } else {
                        Detail(stringResource(R.string.details_size), size(entry.sizeBytes.toLong()))
                    }
                    Detail(stringResource(R.string.details_modified), date)
                    media.forEach { (label, value) -> Detail(label, value) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
private fun Detail(label: String, value: String, direction: TextDirection = TextDirection.ContentOrLtr) {
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(textDirection = direction))
    }
}

/** Dimensions or duration. Empty if the file cannot be read. Blocking. */
private fun mediaDetails(context: Context, path: String, mime: String): List<Pair<String, String>> =
    runCatching {
        when (mime.substringBefore('/')) {
            "image" -> imageDetails(context, path)
            "video", "audio" -> playableDetails(context, path, video = mime.startsWith("video/"))
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

private fun imageDetails(context: Context, path: String): List<Pair<String, String>> {
    val options = BitmapFactory.Options()
    options.inJustDecodeBounds = true
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return emptyList()
    // Photos are often stored sideways with a note to turn them.
    val turned = runCatching {
        ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) in 5..8
    }.getOrDefault(false)
    return listOf(dimensions(context, options.outWidth, options.outHeight, turned))
}

private fun playableDetails(context: Context, path: String, video: Boolean): List<Pair<String, String>> {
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
                found.add(dimensions(context, width.toInt(), height.toInt(), turned))
            }
        }
        number(MediaMetadataRetriever.METADATA_KEY_DURATION)?.let {
            found.add(context.getString(R.string.details_duration) to DateUtils.formatElapsedTime(it / 1000))
        }
        return found
    } finally {
        retriever.release()
    }
}

private fun dimensions(context: Context, width: Int, height: Int, turned: Boolean): Pair<String, String> =
    context.getString(R.string.details_dimensions) to if (turned) "$height × $width" else "$width × $height"
