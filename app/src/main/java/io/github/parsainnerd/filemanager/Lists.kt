package io.github.parsainnerd.filemanager

import android.os.Environment
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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

/** Long-press selects the item, or toggles it while selecting. */
private fun select(key: String) {
    if (FileOps.selection == null) FileOps.selection = setOf(key) else FileOps.toggle(key)
}

/** [menu] is for items whose tap opens one, as in the trash. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Pressable(
    key: String,
    menu: List<Pair<String, () -> Unit>>,
    onClick: (openMenu: () -> Unit) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        content(
            Modifier.combinedClickable(
                onClick = { onClick { menuOpen = true } },
                onLongClick = { select(key) },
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

/**
 * A row for a file, folder or trashed item. [selected] is null outside
 * selection mode; inside it a checkbox is shown.
 */
@Composable
fun ItemRow(
    key: String,
    leading: @Composable () -> Unit,
    name: String,
    detail: String,
    selected: Boolean?,
    menu: List<Pair<String, () -> Unit>> = emptyList(),
    onClick: (openMenu: () -> Unit) -> Unit,
) {
    Pressable(key, menu, onClick) { press ->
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
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { leading() }
            },
            headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(detail) },
            trailingContent = if (selected == null) {
                null
            } else {
                { Checkbox(checked = selected, onCheckedChange = null) }
            },
        )
    }
}

/** Items waiting for a Rename or Delete dialog. */
class FileActions {
    var renaming by mutableStateOf<FileEntry?>(null)
    var deleting by mutableStateOf<List<FileEntry>?>(null)
    var details by mutableStateOf<FileEntry?>(null)
    var zip by mutableStateOf<FileEntry?>(null)
}

private fun isZip(entry: FileEntry) =
    !entry.isDir && entry.name.endsWith(".zip", ignoreCase = true)

/** What tapping a zip offers. */
@Composable
private fun ZipDialog(entry: FileEntry, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val choices: List<Pair<String, () -> Unit>> = listOf(
        "Extract here" to { FileOps.extract(entry, toFolder = false) },
        "Extract to folder" to { FileOps.extract(entry, toFolder = true) },
        "Open with..." to { openFile(context, entry.path, chooser = true) },
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                choices.forEach { (label, action) ->
                    Text(
                        label,
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onDismiss()
                                action()
                            }
                            .padding(vertical = 14.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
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
    actions.zip?.let { entry ->
        ZipDialog(entry, onDismiss = { actions.zip = null })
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

    fun tap(entry: FileEntry) {
        when {
            FileOps.selection != null -> FileOps.toggle(entry.path)
            entry.isDir -> onOpenFolder(entry.path)
            isZip(entry) -> actions.zip = entry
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
                Pressable(entry.path, emptyList(), { tap(entry) }) { press ->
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
                            if (selected != null) {
                                Checkbox(
                                    checked = selected,
                                    onCheckedChange = null,
                                    modifier = Modifier.padding(4.dp),
                                )
                            }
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
                    key = entry.path,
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
                    onClick = { tap(entry) },
                )
            }
        }
    }
}

/** One button of the bottom bar. */
class BarAction(
    val label: String,
    val icon: Int,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** Top bar of selection mode: close button, count and Select all. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionBar(count: Int, onSelectAll: () -> Unit, canSelectAll: Boolean = true) {
    TopAppBar(
        title = { Text("$count selected") },
        navigationIcon = {
            TextButton(onClick = { FileOps.selection = null }) { Text("✕") }
        },
        actions = {
            TextButton(onClick = onSelectAll, enabled = canSelectAll) { Text("Select all") }
        },
    )
}

/** Actions on the selection, in rows of four so that all stay visible. */
@Composable
fun ActionBar(actions: List<BarAction>, more: @Composable () -> Unit = {}) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(Modifier.navigationBarsPadding()) {
            Column(Modifier.padding(vertical = 4.dp)) {
                actions.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        row.forEach { action -> BarButton(action, Modifier.weight(1f)) }
                    }
                }
            }
            Box(Modifier.align(Alignment.BottomEnd)) { more() }
        }
    }
}

@Composable
private fun BarButton(action: BarAction, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    Column(
        modifier
            .clickable(enabled = action.enabled, onClick = action.onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val tint = if (action.enabled) color else color.copy(alpha = 0.38f)
        Icon(painterResource(action.icon), contentDescription = null, tint = tint)
        Text(action.label, color = tint, maxLines = 1, style = MaterialTheme.typography.labelMedium)
    }
}

/** Bottom bar for selected files and folders; nothing while none is selected. */
@Composable
fun FileActionBar(entries: List<FileEntry>, actions: FileActions) {
    val context = LocalContext.current
    val chosen = entries.filter { FileOps.selection?.contains(it.path) == true }
    if (chosen.isEmpty()) return
    val single = chosen.singleOrNull()
    val file = single?.takeIf { !it.isDir }
    var moreOpen by remember { mutableStateOf(false) }

    ActionBar(
        listOf(
            BarAction("Copy", R.drawable.ic_action_copy) { FileOps.hold(chosen, cut = false) },
            BarAction("Cut", R.drawable.ic_action_cut) { FileOps.hold(chosen, cut = true) },
            BarAction("Delete", R.drawable.ic_action_delete) { actions.deleting = chosen },
            // Folders cannot be shared.
            BarAction("Share", R.drawable.ic_action_share, chosen.none { it.isDir }) {
                shareFiles(context, chosen.map { it.path })
            },
            BarAction("Rename", R.drawable.ic_action_rename, single != null) {
                actions.renaming = single
            },
            BarAction("Compress", R.drawable.ic_action_compress) { FileOps.compress(chosen) },
            BarAction("Details", R.drawable.ic_action_details, single != null) {
                actions.details = single
            },
            BarAction("More", R.drawable.ic_action_more, file != null) { moreOpen = true },
        ),
    ) {
        DropdownMenu(expanded = moreOpen && file != null, onDismissRequest = { moreOpen = false }) {
            if (file != null) {
                val items = mutableListOf<Pair<String, () -> Unit>>()
                // Tapping a zip offers the extract choices, so it has no "Open".
                if (isZip(file)) {
                    items.add("Extract here" to { FileOps.extract(file, toFolder = false) })
                    items.add("Extract to folder" to { FileOps.extract(file, toFolder = true) })
                } else {
                    items.add("Open" to { openFile(context, file.path) })
                }
                items.add("Open with..." to { openFile(context, file.path, chooser = true) })
                items.forEach { (label, action) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            moreOpen = false
                            FileOps.selection = null
                            action()
                        },
                    )
                }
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
