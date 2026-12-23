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
                        Browser(Environment.getExternalStorageDirectory().absolutePath, resumes)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Browser(root: String, refresh: Int) {
    var path by rememberSaveable { mutableStateOf(root) }
    val scrolls = remember { HashMap<String, LazyListState>() }
    val loaded by produceState<Pair<String, Result<List<FileEntry>>>?>(
        null, path, refresh, FileOps.revision,
    ) {
        val target = path
        value = target to withContext(Dispatchers.IO) { runCatching { listDir(target) } }
    }
    val up = { path = path.substringBeforeLast('/') }
    BackHandler(enabled = path != root) { up() }

    var renaming by remember { mutableStateOf<FileEntry?>(null) }
    var deleting by remember { mutableStateOf<FileEntry?>(null) }

    Scaffold(
        bottomBar = { PasteBar(path) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (path == root) "Files" else path.substringAfterLast('/'),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (path != root) TextButton(onClick = up) { Text("Back") }
                },
            )
        }
    ) { padding ->
        val result = loaded?.takeIf { it.first == path }?.second
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            val entries = result?.getOrNull()
            when {
                result == null -> CircularProgressIndicator()
                entries == null -> Text(
                    result.exceptionOrNull()?.message ?: "Cannot open this folder",
                    Modifier.padding(32.dp),
                )
                entries.isEmpty() -> Text("This folder is empty")
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    state = scrolls.getOrPut(path) { LazyListState() },
                ) {
                    items(entries, key = { it.path }) { entry ->
                        EntryRow(
                            entry,
                            onClick = { if (entry.isDir) path = entry.path },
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
