package io.github.parsainnerd.filemanager

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

private fun mimeType(name: String): String =
    when (val extension = name.substringAfterLast('.', "").lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "md", "log" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
    }

/** Opens a file in another app. APKs go to the system installer. */
fun openFile(context: Context, path: String, chooser: Boolean = false) {
    val file = File(path)
    if (!file.isFile) {
        FileOps.error = "File not found"
        return
    }
    val noApp = "No app can open this file"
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
            context.startActivity(Intent.createChooser(view, "Open with"))
        }
    } catch (e: ActivityNotFoundException) {
        FileOps.error = noApp
    } catch (e: Exception) {
        FileOps.error = e.message ?: "Cannot open this file"
    }
}
