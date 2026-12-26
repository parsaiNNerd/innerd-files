package io.github.parsainnerd.filemanager

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

private fun mimeType(name: String): String =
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

/** Opens a file in another app. APKs go to the system installer. */
fun openFile(context: Context, path: String, chooser: Boolean = false) {
    val res = localizedContext(context)
    val file = File(path)
    if (!file.isFile) {
        FileOps.error = res.getString(R.string.error_file_not_found)
        return
    }
    // PDFs open in the built-in viewer; "Open with" still offers other apps.
    if (!chooser && file.extension.equals("pdf", ignoreCase = true)) {
        context.startActivity(
            Intent(context, PdfActivity::class.java)
                .putExtra(PdfActivity.EXTRA_PATH, path)
                .addFlags(if (context is android.app.Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return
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
