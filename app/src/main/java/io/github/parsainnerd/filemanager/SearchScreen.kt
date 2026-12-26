package io.github.parsainnerd.filemanager

import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.SearchResult
import io.github.parsainnerd.filemanager.core.SearchToken
import io.github.parsainnerd.filemanager.core.SortOrder
import io.github.parsainnerd.filemanager.core.searchItems
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

private const val LIMIT = 500

private data class Request(
    val query: String,
    val root: String,
    val sort: SortOrder,
    val showHidden: Boolean,
)

private data class Answer(val request: Request, val result: Result<SearchResult>)

/**
 * [folder] is where search was opened from, or null when opened from the
 * homepage. Query and scope are held by the caller, so they are still there
 * after visiting a folder from the results.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    folder: String?,
    query: String,
    onQuery: (String) -> Unit,
    allStorage: Boolean,
    onScope: (Boolean) -> Unit,
    listState: LazyListState,
    refresh: Int,
    onBack: () -> Unit,
    onOpenFolder: (String) -> Unit,
) {
    val root =
        if (allStorage || folder == null) Environment.getExternalStorageDirectory().absolutePath
        else folder
    val sort = Prefs.sort ?: BY_NAME
    val request = Request(query, root, sort, Prefs.showHidden)
    var answer by remember { mutableStateOf<Answer?>(null) }
    // A new request cancels this effect, so an old answer can never arrive late.
    LaunchedEffect(request, FileOps.revision, refresh) {
        if (query.isBlank()) {
            answer = null
            return@LaunchedEffect
        }
        delay(300)
        val token = SearchToken()
        try {
            coroutineScope {
                val search = async(Dispatchers.IO) {
                    runCatching { searchItems(
                            root, query, LIMIT.toUInt(), sort, request.showHidden, token,
                        ) }
                }
                try {
                    answer = Answer(request, search.await())
                } finally {
                    // Stops the Rust threads if we were cancelled while waiting.
                    token.cancel()
                }
            }
        } finally {
            token.close()
        }
    }

    // Results of another folder or hidden setting are never shown.
    val shown = answer?.takeIf {
        it.request.root == root && it.request.showHidden == request.showHidden &&
            query.isNotBlank()
    }
    val found = shown?.result?.getOrNull()
    val entries = found?.entries.orEmpty()
    val actions = remember { FileActions() }
    val gridState = remember { LazyGridState() }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    BackHandler(enabled = FileOps.selection != null) { FileOps.selection = null }

    Scaffold(
        bottomBar = {
            Column {
                val selecting = FileOps.selection?.isNotEmpty() == true
                PasteBar(null, aboveActionBar = selecting)
                FileActionBar(entries, actions)
            }
        },
        topBar = {
            if (FileOps.selection != null) {
                val all = entries
                SelectionBar(
                    count = all.count { FileOps.selection?.contains(it.path) == true },
                    onSelectAll = { FileOps.selection = all.map { it.path }.toSet() },
                )
            } else {
                TopAppBar(
                    title = {
                        OutlinedTextField(
                            value = query,
                            onValueChange = onQuery,
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            placeholder = { Text("Search by name") },
                            singleLine = true,
                        )
                    },
                    navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                    actions = { SortButton(sort, hiddenToggle = true) },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (folder != null) {
                Row(
                    Modifier.padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !allStorage,
                        onClick = { onScope(false) },
                        label = { Text("This folder") },
                    )
                    FilterChip(
                        selected = allStorage,
                        onClick = { onScope(true) },
                        label = { Text("All storage") },
                    )
                }
            }
            if (query.isNotBlank() && answer?.request != request) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (found?.truncated == true) {
                Text(
                    "Showing only the first $LIMIT matches. Type more to narrow down.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                when {
                    query.isBlank() -> Text("Type to search")
                    shown == null -> Unit
                    found == null -> Text(
                        shown.result.exceptionOrNull()?.message ?: "Search failed",
                        Modifier.padding(32.dp),
                    )
                    entries.isEmpty() -> Text("No matches")
                    else -> FileItems(
                        entries = entries,
                        grid = false,
                        listState = listState,
                        gridState = gridState,
                        showFolder = true,
                        actions = actions,
                        onOpenFolder = onOpenFolder,
                    )
                }
            }
        }
    }
    FileActionDialogs(actions)
}
