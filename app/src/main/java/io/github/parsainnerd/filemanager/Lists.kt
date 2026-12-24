package io.github.parsainnerd.filemanager

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * A file, folder or trashed item. [selected] is null outside multi-select.
 * Long-press opens [menu]; while selecting, taps and long-presses both toggle.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ItemRow(
    isDir: Boolean,
    name: String,
    detail: String,
    selected: Boolean?,
    menu: List<Pair<String, () -> Unit>>,
    onClick: (openMenu: () -> Unit) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val openMenu = { menuOpen = true }
    Box {
        ListItem(
            modifier = Modifier.combinedClickable(
                onClick = { onClick(openMenu) },
                onLongClick = { if (selected == null) menuOpen = true else onClick(openMenu) },
            ),
            colors = if (selected == true) {
                ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                )
            } else {
                ListItemDefaults.colors()
            },
            leadingContent = {
                Text(if (selected == true) "✅" else if (isDir) "📁" else "📄")
            },
            headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(detail) },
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
