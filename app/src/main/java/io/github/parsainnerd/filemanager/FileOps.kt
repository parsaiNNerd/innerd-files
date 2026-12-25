package io.github.parsainnerd.filemanager

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.BatchReport
import io.github.parsainnerd.filemanager.core.ConflictPolicy
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.FileException
import io.github.parsainnerd.filemanager.core.compressItems
import io.github.parsainnerd.filemanager.core.copyItems
import io.github.parsainnerd.filemanager.core.createFolder
import io.github.parsainnerd.filemanager.core.deleteTrashItems
import io.github.parsainnerd.filemanager.core.emptyTrash
import io.github.parsainnerd.filemanager.core.extractZip
import io.github.parsainnerd.filemanager.core.moveItems
import io.github.parsainnerd.filemanager.core.renameItem
import io.github.parsainnerd.filemanager.core.restoreItems
import io.github.parsainnerd.filemanager.core.trashItems
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The items waiting to be pasted. */
data class Clip(val paths: List<String>, val cut: Boolean) {
    val label: String
        get() = if (paths.size == 1) paths[0].substringAfterLast('/') else "${paths.size} items"
}

/** The hidden trash folder on internal storage. */
val trashDir: String
    get() = File(Environment.getExternalStorageDirectory(), ".FilesTrash").absolutePath

/**
 * State of file operations. It lives outside the Activity so a running
 * operation, the clipboard and the selection survive screen rotation.
 */
object FileOps {
    var clip by mutableStateOf<Clip?>(null)
        private set

    /**
     * Multi-select: null when off. Holds paths, or ids on the Trash screen.
     */
    var selection by mutableStateOf<Set<String>?>(null)

    /** A newly created folder that the list should scroll to. */
    var reveal by mutableStateOf<String?>(null)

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

    fun toggle(key: String) {
        val current = selection ?: return
        selection = if (key in current) current - key else current + key
    }

    fun hold(entries: List<FileEntry>, cut: Boolean) {
        selection = null
        if (entries.isNotEmpty()) clip = Clip(entries.map { it.path }, cut)
    }

    fun clear() {
        clip = null
        conflict = null
    }

    fun rename(entry: FileEntry, newName: String) {
        val newPath = "${entry.path.substringBeforeLast('/')}/$newName"
        launchJob(
            "Renaming…",
            onDone = { if (entry.name != newName) forget(listOf(entry.path)) },
        ) {
            renameItem(entry.path, newName)
            BatchReport(listOf(entry.path, newPath), emptyList())
        }
    }

    fun newFolder(parent: String, name: String) {
        var created: String? = null
        launchJob("Creating folder…", onDone = { reveal = created }) {
            val path = createFolder(parent, name)
            created = path
            BatchReport(listOf(path), emptyList())
        }
    }

    fun paste(destination: String, policy: ConflictPolicy = ConflictPolicy.FAIL) {
        val item = clip ?: return
        conflict = null
        launchJob(
            if (item.cut) "Moving…" else "Copying…",
            // Keep the clipboard if nothing at all could be pasted.
            onDone = { if (it.changed.isNotEmpty()) clip = null },
            onExists = { conflict = destination },
        ) {
            if (item.cut) {
                moveItems(item.paths, destination, policy)
            } else {
                copyItems(item.paths, destination, policy)
            }
        }
    }

    fun trash(entries: List<FileEntry>) {
        val paths = entries.map { it.path }
        launchJob("Moving to trash…", onDone = { forget(it.changed) }) {
            trashItems(paths, trashDir)
        }
    }

    fun compress(entries: List<FileEntry>) {
        val paths = entries.map { it.path }
        launchJob("Compressing…") { BatchReport(listOf(compressItems(paths)), emptyList()) }
    }

    fun extract(entry: FileEntry, toFolder: Boolean) =
        launchJob("Extracting…") { BatchReport(extractZip(entry.path, toFolder), emptyList()) }

    fun restore(ids: List<String>) =
        launchJob("Restoring…") { restoreItems(ids, trashDir) }

    fun deleteForever(ids: List<String>) =
        launchJob("Deleting…") { deleteTrashItems(ids, trashDir) }

    fun emptyAll() = launchJob("Emptying trash…") { emptyTrash(trashDir) }

    /** Drops clipboard items that were renamed or moved to the trash. */
    private fun forget(gone: List<String>) {
        val held = clip ?: return
        val removed = gone.toHashSet()
        val left = held.paths.filterNot { path ->
            generateSequence(path) { p -> p.substringBeforeLast('/', "").ifEmpty { null } }
                .any { it in removed }
        }
        clip = if (left.isEmpty()) null else held.copy(paths = left)
    }

    private fun launchJob(
        label: String,
        onDone: (BatchReport) -> Unit = {},
        onExists: (() -> Unit)? = null,
        work: () -> BatchReport,
    ) {
        if (busy != null) return
        busy = label
        selection = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(work) }
            busy = null
            result.fold(
                onSuccess = { report ->
                    onDone(report)
                    if (report.failures.isNotEmpty()) error = describe(report)
                    rescan(report.changed)
                },
                onFailure = {
                    if (it is FileException.AlreadyExists && onExists != null) {
                        onExists()
                    } else {
                        error = it.message ?: "The operation failed"
                    }
                },
            )
            revision++
        }
    }

    private fun describe(report: BatchReport): String {
        val shown = report.failures.take(8).joinToString("\n") { "${it.name}: ${it.message}" }
        val more = report.failures.size - 8
        return "${report.failures.size} item(s) skipped or failed:\n$shown" +
            if (more > 0) "\n…and $more more" else ""
    }

    /** Asks MediaStore to re-read these paths, then reloads the list again. */
    private fun rescan(paths: List<String>) {
        val context = appContext ?: return
        if (paths.isEmpty()) return
        val left = AtomicInteger(paths.size)
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { _, _ ->
            if (left.decrementAndGet() == 0) scope.launch { revision++ }
        }
    }
}
