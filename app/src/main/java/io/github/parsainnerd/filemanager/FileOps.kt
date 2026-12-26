package io.github.parsainnerd.filemanager

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.BatchReport
import io.github.parsainnerd.filemanager.core.CancelToken
import io.github.parsainnerd.filemanager.core.ConflictPolicy
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.FileException
import io.github.parsainnerd.filemanager.core.Progress
import io.github.parsainnerd.filemanager.core.ProgressListener
import io.github.parsainnerd.filemanager.core.compressItemsJob
import io.github.parsainnerd.filemanager.core.createFolder
import io.github.parsainnerd.filemanager.core.deleteExpiredTrash
import io.github.parsainnerd.filemanager.core.deleteTrashItems
import io.github.parsainnerd.filemanager.core.emptyTrash
import io.github.parsainnerd.filemanager.core.extractZipJob
import io.github.parsainnerd.filemanager.core.renameItem
import io.github.parsainnerd.filemanager.core.restoreItems
import io.github.parsainnerd.filemanager.core.transferItemsJob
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
    fun label(context: Context): String =
        if (paths.size == 1) paths[0].substringAfterLast('/')
        else context.getString(R.string.items_count, paths.size)
}

/** The hidden trash folder on internal storage. */
val trashDir: String
    get() = File(Environment.getExternalStorageDirectory(), ".FilesTrash").absolutePath

/** Whole percent done, or null while the size is not known. */
fun Progress.percent(): Int? =
    if (totalBytes == 0uL) null else (doneBytes.toDouble() * 100 / totalBytes.toDouble()).toInt()

/** The running operation. Only those with a [token] report progress and can be cancelled. */
class Operation(val label: String, val token: CancelToken?) {
    val started = SystemClock.elapsedRealtime()
    var progress by mutableStateOf<Progress?>(null)
    var cancelling by mutableStateOf(false)
}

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

    var operation by mutableStateOf<Operation?>(null)
        private set

    /** A message that is not an error. */
    var notice by mutableStateOf<String?>(null)

    /** Title of the notification left by a long operation, if it took a while. */
    var outcome: String? = null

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

    private fun res(id: Int, vararg args: Any): String {
        val ctx = appContext?.let { localizedContext(it) } ?: return ""
        return if (args.isEmpty()) ctx.getString(id) else ctx.getString(id, *args)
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

    fun notifyFileUpdated(path: String) {
        rescan(listOf(path))
        revision++
    }

    fun rename(entry: FileEntry, newName: String) {
        val newPath = "${entry.path.substringBeforeLast('/')}/$newName"
        launchJob(
            res(R.string.op_renaming),
            onDone = { if (entry.name != newName) forget(listOf(entry.path)) },
        ) {
            renameItem(entry.path, newName)
            finished(entry.path, newPath)
        }
    }

    fun newFolder(parent: String, name: String) {
        var created: String? = null
        launchJob(res(R.string.op_creating_folder), onDone = { reveal = created }) {
            val path = createFolder(parent, name)
            created = path
            finished(path)
        }
    }

    fun paste(destination: String, policy: ConflictPolicy = ConflictPolicy.FAIL) {
        val item = clip ?: return
        conflict = null
        launchJob(
            res(if (item.cut) R.string.op_moving else R.string.op_copying),
            // Keep the clipboard if nothing at all could be pasted, and keep
            // what was not moved yet after cancelling.
            onDone = {
                if (it.cancelled) {
                    if (item.cut) forget(it.changed)
                } else if (it.changed.isNotEmpty()) {
                    clip = null
                }
            },
            onExists = { conflict = destination },
            long = true,
        ) { running ->
            transferItemsJob(
                item.paths, destination, policy, item.cut,
                running.token!!, listenerFor(running),
            )
        }
    }

    fun trash(entries: List<FileEntry>, onComplete: (() -> Unit)? = null) {
        val paths = entries.map { it.path }
        launchJob(
            res(R.string.op_moving_to_trash),
            onDone = {
                forget(it.changed)
                onComplete?.invoke()
            },
        ) {
            trashItems(paths, trashDir)
        }
    }

    fun compress(entries: List<FileEntry>) {
        val paths = entries.map { it.path }
        launchJob(res(R.string.op_compressing), long = true) { running ->
            compressItemsJob(paths, running.token!!, listenerFor(running))
        }
    }

    fun extract(entry: FileEntry, toFolder: Boolean) =
        launchJob(res(R.string.op_extracting), long = true) { running ->
            extractZipJob(entry.path, toFolder, running.token!!, listenerFor(running))
        }

    fun restore(ids: List<String>) =
        launchJob(res(R.string.op_restoring)) { restoreItems(ids, trashDir) }

    fun deleteForever(ids: List<String>) =
        launchJob(res(R.string.op_deleting)) { deleteTrashItems(ids, trashDir) }

    fun emptyAll() = launchJob(res(R.string.op_emptying_trash)) { emptyTrash(trashDir) }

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

    /** Silent: nothing is shown, whether or not anything had expired. */
    fun deleteExpired(days: Int) {
        if (days <= 0) return
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching { deleteExpiredTrash(trashDir, days.toUInt()) }.getOrNull()
            }
            // Anything that failed stays in the trash for the next start.
            if (report != null && report.changed.isNotEmpty()) {
                rescan(report.changed)
                revision++
            }
        }
    }

    fun cancel() {
        val running = operation ?: return
        val token = running.token ?: return
        running.cancelling = true
        token.cancel()
    }

    private fun finished(vararg changed: String) =
        BatchReport(cancelled = false, changed = changed.toList(), failures = emptyList())

    /** Called from the thread doing the work. */
    private fun listenerFor(running: Operation) = object : ProgressListener {
        override fun onProgress(progress: Progress) {
            running.progress = progress
        }
    }

    private fun launchJob(
        label: String,
        onDone: (BatchReport) -> Unit = {},
        onExists: (() -> Unit)? = null,
        long: Boolean = false,
        work: (Operation) -> BatchReport,
    ) {
        if (operation != null) {
            notice = res(R.string.op_already_running)
            return
        }
        val running = Operation(label, if (long) CancelToken() else null)
        operation = running
        outcome = null
        selection = null
        if (long) startService()
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { work(running) } }
            var ending: String? = null
            result.fold(
                onSuccess = { report ->
                    onDone(report)
                    val failed = if (report.failures.isEmpty()) null else describe(report)
                    if (report.cancelled) {
                        val head = res(
                            if (report.changed.isEmpty()) R.string.op_cancelled
                            else R.string.op_cancelled_kept,
                        )
                        notice = head + if (failed == null) "" else "\n\n$failed"
                        ending = res(R.string.op_cancelled_short)
                    } else {
                        error = failed
                        ending = res(
                            if (failed == null) R.string.op_done
                            else R.string.op_finished_with_errors,
                        )
                    }
                    rescan(report.changed)
                },
                onFailure = {
                    if (it is FileException.AlreadyExists && onExists != null) {
                        onExists()
                    } else {
                        error = it.message ?: res(R.string.op_failed)
                        ending = res(R.string.op_failed_short)
                    }
                },
            )
            // Quick operations leave no notification behind.
            if (long && SystemClock.elapsedRealtime() - running.started > 500) outcome = ending
            operation = null
            running.token?.close()
            revision++
        }
    }

    /** Without the service the operation still runs while the app is open. */
    private fun startService() {
        val context = appContext ?: return
        runCatching {
            context.startForegroundService(Intent(context, OperationService::class.java))
        }
    }

    private fun describe(report: BatchReport): String {
        val shown = report.failures.take(8).joinToString("\n") { "${it.name}: ${it.message}" }
        val more = report.failures.size - 8
        return res(R.string.op_failures_header, report.failures.size, shown) +
            if (more > 0) res(R.string.op_failures_more, more) else ""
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
