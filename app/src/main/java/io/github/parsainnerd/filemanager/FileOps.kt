package io.github.parsainnerd.filemanager

import android.content.Context
import android.media.MediaScannerConnection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.ConflictPolicy
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.FileException
import io.github.parsainnerd.filemanager.core.copyItem
import io.github.parsainnerd.filemanager.core.deleteItem
import io.github.parsainnerd.filemanager.core.moveItem
import io.github.parsainnerd.filemanager.core.renameItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The item waiting to be pasted. */
data class Clip(val path: String, val name: String, val cut: Boolean)

/**
 * State of file operations. It lives outside the Activity so a running
 * operation and the clipboard survive screen rotation.
 */
object FileOps {
    var clip by mutableStateOf<Clip?>(null)
        private set

    /** Text of the progress dialog while an operation runs, else null. */
    var busy by mutableStateOf<String?>(null)
        private set

    var error by mutableStateOf<String?>(null)

    /** Destination folder of a paste that hit an existing name. */
    var conflict by mutableStateOf<String?>(null)

    /** Grows after every operation so the list reloads. */
    var revision by mutableIntStateOf(0)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Application context, used to keep MediaStore up to date. */
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun hold(entry: FileEntry, cut: Boolean) {
        clip = Clip(entry.path, entry.name, cut)
    }

    fun clear() {
        clip = null
        conflict = null
    }

    fun rename(entry: FileEntry, newName: String) =
        launchJob(
            "Renaming…",
            changed = listOf(entry.path, "${entry.path.substringBeforeLast('/')}/$newName"),
            onSuccess = { if (entry.name != newName) forget(entry.path) },
        ) {
            renameItem(entry.path, newName)
        }

    fun delete(entry: FileEntry) =
        launchJob("Deleting…", listOf(entry.path), onSuccess = { forget(entry.path) }) {
            deleteItem(entry.path)
        }

    fun paste(destination: String, policy: ConflictPolicy = ConflictPolicy.FAIL) {
        val item = clip ?: return
        conflict = null
        // "Keep both" and copying into the same folder pick a new name,
        // so then the whole destination folder is rescanned.
        val newName = policy == ConflictPolicy.KEEP_BOTH ||
            item.path.substringBeforeLast('/') == destination
        val target = if (newName) destination else "$destination/${item.name}"
        launchJob(
            if (item.cut) "Moving…" else "Copying…",
            changed = if (item.cut) listOf(item.path, target) else listOf(target),
            onSuccess = { clip = null },
            onExists = { conflict = destination },
        ) {
            if (item.cut) {
                moveItem(item.path, destination, policy)
            } else {
                copyItem(item.path, destination, policy)
            }
        }
    }

    /** Drops the clipboard if its item was renamed or deleted. */
    private fun forget(path: String) {
        val held = clip?.path ?: return
        if (held == path || held.startsWith("$path/")) clip = null
    }

    private fun launchJob(
        label: String,
        changed: List<String>,
        onSuccess: () -> Unit,
        onExists: (() -> Unit)? = null,
        work: () -> Unit,
    ) {
        if (busy != null) return
        busy = label
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(work) }
            busy = null
            result.fold(
                onSuccess = { onSuccess() },
                onFailure = {
                    if (it is FileException.AlreadyExists && onExists != null) {
                        onExists()
                    } else {
                        error = it.message ?: "The operation failed"
                    }
                },
            )
            revision++
            // Also after a failure: part of the work may have been done.
            rescan(changed)
        }
    }

    /** Asks MediaStore to re-read these paths, then reloads the list again. */
    private fun rescan(paths: List<String>) {
        val context = appContext ?: return
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { _, _ ->
            scope.launch { revision++ }
        }
    }
}
