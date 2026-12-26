
package io.github.parsainnerd.filemanager



import android.Manifest

import android.content.Intent

import android.content.pm.PackageManager

import android.graphics.drawable.ColorDrawable

import android.net.Uri

import android.os.Build

import android.os.Bundle

import android.os.Environment

import android.provider.Settings

import androidx.activity.ComponentActivity

import androidx.activity.SystemBarStyle

import androidx.activity.compose.BackHandler

import androidx.activity.compose.setContent

import androidx.activity.enableEdgeToEdge

import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.foundation.isSystemInDarkTheme

import androidx.compose.foundation.layout.*

import androidx.compose.foundation.lazy.LazyListState

import androidx.compose.foundation.lazy.grid.LazyGridState

import androidx.compose.material3.*

import androidx.compose.runtime.*

import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.ui.Alignment

import androidx.compose.ui.Modifier

import androidx.compose.ui.graphics.toArgb

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.text.style.TextOverflow

import androidx.compose.ui.unit.dp

import io.github.parsainnerd.filemanager.core.FileEntry

import io.github.parsainnerd.filemanager.core.ListListener

import io.github.parsainnerd.filemanager.core.SortOrder

import io.github.parsainnerd.filemanager.core.listDirChunked

import io.github.parsainnerd.filemanager.core.listDirSorted

import kotlinx.coroutines.CompletableDeferred

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.async

import kotlinx.coroutines.coroutineScope

import kotlinx.coroutines.withContext



class MainActivity : ComponentActivity() {

    private var granted by mutableStateOf(false)

    private var resumes by mutableIntStateOf(0)



    private val askLegacy =

        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {

            granted = hasAccess()

        }



    // If denied, operations still run and show their progress in the app.

    private val askNotifications =

        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}



    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        FileOps.attach(applicationContext)

        Prefs.attach(applicationContext)

        enableEdgeToEdge()

        setContent {

            val dark = when (Prefs.theme) {

                ThemeMode.SYSTEM -> isSystemInDarkTheme()

                ThemeMode.LIGHT -> false

                ThemeMode.DARK -> true

            }

            val colors = appColors(dark)

            val barDark = dark || ViewerState.media != null

            // Status and navigation bar icons follow the app (or dark media viewer), not the phone.

            LaunchedEffect(barDark, colors.background) {

                enableEdgeToEdge(

                    statusBarStyle = SystemBarStyle.auto(

                        android.graphics.Color.TRANSPARENT,

                        android.graphics.Color.TRANSPARENT,

                    ) { barDark },

                    navigationBarStyle = SystemBarStyle.auto(

                        android.graphics.Color.argb(0xe6, 0xff, 0xff, 0xff),

                        android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b),

                    ) { barDark },

                )

                window.setBackgroundDrawable(ColorDrawable(colors.background.toArgb()))

            }

            MaterialTheme(colorScheme = colors) {

                Surface(Modifier.fillMaxSize()) {

                    if (granted) {

                        App(resumes)

                        // Once per start; rotating does not repeat it.

                        var checkedTrash by rememberSaveable { mutableStateOf(false) }

                        LaunchedEffect(Unit) {

                            if (!checkedTrash) {

                                checkedTrash = true

                                FileOps.deleteExpired(Prefs.trashDays)

                            }

                        }

                        // Here, so it shows on every screen.

                        OperationDialogs()

                        val long = FileOps.operation?.token != null

                        LaunchedEffect(long) {

                            if (long \&\& Build.VERSION.SDK\_INT >= 33 \&\&

                                checkSelfPermission(Manifest.permission.POST\_NOTIFICATIONS) !=

                                PackageManager.PERMISSION\_GRANTED

                            ) {

                                askNotifications.launch(Manifest.permission.POST\_NOTIFICATIONS)

                            }

                        }

                    } else {

                        Column(

                            Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),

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

        if (Build.VERSION.SDK\_INT >= 30) {

            Environment.isExternalStorageManager()

        } else {

            checkSelfPermission(Manifest.permission.READ\_EXTERNAL\_STORAGE) ==

                PackageManager.PERMISSION\_GRANTED

        }



    private fun requestAccess() {

        if (Build.VERSION.SDK\_INT >= 30) {

            startActivity(

                Intent(

                    Settings.ACTION\_MANAGE\_APP\_ALL\_FILES\_ACCESS\_PERMISSION,

                    Uri.parse("package:$packageName"),

                )

            )

        } else {

            askLegacy.launch(

                arrayOf(

                    Manifest.permission.READ\_EXTERNAL\_STORAGE,

                    Manifest.permission.WRITE\_EXTERNAL\_STORAGE,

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

    SETTINGS,

}



private fun rootOf(screen: Screen): String =

    if (screen == Screen.DOWNLOADS) {

        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY\_DOWNLOADS).absolutePath

    } else {

        Environment.getExternalStorageDirectory().absolutePath

    }



@Composable

private fun App(refresh: Int) {

    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }

    var path by rememberSaveable { mutableStateOf("") }

    val scrolls = remember { HashMap<String, LazyListState>() }

    val grids = remember { HashMap<String, LazyGridState>() }



    // Search lies on top of the screen it was opened from.

    var searching by rememberSaveable { mutableStateOf(false) }

    var query by rememberSaveable { mutableStateOf("") }

    var searchFolder by rememberSaveable { mutableStateOf<String?>(null) }

    var allStorage by rememberSaveable { mutableStateOf(true) }

    // A folder opened from the results: back from it returns to them.

    var resultFolder by rememberSaveable { mutableStateOf<String?>(null) }

    var originScreen by rememberSaveable { mutableStateOf(Screen.HOME) }

    var originPath by rememberSaveable { mutableStateOf("") }

    var searchScroll by remember { mutableStateOf(LazyListState()) }



    fun openSearch(folder: String?) {

        originScreen = screen

        originPath = path

        searchFolder = folder

        allStorage = folder == null

        query = ""

        resultFolder = null

        searchScroll = LazyListState()

        searching = true

    }



    fun closeSearch() {

        searching = false

        screen = originScreen

        path = originPath

        resultFolder = null

    }



    Box(Modifier.fillMaxSize()) {

        if (searching) {

            BackHandler { closeSearch() }

            SearchScreen(

                folder = searchFolder,

                query = query,

                onQuery = {

                    query = it

                    searchScroll = LazyListState()

                    FileOps.selection = null

                },

                allStorage = allStorage,

                onScope = {

                    allStorage = it

                    searchScroll = LazyListState()

                    FileOps.selection = null

                },

                listState = searchScroll,

                refresh = refresh,

                onBack = { closeSearch() },

                onOpenFolder = {

                    resultFolder = it

                    path = it

                    screen = Screen.STORAGE

                    searching = false

                },

            )

        } else if (screen == Screen.HOME) {

            HomeScreen(refresh, onSearch = { openSearch(null) }) { target ->

                scrolls.clear()

                grids.clear()

                resultFolder = null

                path = rootOf(target)

                screen = target

            }

        } else if (screen == Screen.SETTINGS) {

            BackHandler { screen = Screen.HOME }

            SettingsScreen(onBack = { screen = Screen.HOME })

        } else if (screen == Screen.TRASH) {

            BackHandler { screen = Screen.HOME }

            TrashScreen(refresh, onBack = { screen = Screen.HOME })

        } else {

            val inSubfolder = screen.media == null \&\& path != rootOf(screen)

            fun back() {

                if (screen.media == null \&\& path == resultFolder) {

                    resultFolder = null

                    searching = true

                } else if (inSubfolder) {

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

                grids = grids,

                onBack = { back() },

                onOpenFolder = { path = it },

                onSearch = { openSearch(path) },

            )

        }



        // Built-in viewers sit above the list so scroll position and background refresh stay intact.

        ViewerState.media?.let { session ->

            MediaViewerOverlay(session) { ViewerState.closeMedia() }

        }

        ViewerState.text?.let { session ->

            TextViewerOverlay(session) { ViewerState.closeText() }

        }

    }

}



/** A loaded list together with what it was loaded for. */

private data class Loaded(

    val key: String,

    val sort: SortOrder,

    val result: Result<List<FileEntry>>,

    /** Only the first items; the rest are still being read. */

    val partial: Boolean = false,

)



@OptIn(ExperimentalMaterial3Api::class)

@Composable

private fun Browser(

    screen: Screen,

    path: String,

    refresh: Int,

    scrolls: HashMap<String, LazyListState>,

    grids: HashMap<String, LazyGridState>,

    onBack: () -> Unit,

    onOpenFolder: (String) -> Unit,

    onSearch: () -> Unit,

) {

    val context = LocalContext.current.applicationContext

    val media = screen.media

    val key = media?.name ?: path

    val sort = Prefs.sort ?: if (media == null) BY\_NAME else NEWEST\_FIRST

    val showHidden = Prefs.showHidden

    // Categories show their last result at once, then reload.

    val cacheName = media?.name

        ?: Screen.DOWNLOADS.name.takeIf { screen == Screen.DOWNLOADS \&\& path == rootOf(screen) }

    // Media lists never hold hidden files, whatever the setting.

    val cacheHidden = media == null \&\& showHidden



    /** A cached list in the order in use; null if it cannot be put in it. */

    fun usable(saved: ListCache.Saved?): Loaded? {

        if (saved == null) return null

        val list = when {

            saved.sort == sort -> saved.entries

            media != null -> saved.entries.sortedWith(comparator(sort))

            else -> return null

        }

        return Loaded(key, sort, Result.success(list))

    }



    /** Early items must not pull a list that is scrolled down back to the top. */

    fun atTop(): Boolean {

        val list = scrolls\["$key|$sort"]

        val cells = grids\["$key|$sort"]

        return (list == null ||

            list.firstVisibleItemIndex == 0 \&\& list.firstVisibleItemScrollOffset == 0) \&\&

            (cells == null ||

                cells.firstVisibleItemIndex == 0 \&\& cells.firstVisibleItemScrollOffset == 0)

    }



    val first = remember { cacheName?.let { usable(ListCache.recall(it, cacheHidden)) } }

    val loaded by produceState(first, key, sort, showHidden, refresh, FileOps.revision) {

        if (cacheName != null \&\& value?.key != key) {

            val saved = withContext(Dispatchers.IO) {

                usable(ListCache.read(context, cacheName, cacheHidden))

            }

            saved?.let { value = it }

        }

        // Early items only when this list is not on screen yet. A reload keeps

        // the complete list, and a selection is never cut down to a part.

        val wantFirst = (value?.key != key || value?.sort != sort) \&\&

            FileOps.selection == null \&\& atTop()

        val result = coroutineScope {

            val early = CompletableDeferred<List<FileEntry>?>()

            val work = async(Dispatchers.IO) {

                val report: ((List<FileEntry>) -> Unit)? =

                    if (wantFirst) { items -> early.complete(items) } else null

                val loadedList = runCatching {

                    val list = when {

                        media != null -> queryMedia(context, media, sort, report)

                        report == null -> listDirSorted(path, sort, showHidden)

                        else -> listDirChunked(

                            path, sort, showHidden, FIRST\_CHUNK.toUInt(),

                            object : ListListener {

                                override fun onFirst(entries: List<FileEntry>) = report(entries)

                            },

                        )

                    }

                    if (cacheName != null) {

                        ListCache.store(

                            context, cacheName, cacheHidden, ListCache.Saved(sort, list),

                        )

                    }

                    list

                }

                // Nothing early for a small list or an error.

                early.complete(null)

                loadedList

            }

            // Shown from here, not from the reading thread, so that a list the

            // user has already left can never appear.

            val head = early.await()

            if (head != null \&\& !work.isCompleted) {

                value = Loaded(key, sort, Result.success(head), partial = true)

            }

            work.await()

        }

        val fresh = Loaded(key, sort, result)

        if (cacheName != null \&\& value != fresh) {

            // Someone at the top should see new files, not stay below them.

            scrolls\["$key|$sort"]?.let {

                if (it.firstVisibleItemIndex == 0 \&\& it.firstVisibleItemScrollOffset == 0) {

                    it.requestScrollToItem(0)

                }

            }

            grids\["$key|$sort"]?.let {

                if (it.firstVisibleItemIndex == 0 \&\& it.firstVisibleItemScrollOffset == 0) {

                    it.requestScrollToItem(0)

                }

            }

        }

        value = fresh

    }

    val title = when {

        media != null -> media.title

        path != rootOf(screen) -> path.substringAfterLast('/')

        screen == Screen.DOWNLOADS -> "Downloads"

        else -> "Internal storage"

    }

    val actions = remember { FileActions() }

    var creating by remember { mutableStateOf(false) }

    val current = loaded?.takeIf { it.key == key }

    val result = current?.result

    val entries = result?.getOrNull()

    val partial = current?.partial == true

    val selection = FileOps.selection

    val canUseGrid = screen == Screen.IMAGES || screen == Screen.VIDEOS || screen == Screen.AUDIO

    val grid = canUseGrid \&\& screen.name in Prefs.grids

    // A new order starts at the top again.

    val scrollKey = "$key|${current?.sort}"

    val listState = scrolls.getOrPut(scrollKey) { LazyListState() }

    val gridState = grids.getOrPut(scrollKey) { LazyGridState() }

    BackHandler(enabled = selection != null) { FileOps.selection = null }

    LaunchedEffect(entries, FileOps.reveal) {

        val index = entries?.indexOfFirst { it.path == FileOps.reveal } ?: -1

        if (index >= 0) {

            listState.scrollToItem(index)

            FileOps.reveal = null

        }

    }



    Scaffold(

        contentWindowInsets = WindowInsets.safeDrawing,

        bottomBar = {

            BottomBars {

                PasteBar(if (media == null) path else null)

                FileActionBar(entries.orEmpty(), actions)

            }

        },

        topBar = {

            if (selection != null) {

                val all = entries.orEmpty()

                SelectionBar(

                    count = all.count { FileOps.selection?.contains(it.path) == true },

                    onSelectAll = { FileOps.selection = all.map { it.path }.toSet() },

                    // "All" has to mean the whole list.

                    canSelectAll = !partial,

                )

            } else {

                TopAppBar(

                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },

                    navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },

                    actions = {

                        if (media == null) {

                            ToolbarButton(R.drawable.ic\_search, "Search", onSearch)

                        }

                        if (canUseGrid) {

                            ToolbarButton(

                                if (grid) R.drawable.ic\_list else R.drawable.ic\_grid,

                                if (grid) "Show as list" else "Show as grid",

                            ) { Prefs.toggleGrid(screen.name) }

                        }

                        SortButton(sort, hiddenToggle = media == null)

                        if (media == null) {

                            ToolbarButton(R.drawable.ic\_add, "New folder") { creating = true }

                        }

                    },

                )

            }

        }

    ) { padding ->

        Box(

            Modifier.fillMaxSize().padding(padding.exceptBottom()),

            contentAlignment = Alignment.Center,

        ) {

            when {

                result == null -> CircularProgressIndicator()

                entries == null -> Text(

                    result.exceptionOrNull()?.message ?: "Cannot open this list",

                    Modifier.padding(32.dp),

                )

                entries.isEmpty() ->

                    Text(if (media == null) "This folder is empty" else "No files found")

                else -> FileItems(

                    entries = entries,

                    grid = grid,

                    listState = listState,

                    gridState = gridState,

                    showFolder = false,

                    actions = actions,

                    onOpenFolder = onOpenFolder,

                    bottomPadding = padding.calculateBottomPadding(),

                )

            }

            if (partial) {

                LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))

            }

        }

    }



    FileActionDialogs(actions)

    if (creating) {

        NewFolderDialog(onDismiss = { creating = false }) { name ->

            creating = false

            FileOps.newFolder(path, name)

        }

    }

}

