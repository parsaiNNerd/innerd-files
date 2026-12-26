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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.SearchListener
import io.github.parsainnerd.filemanager.core.SearchToken
import io.github.parsainnerd.filemanager.core.searchItemsStream
import io.github.parsainnerd.filemanager.core.sortFound
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

private const val LIMIT = 500

private data class Request(
    val query: String,
    val root: String,
    val showHidden: Boolean,
)

/** One search. [entries] grows while the scan runs. */
private class Answer(val request: Request) {
    var entries by mutableStateOf<List<FileEntry>>(emptyList())
    var done by mutableStateOf(false)
    var truncated by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

/** The last finished search, so returning from a folder keeps the list and its place. */
private var lastAnswer: Answer? = null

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
    val context = LocalContext.current
    val root =
        if (allStorage || folder == null) Environment.getExternalStorageDirectory().absolutePath
        else folder
    val sort = Prefs.sort ?: BY_NAME
    val request = Request(query, root, Prefs.showHidden)
    var answer by remember { mutableStateOf(lastAnswer?.takeIf { it.request == request }) }
    // A new request cancels this effect, and each search fills only its own
    // answer, so old matches can never turn up in a new list.
    LaunchedEffect(request, FileOps.revision, refresh) {
        if (query.isBlank()) {
            answer = null
            return@LaunchedEffect
        }
        delay(300)
        val next = Answer(request)
        // A repeat of a finished search replaces it only when complete.
        val live = answer?.let { it.request != request || !it.done } ?: true
        if (live) answer = next
        val listener = object : SearchListener {
            override fun onMatches(entries: List<FileEntry>) {
                next.entries = next.entries + entries
            }
        }
        val token = SearchToken()
        try {
            coroutineScope {
                val search = async(Dispatchers.IO) {
                    runCatching {
                        searchItemsStream(
                            root, request.query, LIMIT.toUInt(), request.showHidden,
                            token, listener,
                        )
                    }
                }
                try {
                    search.await().fold(
                        onSuccess = { next.truncated = it },
                        onFailure = {
                            next.error = it.message ?: context.getString(R.string.search_failed)
                        },
                    )
                } finally {
                    // Stops the Rust threads if we were cancelled while waiting.
                    token.cancel()
                }
            }
        } finally {
            token.close()
        }
        // The finished list gets sorted; someone at the top stays there.
        if (live && listState.firstVisibleItemIndex == 0 &&
            listState.firstVisibleItemScrollOffset == 0
        ) {
            listState.requestScrollToItem(0)
        }
        next.done = true
        answer = next
        lastAnswer = next
    }

    // Results of another folder or hidden setting are never shown.
    val shown = answer?.takeIf {
        it.request.root == root && it.request.showHidden == request.showHidden &&
            query.isNotBlank()
    }
    val found = shown?.entries.orEmpty()
    val done = shown?.done == true
    // In the order found while searching, so rows do not jump around.
    val entries = remember(found, done, sort) { if (done) sortFound(found, sort) else found }
    val searching = query.isNotBlank() && (answer?.request != request || answer?.done != true)
    val actions = remember { FileActions() }
    val gridState = remember { LazyGridState() }
    val grid = Prefs.isGrid("SEARCH")
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    BackHandler(enabled = FileOps.selection != null) { FileOps.selection = null }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            BottomBars {
                PasteBar(null)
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
                            placeholder = { Text(stringResource(R.string.search_placeholder)) },
                            textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            singleLine = true,
                        )
                    },
                    navigationIcon = { BackButton(onBack) },
                    actions = {
                        ToolbarButton(
                            if (grid) R.drawable.ic_list else R.drawable.ic_grid,
                            stringResource(if (grid) R.string.action_show_as_list else R.string.action_show_as_grid),
                        ) { Prefs.toggleGrid("SEARCH") }
                        SortButton(sort, hiddenToggle = true)
                    },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding.exceptBottom())) {
            if (folder != null) {
                Row(
                    Modifier.padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !allStorage,
                        onClick = { onScope(false) },
                        label = { Text(stringResource(R.string.search_this_folder)) },
                    )
                    FilterChip(
                        selected = allStorage,
                        onClick = { onScope(true) },
                        label = { Text(stringResource(R.string.search_all_storage)) },
                    )
                }
            }
            if (searching) {
                Text(
                    stringResource(R.string.search_searching),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (shown != null && shown.error == null) {
                Text(
                    when {
                        shown.truncated -> stringResource(R.string.search_truncated, LIMIT)
                        entries.size == 1 -> stringResource(R.string.search_one_result)
                        else -> stringResource(R.string.search_results_count, entries.size)
                    },
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val error = shown?.error
                when {
                    query.isBlank() -> Text(stringResource(R.string.search_type_to_search))
                    error != null -> Text(error, Modifier.padding(32.dp))
                    entries.isNotEmpty() -> FileItems(
                        entries = entries,
                        grid = grid,
                        listState = listState,
                        gridState = gridState,
                        showFolder = true,
                        actions = actions,
                        onOpenFolder = onOpenFolder,
                        bottomPadding = padding.calculateBottomPadding(),
                    )
                    done -> Text(stringResource(R.string.search_no_matches))
                }
            }
        }
    }
    FileActionDialogs(actions)
}
