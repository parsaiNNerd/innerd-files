package io.github.parsainnerd.filemanager

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.ArchiveEntry
import io.github.parsainnerd.filemanager.core.CancelToken
import io.github.parsainnerd.filemanager.core.FileException
import io.github.parsainnerd.filemanager.core.Progress
import io.github.parsainnerd.filemanager.core.ProgressListener
import io.github.parsainnerd.filemanager.core.extractArchiveEntry
import io.github.parsainnerd.filemanager.core.extractArchiveJob
import io.github.parsainnerd.filemanager.core.listArchive
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ArchiveViewerActivity : ComponentActivity() {
    private var archiveFile: File? = null
    private var displayName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileOps.attach(applicationContext)
        Prefs.attach(applicationContext)
        enableEdgeToEdge()
        resolveArchive()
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
                        val file = archiveFile
                        if (file == null || !file.isFile) {
                            Column(
                                Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(stringResource(R.string.archive_cannot_open))
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = { finish() }) {
                                    Text(stringResource(R.string.action_back))
                                }
                            }
                        } else {
                            ArchiveBrowserScreen(
                                file = file,
                                title = displayName.ifBlank { file.name },
                                onBack = { finish() },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun resolveArchive() {
        intent.getStringExtra(EXTRA_PATH)?.let { path ->
            val f = File(path)
            archiveFile = f
            displayName = f.name
            return
        }
        val uri: Uri = intent.data ?: return
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            archiveFile = f
            displayName = f.name
            return
        }
        runCatching {
            var name = "archive.zip"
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
            archiveFile = dest
            displayName = name
        }
    }

    companion object {
        const val EXTRA_PATH = "path"
    }
}

private data class DisplayArchiveItem(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val encrypted: Boolean,
)

private fun childrenOf(all: List<ArchiveEntry>, currentDir: String): List<DisplayArchiveItem> {
    val prefix = if (currentDir.isEmpty()) "" else "$currentDir/"
    val seen = LinkedHashMap<String, DisplayArchiveItem>()
    for (entry in all) {
        if (prefix.isNotEmpty() && !entry.path.startsWith(prefix)) continue
        val rel = entry.path.removePrefix(prefix)
        if (rel.isEmpty()) continue
        val slash = rel.indexOf('/')
        if (slash >= 0) {
            val folderName = rel.substring(0, slash)
            val folderPath = if (prefix.isEmpty()) folderName else "$prefix$folderName"
            seen.putIfAbsent(
                folderName,
                DisplayArchiveItem(folderName, folderPath, true, 0L, entry.encrypted),
            )
        } else {
            seen[rel] = DisplayArchiveItem(
                rel,
                entry.path,
                entry.isDir,
                entry.sizeBytes.toLong(),
                entry.encrypted,
            )
        }
    }
    return seen.values.sortedWith(compareBy<DisplayArchiveItem> { !it.isDir }.thenBy { it.name.lowercase() })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveBrowserScreen(
    file: File,
    title: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sessionPassword by remember(file.absolutePath) { mutableStateOf<String?>(null) }
    var askPassword by remember { mutableStateOf(false) }
    var wrongPassword by remember { mutableStateOf(false) }
    var currentDir by remember { mutableStateOf("") }
    var reloadKey by remember { mutableIntStateOf(0) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var activeToken by remember { mutableStateOf<CancelToken?>(null) }
    var progressPercent by remember { mutableStateOf<Int?>(null) }
    var moreOpen by remember { mutableStateOf(false) }
    val grid = Prefs.isGrid("ARCHIVE")
    var itemMenu by remember { mutableStateOf<DisplayArchiveItem?>(null) }

    val loaded by produceState<Result<List<ArchiveEntry>>?>(null, file.absolutePath, sessionPassword, reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching { listArchive(file.absolutePath, sessionPassword) }
        }
    }

    LaunchedEffect(loaded) {
        val err = loaded?.exceptionOrNull() ?: return@LaunchedEffect
        when (err) {
            is FileException.PasswordRequired -> {
                wrongPassword = false
                askPassword = true
            }
            is FileException.WrongPassword -> {
                wrongPassword = true
                askPassword = true
            }
            else -> {}
        }
    }

    fun handleBack() {
        if (currentDir.isNotEmpty()) {
            currentDir = if ('/' in currentDir) currentDir.substringBeforeLast('/') else ""
        } else {
            onBack()
        }
    }

    BackHandler { handleBack() }

    fun runExtractAll(toFolder: Boolean) {
        val token = CancelToken()
        activeToken = token
        progressPercent = null
        busyMessage = localizedContext(context).getString(R.string.op_extracting)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    extractArchiveJob(
                        file.absolutePath,
                        toFolder,
                        sessionPassword,
                        token,
                        object : ProgressListener {
                            override fun onProgress(progress: Progress) {
                                progressPercent = progress.percent()
                            }
                        },
                    )
                }
            }
            busyMessage = null
            activeToken = null
            token.close()
            res.fold(
                onSuccess = { report ->
                    if (report.cancelled) {
                        Toast.makeText(context, localizedContext(context).getString(R.string.op_cancelled_short), Toast.LENGTH_SHORT).show()
                    } else {
                        report.changed.firstOrNull()?.let { FileOps.notifyFileUpdated(it) }
                        Toast.makeText(context, localizedContext(context).getString(R.string.archive_extracted), Toast.LENGTH_SHORT).show()
                    }
                },
                onFailure = { e ->
                    if (e is FileException.PasswordRequired || e is FileException.WrongPassword) {
                        wrongPassword = e is FileException.WrongPassword
                        askPassword = true
                    } else {
                        Toast.makeText(context, e.message ?: localizedContext(context).getString(R.string.archive_cannot_open), Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
    }

    fun runExtractEntry(item: DisplayArchiveItem, preview: Boolean) {
        val targetDir = if (preview) {
            File(context.cacheDir, "archive_preview/${System.nanoTime()}").absolutePath
        } else {
            file.parentFile?.absolutePath ?: return
        }
        val token = CancelToken()
        activeToken = token
        progressPercent = null
        busyMessage = localizedContext(context).getString(R.string.op_extracting)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    extractArchiveEntry(
                        file.absolutePath,
                        item.fullPath,
                        targetDir,
                        sessionPassword,
                        token,
                        object : ProgressListener {
                            override fun onProgress(progress: Progress) {
                                progressPercent = progress.percent()
                            }
                        },
                    )
                }
            }
            busyMessage = null
            activeToken = null
            token.close()
            res.fold(
                onSuccess = { outPath ->
                    if (preview) {
                        openFile(context, outPath)
                    } else {
                        FileOps.notifyFileUpdated(outPath)
                        Toast.makeText(context, localizedContext(context).getString(R.string.archive_extracted), Toast.LENGTH_SHORT).show()
                    }
                },
                onFailure = { e ->
                    if (e is FileException.PasswordRequired || e is FileException.WrongPassword) {
                        wrongPassword = e is FileException.WrongPassword
                        askPassword = true
                    } else {
                        Toast.makeText(context, e.message ?: localizedContext(context).getString(R.string.archive_cannot_open), Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
    }

    val allEntries = loaded?.getOrNull().orEmpty()
    val shown = remember(allEntries, currentDir) { childrenOf(allEntries, currentDir) }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (currentDir.isEmpty()) title else currentDir.substringAfterLast('/'),
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (currentDir.isNotEmpty()) {
                            Text(
                                text = currentDir,
                                style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = { BackButton(::handleBack) },
                actions = {
                    ToolbarButton(
                        if (grid) R.drawable.ic_list else R.drawable.ic_grid,
                        stringResource(if (grid) R.string.action_show_as_list else R.string.action_show_as_grid),
                    ) { Prefs.toggleGrid("ARCHIVE") }
                    Box {
                        ToolbarButton(R.drawable.ic_action_more, stringResource(R.string.action_more)) {
                            moreOpen = true
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_extract_here)) },
                                onClick = {
                                    moreOpen = false
                                    runExtractAll(toFolder = false)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_extract_to_folder)) },
                                onClick = {
                                    moreOpen = false
                                    runExtractAll(toFolder = true)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_open_with_short)) },
                                onClick = {
                                    moreOpen = false
                                    openFile(context, file.absolutePath, chooser = true)
                                },
                            )
                        }
                    }
                },
            )
        },
        bottomBar = { BottomBars {} },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding.exceptBottom()),
            contentAlignment = Alignment.Center,
        ) {
            val result = loaded
            when {
                result == null -> CircularProgressIndicator()
                result.isFailure -> {
                    val err = result.exceptionOrNull()
                    Column(
                        Modifier.padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            err?.message ?: stringResource(R.string.archive_cannot_open),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { openFile(context, file.absolutePath, chooser = true) }) {
                            Text(stringResource(R.string.action_open_with_short))
                        }
                    }
                }
                shown.isEmpty() -> Text(stringResource(R.string.folder_empty))
                else if (grid) LazyVerticalGrid(
                    columns = GridCells.Adaptive(112.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 8.dp, top = 8.dp, end = 8.dp,
                        bottom = padding.calculateBottomPadding() + 8.dp,
                    ),
                ) {
                    items(shown, key = { it.fullPath }) { item ->
                        Box {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (item.isDir) currentDir = item.fullPath else itemMenu = item
                                    }
                                    .padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                FileIcon(item.name, item.isDir, Modifier.size(56.dp))
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    item.name,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        textDirection = TextDirection.Content,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!item.isDir) {
                                    Text(
                                        Formatter.formatShortFileSize(context, item.sizeBytes),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = itemMenu?.fullPath == item.fullPath,
                                onDismissRequest = { itemMenu = null },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.action_open)) },
                                    onClick = {
                                        itemMenu = null
                                        runExtractEntry(item, preview = true)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.archive_extract_one)) },
                                    onClick = {
                                        itemMenu = null
                                        runExtractEntry(item, preview = false)
                                    },
                                )
                            }
                        }
                    }
                }
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = padding.calculateBottomPadding()),
                ) {
                    items(shown, key = { it.fullPath }) { item ->
                        Box {
                            ListItem(
                                modifier = Modifier.clickable {
                                    if (item.isDir) {
                                        currentDir = item.fullPath
                                    } else {
                                        itemMenu = item
                                    }
                                },
                                leadingContent = {
                                    FileIcon(item.name, item.isDir, Modifier.size(40.dp))
                                },
                                headlineContent = {
                                    Text(
                                        item.name,
                                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    if (!item.isDir) {
                                        Text(Formatter.formatShortFileSize(context, item.sizeBytes))
                                    }
                                },
                                trailingContent = {
                                    if (item.isDir) {
                                        TextButton(onClick = { runExtractEntry(item, preview = false) }) {
                                            Text(stringResource(R.string.archive_extract_one))
                                        }
                                    }
                                },
                            )
                            DropdownMenu(
                                expanded = itemMenu?.fullPath == item.fullPath,
                                onDismissRequest = { itemMenu = null },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.action_open)) },
                                    onClick = {
                                        itemMenu = null
                                        runExtractEntry(item, preview = true)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.archive_extract_one)) },
                                    onClick = {
                                        itemMenu = null
                                        runExtractEntry(item, preview = false)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (askPassword) {
        var pw by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askPassword = false },
            title = { Text(stringResource(R.string.pdf_password_title)) },
            text = {
                OutlinedTextField(
                    value = pw,
                    onValueChange = { pw = it },
                    singleLine = true,
                    isError = wrongPassword,
                    supportingText = {
                        if (wrongPassword) Text(stringResource(R.string.pdf_wrong_password))
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        sessionPassword = pw
                        askPassword = false
                        wrongPassword = false
                        reloadKey++
                    },
                    enabled = pw.isNotEmpty(),
                ) { Text(stringResource(R.string.action_open)) }
            },
            dismissButton = {
                TextButton(onClick = { askPassword = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    busyMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(msg) },
            text = {
                if (progressPercent == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        LinearProgressIndicator(
                            progress = { (progressPercent ?: 0) / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("${progressPercent}%")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { activeToken?.cancel() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}
