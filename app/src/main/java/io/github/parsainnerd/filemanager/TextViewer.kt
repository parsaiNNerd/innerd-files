package io.github.parsainnerd.filemanager

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_EDIT_BYTES = 5L * 1024L * 1024L

class TextViewerActivity : ComponentActivity() {
    private var file: File? = null
    private var displayName: String = ""
    private var externalOnly: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileOps.attach(applicationContext)
        Prefs.attach(applicationContext)
        enableEdgeToEdge()
        resolveSource()
        setContent {
            val dark = when (Prefs.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                val style = SystemBarStyle.auto(
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                ) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            ProvideAppLocale {
                MaterialTheme(colorScheme = appColors(dark)) {
                    Surface(Modifier.fillMaxSize()) {
                        val target = file
                        if (target == null || !target.isFile) {
                            Column(
                                Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(stringResource(R.string.text_cannot_open))
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = { finish() }) { Text(stringResource(R.string.action_back)) }
                            }
                        } else {
                            TextViewerScreen(
                                file = target,
                                title = displayName.ifBlank { target.name },
                                externalOnly = externalOnly,
                                dark = dark,
                                onBack = { finish() },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun resolveSource() {
        intent.getStringExtra(EXTRA_PATH)?.let { path ->
            val f = File(path)
            file = f
            displayName = f.name
            externalOnly = false
            return
        }
        val uri: Uri = intent.data ?: return
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            file = f
            displayName = f.name
            externalOnly = false
            return
        }
        runCatching {
            var name = "document.txt"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
            name = name.replace('/', '_').takeLast(120)
            val root = File(cacheDir, "opened")
            val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000
            root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
            val folder = File(root, System.nanoTime().toString()).apply { mkdirs() }
            val dest = File(folder, name)
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            file = dest
            displayName = name
            externalOnly = true
        }
    }

    companion object {
        const val EXTRA_PATH = "path"
    }
}

private data class LoadedText(
    val text: String,
    val usesCrlf: Boolean,
    val tooLarge: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TextViewerScreen(
    file: File,
    title: String,
    externalOnly: Boolean,
    dark: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loaded by produceState<Result<LoadedText>?>(null, file.absolutePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val large = file.length() > MAX_EDIT_BYTES
                val raw = if (large) {
                    file.inputStream().use { input ->
                        val buf = ByteArray(256 * 1024)
                        val count = input.read(buf)
                        if (count <= 0) "" else String(buf, 0, count, StandardCharsets.UTF_8)
                    }
                } else {
                    file.readText(StandardCharsets.UTF_8)
                }
                val crlf = raw.contains("\r\n")
                LoadedText(raw.replace("\r\n", "\n"), crlf, large)
            }
        }
    }

    var text by remember { mutableStateOf("") }
    var savedText by remember { mutableStateOf("") }
    var usesCrlf by remember { mutableStateOf(false) }
    var readOnly by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf(false) }
    var wrap by remember { mutableStateOf(true) }
    var showLineNumbers by remember { mutableStateOf(true) }
    var fontSizeSp by remember { mutableIntStateOf(14) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var activeMatch by remember { mutableIntStateOf(0) }
    var showUnsaved by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    val undoStack = remember { mutableStateListOf<String>() }

    LaunchedEffect(loaded) {
        val data = loaded?.getOrNull() ?: return@LaunchedEffect
        text = data.text
        savedText = data.text
        usesCrlf = data.usesCrlf
        readOnly = externalOnly || data.tooLarge
    }

    val dirty = text != savedText

    val matches = remember(text, query) {
        if (query.isBlank()) {
            emptyList()
        } else {
            val found = mutableListOf<IntRange>()
            var from = 0
            while (from < text.length) {
                val idx = text.indexOf(query, from, ignoreCase = true)
                if (idx < 0) break
                found.add(idx until (idx + query.length))
                from = idx + query.length.coerceAtLeast(1)
            }
            found
        }
    }

    LaunchedEffect(matches.size) {
        if (activeMatch >= matches.size) activeMatch = 0
    }

    fun saveFile() {
        if (readOnly) return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val outText = if (usesCrlf) text.replace("\n", "\r\n") else text
                    val parent = file.parentFile ?: error("No parent")
                    val temp = File(parent, ".${file.name}.tmp-${System.nanoTime()}")
                    temp.writeText(outText, StandardCharsets.UTF_8)
                    check(temp.renameTo(file))
                }.isSuccess
            }
            if (ok) {
                savedText = text
                FileOps.notifyFileUpdated(file.absolutePath)
                Toast.makeText(
                    context,
                    localizedContext(context).getString(R.string.text_saved),
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                Toast.makeText(
                    context,
                    localizedContext(context).getString(R.string.text_save_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    fun handleBack() {
        when {
            searching -> {
                searching = false
                query = ""
            }
            dirty -> showUnsaved = true
            else -> onBack()
        }
    }

    BackHandler { handleBack() }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            if (searching) {
                TopAppBar(
                    navigationIcon = {
                        ToolbarButton(R.drawable.ic_close, stringResource(R.string.action_close)) {
                            searching = false
                            query = ""
                        }
                    },
                    title = {
                        OutlinedTextField(
                            value = query,
                            onValueChange = {
                                query = it
                                activeMatch = 0
                            },
                            placeholder = { Text(stringResource(R.string.text_search_placeholder)) },
                            textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    actions = {
                        if (matches.isNotEmpty()) {
                            Text(
                                "${activeMatch + 1}/${matches.size}",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (matches.isNotEmpty()) {
                                    activeMatch = (activeMatch - 1 + matches.size) % matches.size
                                }
                            },
                            enabled = matches.isNotEmpty(),
                        ) { Text(stringResource(R.string.action_previous)) }
                        TextButton(
                            onClick = {
                                if (matches.isNotEmpty()) {
                                    activeMatch = (activeMatch + 1) % matches.size
                                }
                            },
                            enabled = matches.isNotEmpty(),
                        ) { Text(stringResource(R.string.action_next)) }
                    },
                )
            } else {
                TopAppBar(
                    title = {
                        Text(
                            text = if (dirty) "$title *" else title,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = { BackButton(::handleBack) },
                    actions = {
                        ToolbarButton(R.drawable.ic_search, stringResource(R.string.action_search)) {
                            searching = true
                        }
                        if (editing && undoStack.isNotEmpty()) {
                            ToolbarButton(R.drawable.ic_undo, stringResource(R.string.text_undo)) {
                                text = undoStack.removeAt(undoStack.lastIndex)
                            }
                        }
                        if (editing && dirty) {
                            ToolbarButton(R.drawable.ic_save, stringResource(R.string.text_save)) {
                                saveFile()
                            }
                        }
                        if (!readOnly) {
                            ToolbarButton(
                                if (editing) R.drawable.ic_list else R.drawable.ic_edit,
                                stringResource(if (editing) R.string.text_view else R.string.text_edit),
                            ) { editing = !editing }
                        }
                        Box {
                            ToolbarButton(R.drawable.ic_action_more, stringResource(R.string.action_more)) {
                                moreOpen = true
                            }
                            DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.text_wrap)) },
                                    leadingIcon = {
                                        if (wrap) Icon(painterResource(R.drawable.ic_check), null)
                                    },
                                    onClick = {
                                        wrap = !wrap
                                        moreOpen = false
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.text_line_numbers)) },
                                    leadingIcon = {
                                        if (showLineNumbers) Icon(painterResource(R.drawable.ic_check), null)
                                    },
                                    onClick = {
                                        showLineNumbers = !showLineNumbers
                                        moreOpen = false
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.text_font_larger)) },
                                    onClick = {
                                        fontSizeSp = (fontSizeSp + 2).coerceAtMost(28)
                                        moreOpen = false
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.text_font_smaller)) },
                                    onClick = {
                                        fontSizeSp = (fontSizeSp - 2).coerceAtLeast(10)
                                        moreOpen = false
                                    },
                                )
                                if (!externalOnly) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.action_open_with_short)) },
                                        onClick = {
                                            moreOpen = false
                                            openFile(context, file.absolutePath, chooser = true)
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (externalOnly || loaded?.getOrNull()?.tooLarge == true) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        stringResource(
                            if (externalOnly) R.string.text_readonly_external
                            else R.string.text_readonly_large,
                        ),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            val result = loaded
            when {
                result == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                result.isFailure -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.text_cannot_open))
                }
                else -> {
                    val vScroll = rememberScrollState()
                    val hScroll = rememberScrollState()
                    val lineCount = remember(text) { text.count { it == '\n' } + 1 }
                    val extension = remember(title) { title.substringAfterLast('.', "") }
                    val textStyle = LocalTextStyle.current.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = fontSizeSp.sp,
                        lineHeight = (fontSizeSp + 6).sp,
                        textDirection = TextDirection.Content,
                    )
                    val contentModifier = if (wrap) {
                        Modifier.weight(1f)
                    } else {
                        Modifier.weight(1f).horizontalScroll(hScroll)
                    }
                    Row(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(vScroll)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        if (showLineNumbers) {
                            val gutter = remember(lineCount) {
                                (1..lineCount).joinToString("\n")
                            }
                            Text(
                                text = gutter,
                                style = textStyle.copy(
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textDirection = TextDirection.Ltr,
                                ),
                                modifier = Modifier
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .padding(horizontal = 8.dp),
                            )
                        }
                        if (editing && !readOnly) {
                            BasicTextField(
                                value = text,
                                onValueChange = { next ->
                                    if (undoStack.size > 40) undoStack.removeAt(0)
                                    undoStack.add(text)
                                    text = next
                                },
                                textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = contentModifier.padding(start = 8.dp),
                            )
                        } else {
                            val highlighted = remember(text, extension, dark, matches, activeMatch) {
                                highlightText(text, extension, dark, matches, activeMatch)
                            }
                            SelectionContainer(modifier = contentModifier.padding(start = 8.dp)) {
                                Text(text = highlighted, style = textStyle)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showUnsaved) {
        AlertDialog(
            onDismissRequest = { showUnsaved = false },
            title = { Text(stringResource(R.string.text_unsaved_title)) },
            text = { Text(stringResource(R.string.text_unsaved_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showUnsaved = false
                    saveFile()
                }) { Text(stringResource(R.string.text_save)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showUnsaved = false
                        onBack()
                    }) { Text(stringResource(R.string.text_discard)) }
                    TextButton(onClick = { showUnsaved = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            },
        )
    }
}
