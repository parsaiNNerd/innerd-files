package io.github.parsainnerd.filemanager

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.parsainnerd.filemanager.core.OfficeDoc
import io.github.parsainnerd.filemanager.core.OfficeException
import io.github.parsainnerd.filemanager.core.OfficeKind
import io.github.parsainnerd.filemanager.core.openOffice
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pages are served to the WebView from [OfficeActivity]'s cache folder only. */
private const val ORIGIN = "https://office.invalid/"

private sealed interface OfficeState {
    data object Loading : OfficeState
    class Failed(val message: Int) : OfficeState
    class Ready(val doc: OfficeDoc) : OfficeState
}

/** View-only Word, PowerPoint, Excel and RTF viewer. Parsing is done in Rust. */
class OfficeActivity : ComponentActivity() {
    private var state by mutableStateOf<OfficeState>(OfficeState.Loading)
    private var source by mutableStateOf<File?>(null)
    private var output: File? = null
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.attach(applicationContext)
        FileOps.attach(applicationContext)
        enableEdgeToEdge()
        setContent {
            val dark = when (Prefs.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            ProvideAppLocale {
                MaterialTheme(colorScheme = appColors(dark)) {
                    Surface(Modifier.fillMaxSize()) {
                        Viewer()
                        OperationDialogs()
                    }
                }
            }
        }
        load()
    }

    override fun onDestroy() {
        scope.cancel()
        output?.deleteRecursively()
        super.onDestroy()
    }

    private fun load() {
        val root = File(cacheDir, "office")
        val folder = File(root, System.nanoTime().toString())
        output = folder
        scope.launch {
            state = withContext(Dispatchers.IO) {
                try {
                    // Pages left behind by a killed process are removed after a day.
                    val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000
                    root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
                    val file = resolve()
                    source = file
                    OfficeState.Ready(openOffice(file.absolutePath, folder.absolutePath))
                } catch (e: OfficeException.PasswordProtected) {
                    OfficeState.Failed(R.string.office_password)
                } catch (e: OfficeException.OldFormat) {
                    OfficeState.Failed(R.string.office_old_format)
                } catch (e: OfficeException.TooLarge) {
                    OfficeState.Failed(R.string.office_too_large)
                } catch (e: OfficeException) {
                    OfficeState.Failed(R.string.office_damaged)
                } catch (e: Throwable) {
                    // Unreadable links, missing permission, or out of memory.
                    OfficeState.Failed(R.string.error_cannot_open_file)
                }
            }
        }
    }

    /** Our own path, a file link, or a copy of what another app hands over. */
    private fun resolve(): File {
        intent.getStringExtra(EXTRA_PATH)?.let { return File(it) }
        val uri: Uri = requireNotNull(intent.data)
        if (uri.scheme == "file") return File(uri.path.orEmpty())
        var name = "document"
        contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        name = name.replace('/', '_').takeLast(80)
        if (name == "." || name == "..") name = "document"
        val root = File(cacheDir, "opened")
        val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000
        root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        val folder = File(root, System.nanoTime().toString()).apply { mkdirs() }
        val file = File(folder, name)
        requireNotNull(contentResolver.openInputStream(uri)).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return file
    }

    @Composable
    private fun Viewer() {
        val ready = state as? OfficeState.Ready
        val file = source
        var page by remember { mutableStateOf(0) }
        var anchor by remember { mutableStateOf("") }
        var searching by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var active by remember { mutableStateOf(0) }
        var count by remember { mutableStateOf(0) }
        var matching by remember { mutableStateOf(emptySet<Int>()) }
        var web by remember { mutableStateOf<WebView?>(null) }
        var menu by remember { mutableStateOf(false) }
        var slides by remember { mutableStateOf(false) }
        var details by remember { mutableStateOf(false) }

        fun closeSearch() {
            searching = false
            query = ""
            count = 0
            web?.clearMatches()
        }
        BackHandler(enabled = searching) { closeSearch() }

        // Sheets with a match are marked, so search covers every tab.
        LaunchedEffect(query, ready) {
            val doc = ready?.doc
            matching = if (query.isEmpty() || doc == null || doc.pages.size < 2) {
                emptySet()
            } else {
                withContext(Dispatchers.IO) {
                    val wanted = spellings(query)
                    doc.pages.indices.filter { index ->
                        val text = pageText(File(output, doc.pages[index].file))
                        wanted.any { text.contains(it, ignoreCase = true) }
                    }.toSet()
                }
            }
        }

        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BackButton { if (searching) closeSearch() else finish() }
                Text(
                    file?.name.orEmpty(),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (ready != null) {
                    ToolbarButton(R.drawable.ic_search, stringResource(R.string.action_search)) {
                        if (searching) closeSearch() else searching = true
                    }
                }
                if (file != null) {
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (ready?.doc?.kind == OfficeKind.SLIDES) {
                                MenuItem(R.string.office_slides) { menu = false; slides = true }
                            }
                            MenuItem(R.string.action_share) { menu = false; shareFiles(this@OfficeActivity, listOf(file.absolutePath)) }
                            MenuItem(R.string.action_details) { menu = false; details = true }
                            MenuItem(R.string.action_open_with) {
                                menu = false
                                openFile(this@OfficeActivity, file.absolutePath, chooser = true)
                            }
                        }
                    }
                }
            }

            if (searching) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = {
                            query = it
                            count = 0
                            web?.tag = null
                            if (it.isEmpty()) web?.clearMatches() else web?.findAllAsync(it)
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.action_search)) },
                    )
                    Text(
                        if (count == 0) "0" else stringResource(R.string.office_matches, active + 1, count),
                        Modifier.padding(horizontal = 4.dp),
                    )
                    TextButton(onClick = { web?.findNext(false) }, enabled = count > 0) { Text("▲") }
                    TextButton(onClick = { web?.findNext(true) }, enabled = count > 0) { Text("▼") }
                }
            }

            when (val now = state) {
                OfficeState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                is OfficeState.Failed -> Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(now.message))
                    Spacer(Modifier.height(16.dp))
                    if (file != null) {
                        Button(onClick = { openFile(this@OfficeActivity, file.absolutePath, chooser = true) }) {
                            Text(stringResource(R.string.action_open_with_short))
                        }
                    }
                    TextButton(onClick = { finish() }) { Text(stringResource(R.string.action_back)) }
                }
                is OfficeState.Ready -> {
                    val doc = now.doc
                    if (doc.truncated) {
                        Text(
                            stringResource(R.string.office_truncated),
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (doc.kind == OfficeKind.SHEETS) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            doc.pages.forEachIndexed { index, sheet ->
                                TextButton(onClick = { page = index; anchor = "" }) {
                                    Text(
                                        if (index in matching) "• ${sheet.title}" else sheet.title,
                                        fontWeight = if (index == page) FontWeight.Bold else FontWeight.Normal,
                                        color = if (index == page) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                    val css = styleSheet()
                    // A theme change builds the WebView again with the new colors.
                    key(css) {
                    val loaded = remember { arrayOf("") }
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        factory = { context ->
                            WebView(context).apply {
                                setBackgroundColor(Color.TRANSPARENT)
                                settings.javaScriptEnabled = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.useWideViewPort = true
                                setFindListener { ordinal, matches, done ->
                                    if (done) {
                                        active = ordinal
                                        count = matches
                                        // Persian text is often typed with Arabic letters, or the reverse.
                                        val other = spellings(query).getOrNull(1)
                                        if (matches == 0 && other != null && tag != other) {
                                            tag = other
                                            findAllAsync(other)
                                        }
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                                        serve(request.url.toString(), css)

                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                                    override fun onPageFinished(view: WebView, url: String) {
                                        if (query.isNotEmpty()) view.findAllAsync(query)
                                    }
                                }
                                web = this
                            }
                        },
                        update = { view ->
                            val url = ORIGIN + doc.pages[page].file + anchor
                            if (loaded[0] != url) {
                                loaded[0] = url
                                view.loadUrl(url)
                            }
                        },
                        onRelease = {
                            web = null
                            it.destroy()
                        },
                    )
                    }
                }
            }
        }

        if (slides && ready != null) {
            AlertDialog(
                onDismissRequest = { slides = false },
                title = { Text(stringResource(R.string.office_slides)) },
                text = {
                    LazyColumn {
                        items(ready.doc.slideTitles.size) { index ->
                            TextButton(onClick = {
                                slides = false
                                anchor = "#s${index + 1}"
                            }) {
                                val title = ready.doc.slideTitles[index]
                                Text(
                                    "${index + 1}. " + title.ifEmpty { stringResource(R.string.office_untitled) },
                                    Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { slides = false }) { Text(stringResource(R.string.action_close)) } },
            )
        }
        if (details && file != null) DetailsDialog(entryFromFile(file)) { details = false }
    }

    @Composable
    private fun MenuItem(label: Int, onClick: () -> Unit) {
        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = onClick)
    }

    /** Page colors follow the app theme. */
    @Composable
    private fun styleSheet(): String {
        val colors = MaterialTheme.colorScheme
        fun hex(color: androidx.compose.ui.graphics.Color) = "#%06X".format(color.toArgb() and 0xFFFFFF)
        fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val notes = quoted(stringResource(R.string.office_notes))
        val empty = quoted(stringResource(R.string.office_empty))
        val image = quoted(stringResource(R.string.office_no_image))
        return """
            body{margin:12px;font-family:sans-serif;line-height:1.5;overflow-wrap:break-word;
              background:${hex(colors.surface)};color:${hex(colors.onSurface)}}
            p,h1,h2,h3,h4,h5,h6{margin:.4em 0;white-space:pre-wrap;text-align:start;min-height:1em}
            p.li{display:list-item}
            img{max-width:100%;height:auto}
            .scroll{overflow-x:auto}
            table{border-collapse:collapse;margin:8px 0}
            td,th{border:1px solid ${hex(colors.outlineVariant)};padding:4px 8px;vertical-align:top}
            table.sheet td{min-width:4em;max-width:20em;white-space:pre-wrap}
            th{background:${hex(colors.surfaceVariant)};color:${hex(colors.onSurfaceVariant)}}
            .slide{border:1px solid ${hex(colors.outline)};border-radius:12px;padding:12px;margin-bottom:16px}
            .num{font-size:small;opacity:.6}
            .notes{border-top:1px dashed ${hex(colors.outline)};margin-top:12px;font-size:smaller}
            .label::before{content:$notes;font-weight:bold}
            .empty::before{content:$empty}
            .noimg::before{content:$image;opacity:.6}
        """.trimIndent()
    }

    /** Answers every request of the page; nothing outside its folder is readable. */
    private fun serve(url: String, css: String): WebResourceResponse {
        val name = url.removePrefix(ORIGIN).substringBefore('#')
        if (url.startsWith(ORIGIN) && name == "style.css") {
            return WebResourceResponse("text/css", "UTF-8", ByteArrayInputStream(css.toByteArray()))
        }
        val file = File(output, name)
        if (url.startsWith(ORIGIN) && '/' !in name && file.isFile) {
            val type = if (name.endsWith(".html")) "text/html" else mimeType(name)
            return WebResourceResponse(type, "UTF-8", file.inputStream())
        }
        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
    }

    companion object {
        const val EXTRA_PATH = "path"
    }
}

/** The query and, if different, its Arabic or Persian spelling. */
private fun spellings(query: String): List<String> {
    val persian = query.replace('ي', 'ی').replace('ك', 'ک')
    val arabic = query.replace('ی', 'ي').replace('ک', 'ك')
    return listOf(query, persian, arabic).distinct()
}

/** The visible text of a generated page. */
private fun pageText(file: File): String = runCatching {
    file.readText()
        .substringAfter("<body>")
        .replace(Regex("<[^>]*>"), "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&amp;", "&")
}.getOrDefault("")
