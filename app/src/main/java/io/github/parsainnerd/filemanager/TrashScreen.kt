package io.github.parsainnerd.filemanager

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.TrashEntry
import io.github.parsainnerd.filemanager.core.listTrashSorted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(refresh: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val sort = Prefs.sort ?: NEWEST_FIRST
    val loaded by produceState<Result<List<TrashEntry>>?>(null, sort, refresh, FileOps.revision) {
        value = withContext(Dispatchers.IO) { runCatching { listTrashSorted(trashDir, sort) } }
    }
    val listState = remember(sort) { LazyListState() }
    val entries = loaded?.getOrNull().orEmpty()
    val selection = FileOps.selection
    val chosen = entries.filter { selection?.contains(it.id) == true }.map { it.id }
    var deleting by remember { mutableStateOf<List<String>?>(null) }
    var emptying by remember { mutableStateOf(false) }
    BackHandler(enabled = selection != null) { FileOps.selection = null }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            if (selection != null) {
                SelectionBar(
                    count = chosen.size,
                    onSelectAll = { FileOps.selection = entries.map { it.id }.toSet() },
                )
            } else {
                TopAppBar(
                    title = { Text("Trash") },
                    navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                    actions = {
                        SortButton(sort)
                        TextButton(
                            onClick = { emptying = true },
                            enabled = entries.isNotEmpty(),
                        ) { Text("Empty trash") }
                    },
                )
            }
        },
        bottomBar = {
            BottomBars {
                if (chosen.isNotEmpty()) {
                    ActionBar(
                        listOf(
                            BarAction("Restore", R.drawable.ic_action_restore) {
                                FileOps.restore(chosen)
                            },
                            BarAction("Delete forever", R.drawable.ic_action_delete) {
                                deleting = chosen
                            },
                        ),
                    )
                }
            }
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding.exceptBottom()),
            contentAlignment = Alignment.Center,
        ) {
            val result = loaded
            when {
                result == null -> CircularProgressIndicator()
                result.isFailure -> Text(
                    result.exceptionOrNull()?.message ?: "Cannot open the trash",
                    Modifier.padding(32.dp),
                )
                entries.isEmpty() -> Text("Trash is empty")
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(bottom = padding.calculateBottomPadding()),
                ) {
                    items(entries, key = { it.id }) { entry ->
                        val folder = folderLabel(entry.originalPath)
                        val date = formatDate(entry.deletedUnixSeconds)
                        val size = Formatter.formatShortFileSize(context, entry.sizeBytes.toLong())
                        ItemRow(
                            key = entry.id,
                            leading = {
                                Thumbnail(
                                    "$trashDir/${entry.id}/data/${entry.name}",
                                    entry.name, entry.isDir, entry.sizeBytes.toString(),
                                    pixels = 128,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            },
                            name = entry.name,
                            detail = "From $folder\nDeleted $date, $size",
                            selected = selection?.contains(entry.id),
                            menu = listOf(
                                "Restore" to { FileOps.restore(listOf(entry.id)) },
                                "Delete forever" to { deleting = listOf(entry.id) },
                            ),
                            onClick = { openMenu ->
                                if (selection != null) FileOps.toggle(entry.id) else openMenu()
                            },
                        )
                    }
                }
            }
        }
    }

    deleting?.let { ids ->
        val name = entries.firstOrNull { it.id == ids.singleOrNull() }?.name
        ConfirmDialog(
            "Delete ${name ?: "${ids.size} items"} forever? This cannot be undone",
            "Delete forever",
            onDismiss = { deleting = null },
        ) { FileOps.deleteForever(ids) }
    }
    if (emptying) {
        ConfirmDialog(
            "Delete everything in the trash? This cannot be undone",
            "Empty trash",
            onDismiss = { emptying = false },
        ) { FileOps.emptyAll() }
    }
}
