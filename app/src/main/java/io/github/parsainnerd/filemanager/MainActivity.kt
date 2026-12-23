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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
    var deleting by remember { mutableStateOf<FileEntry?>(null) }

    Scaffold(
        bottomBar = { PasteBar(if (media == null) path else null) },
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        }
    ) { padding ->
        val result = loaded?.takeIf { it.key == key }?.result
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            val entries = result?.getOrNull()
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
                    state = scrolls.getOrPut(key) { LazyListState() },
                ) {
                    items(entries, key = { it.path }) { entry ->
                        EntryRow(
                            entry,
                            onClick = { if (entry.isDir) onOpenFolder(entry.path) },
                            onCopy = { FileOps.hold(entry, cut = false) },
                            onCut = { FileOps.hold(entry, cut = true) },
                            onRename = { renaming = entry },
                            onDelete = { deleting = entry },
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
    deleting?.let { entry ->
        DeleteDialog(entry, onDismiss = { deleting = null }) {
            deleting = null
            FileOps.delete(entry)
        }
    }
    OperationDialogs()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    entry: FileEntry,
    onClick: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val date = DateFormat.getDateFormat(context).format(Date(entry.modifiedUnixSeconds * 1000))
    val detail =
        if (entry.isDir) date
        else "${Formatter.formatShortFileSize(context, entry.sizeBytes.toLong())}, $date"
    Box {
        ListItem(
            modifier = Modifier.combinedClickable(
                onClick = onClick,
                onLongClick = { menuOpen = true },
            ),
            leadingContent = { Text(if (entry.isDir) "📁" else "📄") },
            headlineContent = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(detail) },
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            listOf(
                "Copy" to onCopy,
                "Cut" to onCut,
                "Rename" to onRename,
                "Delete" to onDelete,
            ).forEach { (label, action) ->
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
