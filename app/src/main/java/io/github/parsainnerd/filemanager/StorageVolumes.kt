package io.github.parsainnerd.filemanager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import java.io.File

data class RemovableVolume(
    val path: String,
    val label: String,
    val isUsb: Boolean,
    val usedBytes: Long,
    val totalBytes: Long,
    val readOnly: Boolean,
)

/** Lists mounted removable volumes (SD cards and USB OTG drives). */
fun listRemovableVolumes(context: Context): List<RemovableVolume> {
    val manager = context.getSystemService(StorageManager::class.java) ?: return emptyList()
    val res = localizedContext(context)
    val internal = Environment.getExternalStorageDirectory().absolutePath
    val found = mutableListOf<RemovableVolume>()
    val seen = HashSet<String>()

    for (volume in manager.storageVolumes) {
        if (!volume.isRemovable) continue
        if (volume.state != Environment.MEDIA_MOUNTED &&
            volume.state != Environment.MEDIA_MOUNTED_READ_ONLY
        ) {
            continue
        }
        val dir: File = if (Build.VERSION.SDK_INT >= 30) {
            volume.directory ?: continue
        } else {
            runCatching {
                val method = volume.javaClass.getMethod("getPathFile")
                method.invoke(volume) as? File
            }.getOrNull() ?: continue
        }
        val path = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        if (path == internal || !seen.add(path) || !dir.exists()) continue

        val desc = runCatching { volume.getDescription(context) }.getOrNull().orEmpty()
        val isUsb = desc.contains("usb", ignoreCase = true) ||
            desc.contains("otg", ignoreCase = true) ||
            path.contains("usb", ignoreCase = true)
        val label = desc.ifBlank {
            res.getString(if (isUsb) R.string.removable_usb_drive else R.string.removable_sd_card)
        }
        val stat = runCatching { StatFs(path) }.getOrNull()
        val total = stat?.totalBytes ?: 0L
        val used = if (stat != null) (stat.totalBytes - stat.availableBytes).coerceAtLeast(0L) else 0L
        val readOnly = volume.state == Environment.MEDIA_MOUNTED_READ_ONLY || !dir.canWrite()

        found.add(RemovableVolume(path, label, isUsb, used, total, readOnly))
    }
    return found
}

/** True when [path] is located on a removable volume rather than internal storage. */
fun isOnRemovableStorage(path: String): Boolean {
    val internal = Environment.getExternalStorageDirectory().absolutePath
    return path.startsWith("/storage/") && !path.startsWith(internal)
}

/** Observes live SD card / USB OTG mount and removal broadcasts. */
@Composable
fun ObserveStorageChanges(onChange: () -> Unit) {
    val context = LocalContext.current
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChange()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        context.registerReceiver(receiver, filter)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
}
