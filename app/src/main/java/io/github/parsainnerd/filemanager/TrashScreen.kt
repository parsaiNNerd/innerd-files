package io.github.parsainnerd.filemanager

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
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
    val grid = Prefs.isGrid("TRASH")
    val restoreLabel = stringResource(R.string.action_restore)
    val deleteForeverLabel = stringResource(R.string.action_delete_forever)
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
                    title = { Text(stringResource(R.string.category_trash)) },
                    navigationIcon = { BackButton(onBack) },
                    actions = {
                        ToolbarButton(
                            if (grid) R.drawable.ic_list else R.drawable.ic_grid,
                            stringResource(if (grid) R.string.action_show_as_list else R.string.action_show_as_grid),
                        ) { Prefs.toggleGrid("TRASH") }
                        SortButton(sort)
                        TextButton(
                            onClick = { emptying = true },
                            enabled = entries.isNotEmpty(),
                        ) { Text(stringResource(R.string.action_empty_trash)) }
                    },
                )
            }
        },
        bottomBar = {
            BottomBars {
                if (chosen.isNotEmpty()) {
                    ActionBar(
                        listOf(
                            BarAction(restoreLabel, R.drawable.ic_action_restore) {
                                FileOps.restore(chosen)
                            },
                            BarAction(deleteForeverLabel, R.drawable.ic_action_delete, destructive = true) {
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
                    result.exceptionOrNull()?.message ?: stringResource(R.string.trash_cannot_open),
                    Modifier.padding(32.dp),
                )
                entries.isEmpty() -> Text(stringResource(R.string.trash_empty))
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(bottom = padding.calculateBottomPadding()),
                ) {
                    items(entries, key = { it.id }) { entry ->
                        val folder = folderLabel(context, entry.originalPath)
                        val date = formatDate(entry.deletedUnixSeconds, context)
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
                            detail = stringResource(R.string.trash_detail, folder, date, size),
                            selected = selection?.contains(entry.id),
                            menu = listOf(
                                restoreLabel to { FileOps.restore(listOf(entry.id)) },
                                deleteForeverLabel to { deleting = listOf(entry.id) },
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
            ?: stringResource(R.string.items_count, ids.size)
        ConfirmDialog(
            stringResource(R.string.trash_delete_confirm, name),
            deleteForeverLabel,
            destructive = true,
            onDismiss = { deleting = null },
        ) { FileOps.deleteForever(ids) }
    }
    if (emptying) {
        ConfirmDialog(
            stringResource(R.string.trash_empty_confirm),
            stringResource(R.string.action_empty_trash),
            destructive = true,
            onDismiss = { emptying = false },
        ) { FileOps.emptyAll() }
    }
}
