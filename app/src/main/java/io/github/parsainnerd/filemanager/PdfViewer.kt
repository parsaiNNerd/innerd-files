package io.github.parsainnerd.filemanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.github.parsainnerd.filemanager.core.CancelToken
import io.github.parsainnerd.filemanager.core.PdfBox
import io.github.parsainnerd.filemanager.core.PdfMatch
import io.github.parsainnerd.filemanager.core.PdfSearchListener
import io.github.parsainnerd.filemanager.core.PdfSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class Found(val page: Int, val boxes: List<PdfBox>)

/** A touch on text: [start] begins a selection, the others extend it. */
private class Touch(val page: Int, val at: Offset, val start: Boolean)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewer(pdf: PdfOpened, onBack: () -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val count = pdf.sizes.size
    val saved = remember { context.getSharedPreferences("pdf", Context.MODE_PRIVATE) }
    val viewport = remember {
        PdfViewport(pdf.sizes, with(density) { 8.dp.toPx() }).apply {
            topRoom = with(density) { 64.dp.toPx() }
            bottomRoom = with(density) { 64.dp.toPx() }
        }
    }
    val renderer = remember { PdfRenderer(pdf.document) }
    var restored by remember { mutableStateOf(false) }
    var dark by remember { mutableStateOf(saved.getBoolean("invert", false)) }
    var bars by remember { mutableStateOf(true) }
    var menu by remember { mutableStateOf(false) }
    var jumping by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val found = remember { mutableStateListOf<Found>() }
    var current by remember { mutableIntStateOf(0) }
    var scanned by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<Pair<Int, PdfSelection>?>(null) }
    val touches = remember { Channel<Touch>(Channel.UNLIMITED) }
    val drawer = rememberDrawerState(DrawerValue.Closed)

    // Back to the page and zoom of the last visit, once the size is known.
    LaunchedEffect(viewport.width > 0f) {
        if (viewport.width > 0f && !restored) {
            val last = saved.getString("at:${pdf.source.key}", null)?.split('|')
            val page = last?.getOrNull(0)?.toIntOrNull() ?: 0
            viewport.zoomTo(last?.getOrNull(1)?.toFloatOrNull() ?: 1f, Offset.Zero)
            viewport.goTo(page, last?.getOrNull(2)?.toFloatOrNull() ?: 0f)
            restored = true
        }
    }
    LaunchedEffect(restored) {
        if (!restored) return@LaunchedEffect
        snapshotFlow { Triple(viewport.x, viewport.y, viewport.zoom) }.collect {
            val page = viewport.pageAt(viewport.y)
            val within = (viewport.y - viewport.pageTop(page)) / viewport.pageHeight(page)
            saved.edit().putString("at:${pdf.source.key}", "$page|${viewport.zoom}|$within").apply()
        }
    }

    // Selection: the engine finds the characters, one touch after another.
    LaunchedEffect(Unit) {
        var page = 0
        var anchor = listOf<Int>()
        for (touch in touches) {
            if (touch.start) {
                page = touch.page
                val result = withContext(Dispatchers.Default) {
                    val index = pdf.document.charAt(page, touch.at.x, touch.at.y)
                    anchor = if (index < 0) emptyList() else pdf.document.wordAt(page, index)
                    if (anchor.size < 2) null else pdf.document.selection(page, anchor[0], anchor[1])
                }
                selected = result?.let { page to it }
            } else if (touch.page == page && anchor.size == 2) {
                val result = withContext(Dispatchers.Default) {
                    val index = pdf.document.charAt(page, touch.at.x, touch.at.y)
                    if (index < 0) {
                        null
                    } else {
                        pdf.document.selection(
                            page, minOf(anchor[0], index), maxOf(anchor[1], index),
                        )
                    }
                }
                if (result != null) selected = page to result
            }
        }
    }

    // Search runs in Rust and reports page by page.
    LaunchedEffect(query, searching) {
        found.clear()
        current = 0
        scanned = 0
        if (!searching || query.isBlank()) return@LaunchedEffect
        delay(300)
        val token = CancelToken()
        val results = Channel<Pair<Int, List<PdfMatch>>>(Channel.UNLIMITED)
        val first = viewport.current()
        val job = launch(Dispatchers.Default) {
            runCatching {
                pdf.document.search(
                    query,
                    object : PdfSearchListener {
                        override fun onPage(page: Int, matches: List<PdfMatch>) {
                            results.trySend(page to matches)
                        }
                    },
                    token,
                )
            }
            results.close()
        }
        try {
            var jumped = false
            for ((page, matches) in results) {
                matches.forEach { found.add(Found(page, it.boxes)) }
                scanned = page + 1
                // Jump to the first match from where the reader is.
                if (!jumped && page >= first && matches.isNotEmpty()) {
                    current = found.size - matches.size
                    jumped = true
                    matches[0].boxes.firstOrNull()?.let { viewport.show(page, it) }
                }
            }
            if (!jumped) found.firstOrNull()?.let { m ->
                m.boxes.firstOrNull()?.let { viewport.show(m.page, it) }
            }
            job.join()
        } finally {
            token.cancel()
        }
    }

    fun step(by: Int) {
        if (found.isEmpty()) return
        current = (current + by + found.size) % found.size
        val match = found[current]
        match.boxes.firstOrNull()?.let { viewport.show(match.page, it) }
        focus.clearFocus()
    }

    fun closeSearch() {
        searching = false
        query = ""
    }

    BackHandler {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            selected != null -> selected = null
            searching -> closeSearch()
            else -> onBack()
        }
    }

    val marks = buildList {
        found.forEachIndexed { i, m ->
            add(PdfMark(m.page, m.boxes, if (i == current) Color(0xFFFF9800) else Color(0xFFFFEB3B).copy(alpha = 0.6f)))
        }
        selected?.let { add(PdfMark(it.first, it.second.boxes, Color(0xFF90CAF9).copy(alpha = 0.7f))) }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        // Swiping must pan the page, not pull the drawer out.
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            ModalDrawerSheet {
                Text("Contents", Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                LazyColumn {
                    items(pdf.outline) { item ->
                        Text(
                            item.title,
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = item.page in 0 until count) {
                                    viewport.goTo(item.page)
                                    scope.launch { drawer.close() }
                                }
                                .padding(
                                    start = (16 + 16 * item.depth.coerceAtMost(6)).dp,
                                    end = 16.dp,
                                    top = 12.dp,
                                    bottom = 12.dp,
                                ),
                        )
                    }
                }
            }
        },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(if (dark) Color(0xFF1C1C1C) else Color(0xFFBDBDBD)),
        ) {
            PdfPagesView(
                viewport = viewport,
                renderer = renderer,
                dark = dark,
                marks = marks,
                onTap = {
                    if (selected != null) selected = null else if (!searching) bars = !bars
                },
                onSelect = { page, at, start -> touches.trySend(Touch(page, at, start)) },
                // Not the keyboard: it must not resize (and re-render) the pages.
                modifier = Modifier.fillMaxSize().windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout),
                ),
            )
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                if (searching) {
                    Surface(Modifier.fillMaxWidth().align(Alignment.TopCenter)) {
                        val keyboard = remember { FocusRequester() }
                        LaunchedEffect(Unit) { keyboard.requestFocus() }
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextField(
                                    value = query,
                                    onValueChange = { query = it },
                                    modifier = Modifier.weight(1f).focusRequester(keyboard),
                                    placeholder = { Text("Search in PDF") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                                )
                                ToolbarButton(R.drawable.ic_close, "Close search") { closeSearch() }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val status = when {
                                    query.isBlank() -> ""
                                    found.isNotEmpty() -> "${current + 1} of ${found.size}"
                                    scanned >= count -> "No matches"
                                    else -> "Searching…"
                                }
                                val progress = if (query.isNotBlank() && scanned < count) {
                                    " ($scanned/$count pages)"
                                } else {
                                    ""
                                }
                                Text(status + progress, Modifier.weight(1f).padding(start = 16.dp))
                                TextButton(onClick = { step(-1) }) { Text("Previous") }
                                TextButton(onClick = { step(1) }) { Text("Next") }
                            }
                        }
                    }
                } else if (bars) {
                    TopAppBar(
                        title = { Text(pdf.source.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                        windowInsets = WindowInsets(0, 0, 0, 0),
                        actions = {
                            ToolbarButton(R.drawable.ic_search, "Search") {
                                selected = null
                                searching = true
                            }
                            ToolbarButton(R.drawable.ic_action_share, "Share") {
                                send(context, pdf.source, Intent.ACTION_SEND)
                            }
                            Box {
                                ToolbarButton(R.drawable.ic_action_more, "More") { menu = true }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    @Composable
                                    fun item(text: String, action: () -> Unit) {
                                        DropdownMenuItem(
                                            text = { Text(text) },
                                            onClick = {
                                                menu = false
                                                action()
                                            },
                                        )
                                    }
                                    item(if (dark) "Light reading mode" else "Dark reading mode") {
                                        dark = !dark
                                        saved.edit().putBoolean("invert", dark).apply()
                                    }
                                    item("Jump to page") { jumping = true }
                                    if (pdf.outline.isNotEmpty()) {
                                        item("Contents") { scope.launch { drawer.open() } }
                                    }
                                    item("Open with") { send(context, pdf.source, Intent.ACTION_VIEW) }
                                }
                            }
                        },
                    )
                }
                val selection = selected
                if (selection != null) {
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        FloatingBar {
                            Row(horizontalArrangement = Arrangement.Center) {
                                TextButton(onClick = {
                                    copyText(context, selection.second.text)
                                    selected = null
                                }) { Text("Copy") }
                                TextButton(onClick = { selected = null }) { Text("Cancel") }
                            }
                        }
                    }
                } else if (bars && restored) {
                    Surface(
                        onClick = { jumping = true },
                        shape = MaterialTheme.shapes.extraLarge,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                    ) {
                        val page by remember { derivedStateOf { viewport.current() + 1 } }
                        Text("$page / $count", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                }
            }
        }
    }

    if (jumping) {
        var text by remember { mutableStateOf("") }
        val page = text.toIntOrNull()?.takeIf { it in 1..count }
        fun go() {
            if (page == null) return
            viewport.goTo(page - 1)
            jumping = false
        }
        AlertDialog(
            onDismissRequest = { jumping = false },
            title = { Text("Jump to page") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("1 to $count") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { go() }),
                )
            },
            confirmButton = { TextButton(onClick = { go() }, enabled = page != null) { Text("Go") } },
            dismissButton = { TextButton(onClick = { jumping = false }) { Text("Cancel") } },
        )
    }
}

private fun copyText(context: Context, text: String) {
    try {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("PDF text", text))
    } catch (e: Exception) {
        Toast.makeText(context, "Cannot copy that much text", Toast.LENGTH_SHORT).show()
    }
}

/** Share (ACTION_SEND) or "Open with" (ACTION_VIEW) another app. */
private fun send(context: Context, source: PdfSource, action: String) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", source.file)
        val intent = Intent(action)
        if (action == Intent.ACTION_SEND) {
            intent.setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        } else {
            intent.setDataAndType(uri, "application/pdf")
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(source.name, uri)
        val chooser = Intent.createChooser(intent, if (action == Intent.ACTION_SEND) "Share" else "Open with")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // "Open with" should not offer this viewer again.
        if (action == Intent.ACTION_VIEW) {
            chooser.putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(context, PdfActivity::class.java)),
            )
        }
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, "No app can take this file", Toast.LENGTH_SHORT).show()
    }
}
