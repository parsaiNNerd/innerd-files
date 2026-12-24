package io.github.parsainnerd.filemanager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.FileEntry
import io.github.parsainnerd.filemanager.core.listDir
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private var resumes by mutableIntStateOf(0)

    private val askLegacy =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            granted = hasAccess()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileOps.attach(applicationContext)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 ->
                    if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) {
                    if (granted) {
                        App(resumes)
                    } else {
                        Column(
                            Modifier.fillMaxSize().padding(32.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Allow file access to browse your files.")
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = ::requestAccess) { Text("Allow access") }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        granted = hasAccess()
        resumes++
    }

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"),
                )
            )
        } else {
            askLegacy.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                )
            )
        }
    }
}

/** Where the app is. STORAGE and DOWNLOADS are folders; the rest are lists. */
enum class Screen(val media: MediaList? = null) {
    HOME,
    STORAGE,
    DOWNLOADS,
    RECENT(MediaList.RECENT),
    IMAGES(MediaList.IMAGES),
    VIDEOS(MediaList.VIDEOS),
    AUDIO(MediaList.AUDIO),
    DOCUMENTS(MediaList.DOCUMENTS),
    APKS(MediaList.APKS),
    TRASH,
}

private fun rootOf(screen: Screen): String =
    if (screen == Screen.DOWNLOADS) {
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
    } else {
        Environment.getExternalStorageDirectory().absolutePath
    }

@Composable
private fun App(refresh: Int) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var path by rememberSaveable { mutableStateOf("") }
    val scrolls = remember { HashMap<String, LazyListState>() }

    if (screen == Screen.HOME) {
        HomeScreen(refresh) { target ->
            scrolls.clear()
            path = rootOf(target)
            screen = target
        }
    } else if (screen == Screen.TRASH) {
        BackHandler { screen = Screen.HOME }
        TrashScreen(refresh, onBack = { screen = Screen.HOME })
    } else {
        val inSubfolder = screen.media == null && path != rootOf(screen)
        fun back() {
            if (inSubfolder) {
                path = path.substringBeforeLast('/')
            } else {
                screen = Screen.HOME
            }
        }
        BackHandler { back() }
        Browser(
            screen = screen,
            path = path,
            refresh = refresh,
            scrolls = scrolls,
            onBack = { back() },
            onOpenFolder = { path = it },
        )
    }
}

/** A loaded list together with what it was loaded for. */
private data class Loaded(val key: String, val result: Result<List<FileEntry>>)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Browser(
    screen: Screen,
    path: String,
    refresh: Int,
    scrolls: HashMap<String, LazyListState>,
    onBack: () -> Unit,
    onOpenFolder: (String) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val media = screen.media
    val key = media?.name ?: path
    val loaded by produceState<Loaded?>(null, key, refresh, FileOps.revision) {
        value = Loaded(
            key,
            withContext(Dispatchers.IO) {
                runCatching { if (media != null) queryMedia(context, media) else listDir(path) }
            },
        )
    }
    val title = when {
        media != null -> media.title
        path != rootOf(screen) -> path.substringAfterLast('/')
        screen == Screen.DOWNLOADS -> "Downloads"
        else -> "Internal storage"
    }
    var renaming by remember { mutableStateOf<FileEntry?>(null) }
    var deleting by remember { mutableStateOf<List<FileEntry>?>(null) }
    var creating by remember { mutableStateOf(false) }
    val activity = LocalContext.current
    val result = loaded?.takeIf { it.key == key }?.result
    // The trash folder has its own screen, so it is not shown among folders.
    val entries = result?.getOrNull()?.filterNot { it.path == trashDir }
    val selection = FileOps.selection
    val chosen = entries.orEmpty().filter { selection?.contains(it.path) == true }
    val listState = scrolls.getOrPut(key) { LazyListState() }
    BackHandler(enabled = selection != null) { FileOps.selection = null }
    LaunchedEffect(entries, FileOps.reveal) {
        val index = entries?.indexOfFirst { it.path == FileOps.reveal } ?: -1
        if (index >= 0) {
            listState.scrollToItem(index)
            FileOps.reveal = null
        }
    }

    Scaffold(
        bottomBar = { PasteBar(if (media == null) path else null) },
        topBar = {
            if (selection != null) {
                SelectionBar(
                    count = chosen.size,
                    onSelectAll = {
                        FileOps.selection = entries.orEmpty().map { it.path }.toSet()
                    },
                    actions = listOf(
                        "Copy" to { FileOps.hold(chosen, cut = false) },
                        "Cut" to { FileOps.hold(chosen, cut = true) },
                        "Delete" to { deleting = chosen },
                    ),
                )
            } else {
                TopAppBar(
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                    actions = {
                        if (media == null) {
                            TextButton(onClick = { creating = true }) {
                                Text("+", style = MaterialTheme.typography.headlineSmall)
                            }
                        }
                    },
                )
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            when {
                result == null -> CircularProgressIndicator()
                entries == null -> Text(
                    result.exceptionOrNull()?.message ?: "Cannot open this list",
                    Modifier.padding(32.dp),
                )
                entries.isEmpty() ->
                    Text(if (media == null) "This folder is empty" else "No files found")
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                ) {
                    items(entries, key = { it.path }) { entry ->
                        val date = DateFormat.getDateFormat(activity)
                            .format(Date(entry.modifiedUnixSeconds * 1000))
                        val open = if (entry.isDir) {
                            emptyList<Pair<String, () -> Unit>>()
                        } else {
                            listOf<Pair<String, () -> Unit>>(
                                "Open" to { openFile(activity, entry.path) },
                                "Open with" to { openFile(activity, entry.path, chooser = true) },
                            )
                        }
                        ItemRow(
                            isDir = entry.isDir,
                            name = entry.name,
                            detail = if (entry.isDir) {
                                date
                            } else {
                                val size = entry.sizeBytes.toLong()
                                "${Formatter.formatShortFileSize(activity, size)}, $date"
                            },
                            selected = selection?.contains(entry.path),
                            menu = open + listOf<Pair<String, () -> Unit>>(
                                "Copy" to { FileOps.hold(listOf(entry), cut = false) },
                                "Cut" to { FileOps.hold(listOf(entry), cut = true) },
                                "Rename" to { renaming = entry },
                                "Delete" to { deleting = listOf(entry) },
                                "Select" to { FileOps.selection = setOf(entry.path) },
                            ),
                            onClick = {
                                when {
                                    selection != null -> FileOps.toggle(entry.path)
                                    entry.isDir -> onOpenFolder(entry.path)
                                    else -> openFile(activity, entry.path)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    renaming?.let { entry ->
        RenameDialog(entry, onDismiss = { renaming = null }) { newName ->
            renaming = null
            FileOps.rename(entry, newName)
        }
    }
    deleting?.let { items ->
        ConfirmDialog(
            "Move ${items.singleOrNull()?.name ?: "${items.size} items"} to trash?",
            "Move to trash",
            onDismiss = { deleting = null },
        ) { FileOps.trash(items) }
    }
    if (creating) {
        NewFolderDialog(onDismiss = { creating = false }) { name ->
            creating = false
            FileOps.newFolder(path, name)
        }
    }
    OperationDialogs()
}
