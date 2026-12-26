package io.github.parsainnerd.filemanager

import android.content.Context
import android.os.Environment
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder

/** "Internal storage/Download" (localized) for the folder that holds [path]. */
fun folderLabel(context: Context, path: String): String =
    path.substringBeforeLast('/').replaceFirst(
        Environment.getExternalStorageDirectory().absolutePath,
        context.getString(R.string.internal_storage),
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
            headlineContent = {
                Text(
                    name,
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Text(
                    detail,
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                )
            },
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
        stringResource(R.string.archive_browse) to { openFile(context, entry.path) },
        stringResource(R.string.action_extract_here) to { FileOps.extract(entry, toFolder = false) },
        stringResource(R.string.action_extract_to_folder) to { FileOps.extract(entry, toFolder = true) },
        stringResource(R.string.action_open_with) to { openFile(context, entry.path, chooser = true) },
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                entry.name,
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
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
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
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
        val label = items.singleOrNull()?.name ?: stringResource(R.string.items_count, items.size)
        val warning = if (items.any { isOnRemovableStorage(it.path) }) {
            stringResource(R.string.dialog_move_to_trash, label) + "\n\n" +
                stringResource(R.string.removable_trash_warning)
        } else {
            stringResource(R.string.dialog_move_to_trash, label)
        }
        ConfirmDialog(
            warning,
            stringResource(R.string.dialog_move_to_trash_action),
            destructive = true,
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
    /** Room under the last item for the navigation buttons and floating bars. */
    bottomPadding: Dp,
) {
    val context = LocalContext.current
    val selection = FileOps.selection

    fun tap(entry: FileEntry) {
        when {
            FileOps.selection != null -> FileOps.toggle(entry.path)
            entry.isDir -> onOpenFolder(entry.path)
            isZip(entry) -> actions.zip = entry
            else -> openFile(context, entry.path, listEntries = entries)
        }
    }

    fun version(entry: FileEntry) = "${entry.modifiedUnixSeconds}-${entry.sizeBytes}"

    if (grid) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(112.dp),
            modifier = Modifier.fillMaxSize(),
            state = gridState,
            contentPadding = PaddingValues(
                start = 8.dp, top = 8.dp, end = 8.dp, bottom = bottomPadding + 8.dp,
            ),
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
                                pixels = 320,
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
                        val date = formatDate(entry.modifiedUnixSeconds, context)
                        val meta = if (entry.isDir) date
                        else Formatter.formatShortFileSize(context, entry.sizeBytes.toLong())
                        Text(
                            entry.name,
                            minLines = 2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                textDirection = TextDirection.Content,
                            ),
                        )
                        Text(
                            meta,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    } else {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(bottom = bottomPadding),
        ) {
            items(entries, key = { it.path }) { entry ->
                val date = formatDate(entry.modifiedUnixSeconds, context)
                val info =
                    if (entry.isDir) date
                    else "${Formatter.formatShortFileSize(context, entry.sizeBytes.toLong())}, $date"
                ItemRow(
                    key = entry.path,
                    leading = {
                        Thumbnail(
                            entry.path, entry.name, entry.isDir, version(entry),
                            pixels = 128,
                            modifier = Modifier.fillMaxSize(),
                        )
                    },
                    name = entry.name,
                    detail = if (showFolder) "${folderLabel(context, entry.path)}\n$info" else info,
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
    /** Highlights destructive actions (such as Delete / Delete forever) in red. */
    val destructive: Boolean = false,
    /** A menu that opens from this button. */
    val menu: (@Composable () -> Unit)? = null,
    val onClick: () -> Unit,
)

/** Top bar of selection mode: close button, count and Select all. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionBar(count: Int, onSelectAll: () -> Unit, canSelectAll: Boolean = true) {
    TopAppBar(
        title = { Text(stringResource(R.string.selected_count, count)) },
        navigationIcon = {
            ToolbarButton(
                R.drawable.ic_close,
                stringResource(R.string.action_stop_selecting),
            ) { FileOps.selection = null }
        },
        actions = {
            TextButton(onClick = onSelectAll, enabled = canSelectAll) {
                Text(stringResource(R.string.action_select_all))
            }
        },
    )
}

/** Actions on the selection, in one row of a floating bar. */
@Composable
fun ActionBar(actions: List<BarAction>) {
    FloatingBar {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            actions.forEach { action ->
                Box(Modifier.weight(1f)) {
                    BarButton(action)
                    action.menu?.invoke()
                }
            }
        }
    }
}

@Composable
private fun BarButton(action: BarAction) {
    val baseColor = if (action.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val tint = if (action.enabled) baseColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = action.enabled, role = Role.Button, onClick = action.onClick)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(action.icon), contentDescription = null, tint = tint)
        Text(
            action.label,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
        )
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

    val moreMenu: @Composable () -> Unit = {
        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
            @Composable
            fun item(label: String, enabled: Boolean = true, action: () -> Unit) {
                DropdownMenuItem(
                    text = { Text(label) },
                    enabled = enabled,
                    onClick = {
                        moreOpen = false
                        action()
                    },
                )
            }
            item(stringResource(R.string.action_compress)) { FileOps.compress(chosen) }
            item(stringResource(R.string.action_details), enabled = single != null) {
                actions.details = single
            }
            if (file != null) {
                // Tapping a zip offers the extract choices, so it has no "Open".
                if (isZip(file)) {
                    item(stringResource(R.string.action_extract_here)) {
                        FileOps.selection = null
                        FileOps.extract(file, toFolder = false)
                    }
                    item(stringResource(R.string.action_extract_to_folder)) {
                        FileOps.selection = null
                        FileOps.extract(file, toFolder = true)
                    }
                } else {
                    item(stringResource(R.string.action_open)) {
                        FileOps.selection = null
                        openFile(context, file.path, listEntries = entries)
                    }
                }
                item(stringResource(R.string.action_open_with)) {
                    FileOps.selection = null
                    openFile(context, file.path, chooser = true)
                }
            }
        }
    }

    ActionBar(
        listOf(
            BarAction(stringResource(R.string.action_copy), R.drawable.ic_action_copy) {
                FileOps.hold(chosen, cut = false)
            },
            BarAction(stringResource(R.string.action_move), R.drawable.ic_action_move) {
                FileOps.hold(chosen, cut = true)
            },
            BarAction(
                stringResource(R.string.action_delete),
                R.drawable.ic_action_delete,
                destructive = true,
            ) {
                actions.deleting = chosen
            },
            BarAction(
                stringResource(R.string.action_rename),
                R.drawable.ic_action_rename,
                single != null,
            ) {
                actions.renaming = single
            },
            // Folders cannot be shared.
            BarAction(
                stringResource(R.string.action_share),
                R.drawable.ic_action_share,
                chosen.none { it.isDir },
            ) {
                shareFiles(context, chosen.map { it.path })
            },
            BarAction(
                stringResource(R.string.action_more),
                R.drawable.ic_action_more,
                menu = moreMenu,
            ) { moreOpen = true },
        ),
    )
}

/**
 * Sort button with its menu. [current] is the order in use on this screen.
 * [hiddenToggle] adds "Show hidden files", for folder lists and search.
 */
@Composable
fun SortButton(current: SortOrder, hiddenToggle: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val selectedDesc = stringResource(R.string.action_selected)
    fun mark(on: Boolean): @Composable () -> Unit = {
        if (on) Icon(painterResource(R.drawable.ic_check), contentDescription = selectedDesc)
    }
    Box {
        ToolbarButton(R.drawable.ic_sort, stringResource(R.string.action_sort)) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            fun pick(order: SortOrder) {
                open = false
                Prefs.choose(order)
            }
            listOf(
                SortKey.NAME to R.string.sort_name,
                SortKey.DATE to R.string.sort_date,
                SortKey.SIZE to R.string.sort_size,
                SortKey.TYPE to R.string.sort_type,
            ).forEach { (key, labelRes) ->
                DropdownMenuItem(
                    text = { Text(stringResource(labelRes)) },
                    leadingIcon = mark(current.key == key),
                    onClick = { pick(current.copy(key = key)) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sort_ascending)) },
                leadingIcon = mark(current.ascending),
                onClick = { pick(current.copy(ascending = true)) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sort_descending)) },
                leadingIcon = mark(!current.ascending),
                onClick = { pick(current.copy(ascending = false)) },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sort_folders_first)) },
                leadingIcon = mark(current.foldersFirst),
                onClick = { pick(current.copy(foldersFirst = !current.foldersFirst)) },
            )
            if (hiddenToggle) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.show_hidden_files)) },
                    leadingIcon = mark(Prefs.showHidden),
                    onClick = {
                        open = false
                        Prefs.toggleHidden()
                    },
                )
            }
        }
    }
}
