package io.github.parsainnerd.filemanager

import android.os.Environment
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder
import java.util.Date

/** "Internal storage/Download" for the folder that holds [path]. */
fun folderLabel(path: String): String =
    path.substringBeforeLast('/').replaceFirst(
        Environment.getExternalStorageDirectory().absolutePath,
        "Internal storage",
    )

/**
 * Long-press opens [menu]; while selecting, taps and long-presses both toggle.
 * [selected] is null outside multi-select.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PressableWithMenu(
    selected: Boolean?,
    menu: List<Pair<String, () -> Unit>>,
    onClick: (openMenu: () -> Unit) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val openMenu = { menuOpen = true }
    Box {
        content(
            Modifier.combinedClickable(
                onClick = { onClick(openMenu) },
                onLongClick = { if (selected == null) menuOpen = true else onClick(openMenu) },
            ),
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            menu.forEach { (label, action) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        menuOpen = false
                        action()
                    },
                )
            }
        }
    }
}

/** A row for a file, folder or trashed item. */
@Composable
fun ItemRow(
    leading: @Composable () -> Unit,
    name: String,
    detail: String,
    selected: Boolean?,
    menu: List<Pair<String, () -> Unit>>,
    onClick: (openMenu: () -> Unit) -> Unit,
) {
    PressableWithMenu(selected, menu, onClick) { press ->
        ListItem(
            modifier = press,
            colors = if (selected == true) {
                ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                )
            } else {
                ListItemDefaults.colors()
            },
            leadingContent = {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (selected == true) Text("✅", fontSize = 22.sp) else leading()
                }
            },
            headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(detail) },
        )
    }
}

/** Items waiting for a Rename or Delete dialog. */
class FileActions {
    var renaming by mutableStateOf<FileEntry?>(null)
    var deleting by mutableStateOf<List<FileEntry>?>(null)
    var details by mutableStateOf<FileEntry?>(null)
}

@Composable
fun FileActionDialogs(actions: FileActions) {
    actions.renaming?.let { entry ->
        RenameDialog(entry, onDismiss = { actions.renaming = null }) { newName ->
            actions.renaming = null
            FileOps.rename(entry, newName)
        }
    }
    actions.deleting?.let { items ->
        ConfirmDialog(
            "Move ${items.singleOrNull()?.name ?: "${items.size} items"} to trash?",
            "Move to trash",
            onDismiss = { actions.deleting = null },
        ) { FileOps.trash(items) }
    }
    actions.details?.let { entry ->
        DetailsDialog(entry, onDismiss = { actions.details = null })
    }
}

/** Files and folders as a list, or as a grid of large thumbnails. */
@Composable
fun FileItems(
    entries: List<FileEntry>,
    grid: Boolean,
    listState: LazyListState,
    gridState: LazyGridState,
    showFolder: Boolean,
    actions: FileActions,
    onOpenFolder: (String) -> Unit,
) {
    val context = LocalContext.current
    val selection = FileOps.selection

    fun menuFor(entry: FileEntry): List<Pair<String, () -> Unit>> {
        val menu = mutableListOf<Pair<String, () -> Unit>>()
        if (!entry.isDir) {
            menu.add("Open" to { openFile(context, entry.path) })
            menu.add("Open with" to { openFile(context, entry.path, chooser = true) })
            menu.add("Share" to { shareFiles(context, listOf(entry.path)) })
        }
        menu.add("Copy" to { FileOps.hold(listOf(entry), cut = false) })
        menu.add("Cut" to { FileOps.hold(listOf(entry), cut = true) })
        menu.add("Compress" to { FileOps.compress(listOf(entry)) })
        if (!entry.isDir && entry.name.endsWith(".zip", ignoreCase = true)) {
            menu.add("Extract here" to { FileOps.extract(entry, toFolder = false) })
            menu.add("Extract to folder" to { FileOps.extract(entry, toFolder = true) })
        }
        menu.add("Rename" to { actions.renaming = entry })
        menu.add("Delete" to { actions.deleting = listOf(entry) })
        menu.add("Details" to { actions.details = entry })
        menu.add("Select" to { FileOps.selection = setOf(entry.path) })
        return menu
    }

    fun tap(entry: FileEntry) {
        when {
            FileOps.selection != null -> FileOps.toggle(entry.path)
            entry.isDir -> onOpenFolder(entry.path)
            else -> openFile(context, entry.path)
        }
    }

    fun version(entry: FileEntry) = "${entry.modifiedUnixSeconds}-${entry.sizeBytes}"

    if (grid) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(112.dp),
            modifier = Modifier.fillMaxSize(),
            state = gridState,
            contentPadding = PaddingValues(8.dp),
        ) {
            items(entries, key = { it.path }) { entry ->
                val selected = selection?.contains(entry.path)
                PressableWithMenu(selected, menuFor(entry), { tap(entry) }) { press ->
                    Column(
                        press
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected == true) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    Color.Transparent
                                },
                            )
                            .padding(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                            Thumbnail(
                                entry.path, entry.name, entry.isDir, version(entry),
                                pixels = 320, iconSize = 40.sp,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (selected == true) Text("✅", fontSize = 22.sp)
                        }
                        Text(
                            entry.name,
                            minLines = 2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    } else {
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            items(entries, key = { it.path }) { entry ->
                val date = DateFormat.getDateFormat(context)
                    .format(Date(entry.modifiedUnixSeconds * 1000))
                val info =
                    if (entry.isDir) date
                    else "${Formatter.formatShortFileSize(context, entry.sizeBytes.toLong())}, $date"
                ItemRow(
                    leading = {
                        Thumbnail(
                            entry.path, entry.name, entry.isDir, version(entry),
                            pixels = 128, iconSize = 24.sp,
                            modifier = Modifier.fillMaxSize(),
                        )
                    },
                    name = entry.name,
                    detail = if (showFolder) "${folderLabel(entry.path)}\n$info" else info,
                    selected = selection?.contains(entry.path),
                    menu = menuFor(entry),
                    onClick = { tap(entry) },
                )
            }
        }
    }
}

/** Selection bar for files and folders. */
@Composable
fun FileSelectionBar(entries: List<FileEntry>, actions: FileActions) {
    val context = LocalContext.current
    val chosen = entries.filter { FileOps.selection?.contains(it.path) == true }
    // Folders cannot be shared, so the action is hidden if one is chosen.
    val share: List<Pair<String, () -> Unit>> =
        if (chosen.any { it.isDir }) {
            emptyList()
        } else {
            listOf("Share" to { shareFiles(context, chosen.map { it.path }) })
        }
    SelectionBar(
        count = chosen.size,
        onSelectAll = { FileOps.selection = entries.map { it.path }.toSet() },
        actions = share + listOf(
            "Copy" to { FileOps.hold(chosen, cut = false) },
            "Cut" to { FileOps.hold(chosen, cut = true) },
            "Compress" to { FileOps.compress(chosen) },
            "Delete" to { actions.deleting = chosen },
        ),
    )
}

/** Top bar of multi-select: close button, count and a row of actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionBar(
    count: Int,
    onSelectAll: () -> Unit,
    actions: List<Pair<String, () -> Unit>>,
) {
    Column {
        TopAppBar(
            title = { Text("$count selected") },
            navigationIcon = {
                TextButton(onClick = { FileOps.selection = null }) { Text("✕") }
            },
        )
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
            TextButton(onClick = onSelectAll) { Text("Select all") }
            actions.forEach { (label, action) ->
                TextButton(onClick = action, enabled = count > 0) { Text(label) }
            }
        }
    }
}

/**
 * Sort button with its menu. [current] is the order in use on this screen.
 * [hiddenToggle] adds "Show hidden files", for folder lists and search.
 */
@Composable
fun SortButton(current: SortOrder, hiddenToggle: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    fun mark(on: Boolean, label: String) = if (on) "✓ $label" else "    $label"
    Box {
        IconButton(onClick = { open = true }) { Text("⇅", fontSize = 22.sp) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            fun pick(order: SortOrder) {
                open = false
                Prefs.choose(order)
            }
            listOf(
                SortKey.NAME to "Name",
                SortKey.DATE to "Date",
                SortKey.SIZE to "Size",
                SortKey.TYPE to "Type",
            ).forEach { (key, label) ->
                DropdownMenuItem(
                    text = { Text(mark(current.key == key, label)) },
                    onClick = { pick(current.copy(key = key)) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(mark(current.ascending, "Ascending")) },
                onClick = { pick(current.copy(ascending = true)) },
            )
            DropdownMenuItem(
                text = { Text(mark(!current.ascending, "Descending")) },
                onClick = { pick(current.copy(ascending = false)) },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(mark(current.foldersFirst, "Folders first")) },
                onClick = { pick(current.copy(foldersFirst = !current.foldersFirst)) },
            )
            if (hiddenToggle) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(mark(Prefs.showHidden, "Show hidden files")) },
                    onClick = {
                        open = false
                        Prefs.toggleHidden()
                    },
                )
            }
        }
    }
}
