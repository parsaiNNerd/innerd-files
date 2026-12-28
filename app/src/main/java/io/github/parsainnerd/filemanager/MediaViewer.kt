package io.github.parsainnerd.filemanager

import android.content.Intent

import android.app.WallpaperManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import android.util.LruCache
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.parsainnerd.filemanager.core.FileEntry
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MediaViewerActivity : ComponentActivity() {
    private var entries by mutableStateOf<List<FileEntry>>(emptyList())
    private var startIndex by mutableIntStateOf(0)
    private var kind by mutableStateOf(MediaKind.IMAGE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileOps.attach(applicationContext)
        Prefs.attach(applicationContext)
        enableEdgeToEdge()
        val restored = savedInstanceState != null ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!showNowPlaying(intent)) {
            resolveInputs()
            if (kind == MediaKind.AUDIO && entries.isNotEmpty()) openMusic(restored)
        }
        setContent {
            val dark = when (Prefs.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                val style = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            ProvideAppLocale {
                MaterialTheme(colorScheme = appColors(true)) {
                    Surface(Modifier.fillMaxSize(), color = Color.Black) {
                        if (entries.isEmpty()) {
                            EmptyMediaScreen { finish() }
                        } else {
                            when (kind) {
                                MediaKind.IMAGE -> ImageViewerScreen(
                                    items = entries,
                                    initialIndex = startIndex,
                                    onBack = { finish() },
                                    onDelete = { entry ->
                                        FileOps.trash(listOf(entry)) {
                                            val remaining = ViewerSession.removePath(entry.path)
                                            entries = remaining
                                            if (remaining.isEmpty()) finish()
                                        }
                                    },
                                )
                                MediaKind.VIDEO -> VideoPlayerScreen(
                                    entry = entries[startIndex.coerceIn(0, entries.lastIndex)],
                                    onBack = { finish() },
                                    onDelete = { entry ->
                                        FileOps.trash(listOf(entry)) { finish() }
                                    },
                                    onToggleFullscreen = { enter ->
                                        requestedOrientation = if (enter) {
                                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                        } else {
                                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                        }
                                    },
                                )
                                MediaKind.AUDIO -> MusicPlayerScreen(
                                    items = MusicState.playlist.ifEmpty { entries },
                                    onBack = { finish() },
                                    onDelete = { entry -> deleteTrack(entry) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun deleteTrack(entry: FileEntry) {
        val wasPlaying = MusicState.isPlaying
        MediaService.sendAction(this, MediaService.ACTION_STOP)
        FileOps.trash(listOf(entry)) {
            val at = MusicState.playlist.indexOfFirst { it.path == entry.path }
            val remaining = MusicState.playlist.filterNot { it.path == entry.path }
            ViewerSession.removePath(entry.path)
            MusicState.playlist = remaining
            entries = remaining
            if (remaining.isEmpty()) {
                finish()
            } else {
                MusicState.index = at.coerceIn(0, remaining.lastIndex)
                MusicState.title = ""
                MusicState.artist = ""
                MusicState.art = null
                if (wasPlaying) MediaService.playAt(this, MusicState.index)
            }
        }
    }

    /** A tap on the music notification while a viewer is already on top. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (showNowPlaying(intent)) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** Shows the player as it is, without touching playback. */
    private fun showNowPlaying(source: Intent): Boolean {
        if (!source.getBooleanExtra(EXTRA_NOW_PLAYING, false)) return false
        if (MusicState.playlist.isEmpty()) {
            finish()
            return true
        }
        kind = MediaKind.AUDIO
        entries = MusicState.playlist
        startIndex = MusicState.index
        return true
    }

    /** Starts the chosen track once. A recreated screen never starts playback. */
    private fun openMusic(restored: Boolean) {
        if (restored && MusicState.playlist.isNotEmpty()) {
            entries = MusicState.playlist
            return
        }
        val index = startIndex.coerceIn(0, entries.lastIndex)
        val alreadyLoaded = MusicState.active && MusicState.current?.path == entries[index].path
        MusicState.playlist = entries
        MusicState.index = index
        if (!restored && !alreadyLoaded) MediaService.playAt(this, index)
    }

    private fun resolveInputs() {
        val extraKind = intent.getStringExtra(EXTRA_KIND)
            ?.let { runCatching { MediaKind.valueOf(it) }.getOrNull() }
        val extraPath = intent.getStringExtra(EXTRA_PATH)
        if (extraPath != null && ViewerSession.entries.isNotEmpty() &&
            ViewerSession.entries.any { it.path == extraPath }
        ) {
            kind = extraKind ?: ViewerSession.kind
            entries = ViewerSession.entries
            startIndex = ViewerSession.entries.indexOfFirst { it.path == extraPath }.coerceAtLeast(0)
            return
        }
        val uri = intent.data
        if (extraPath != null) {
            val file = File(extraPath)
            if (file.isFile) {
                entries = listOf(entryFromFile(file))
                startIndex = 0
                kind = extraKind ?: detectKind(file.name, intent.type)
            }
            return
        }
        if (uri != null) {
            val file = if (uri.scheme == "file") File(uri.path.orEmpty()) else copyFromUri(uri)
            if (file != null && file.isFile) {
                entries = listOf(entryFromFile(file))
                startIndex = 0
                kind = extraKind ?: detectKind(file.name, contentResolver.getType(uri) ?: intent.type)
            }
        }
    }

    private fun detectKind(name: String, mime: String?): MediaKind = when {
        mime?.startsWith("video/") == true || isVideoFile(name) -> MediaKind.VIDEO
        mime?.startsWith("audio/") == true || isAudioFile(name) -> MediaKind.AUDIO
        else -> MediaKind.IMAGE
    }

    private fun copyFromUri(uri: Uri): File? = runCatching {
        var name = "media"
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
        dest
    }.getOrNull()

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_KIND = "kind"
        const val EXTRA_NOW_PLAYING = "now_playing"
    }
}

@Composable
private fun EmptyMediaScreen(onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.media_no_items), color = Color.White)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onBack) { Text(stringResource(R.string.action_back)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImageViewerScreen(
    items: List<FileEntry>,
    initialIndex: Int,
    onBack: () -> Unit,
    onDelete: (FileEntry) -> Unit,
) {
    val context = LocalContext.current
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)),
        pageCount = { items.size },
    )
    var showControls by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var detailsEntry by remember { mutableStateOf<FileEntry?>(null) }
    var deleteEntry by remember { mutableStateOf<FileEntry?>(null) }
    var wallpaperEntry by remember { mutableStateOf<FileEntry?>(null) }
    var moreOpen by remember { mutableStateOf(false) }

    LaunchedEffect(showControls, moreOpen) {
        if (showControls && !moreOpen) {
            delay(4000)
            showControls = false
        }
    }

    val current = items.getOrNull(pagerState.currentPage) ?: items.first()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val entry = items[page]
            ZoomableImagePage(
                entry = entry,
                onTap = { showControls = !showControls },
                onZoomChanged = { if (page == pagerState.currentPage) zoomed = it },
            )
        }

        AnimatedVisibility(
            visible = showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black.copy(alpha = 0.65f),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White,
                ),
                title = {
                    Column {
                        Text(
                            text = current.name,
                            style = MaterialTheme.typography.titleMedium.copy(
                                textDirection = TextDirection.Content,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (items.size > 1) {
                            Text(
                                text = stringResource(
                                    R.string.media_counter,
                                    pagerState.currentPage + 1,
                                    items.size,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.8f),
                            )
                        }
                    }
                },
                navigationIcon = { BackButton(onBack) },
                actions = {
                    ToolbarButton(R.drawable.ic_action_share, stringResource(R.string.action_share)) {
                        shareFiles(context, listOf(current.path))
                    }
                    ToolbarButton(R.drawable.ic_action_delete, stringResource(R.string.action_delete)) {
                        deleteEntry = current
                    }
                    Box {
                        ToolbarButton(R.drawable.ic_action_more, stringResource(R.string.action_more)) {
                            moreOpen = true
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_details)) },
                                onClick = {
                                    moreOpen = false
                                    detailsEntry = current
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.media_set_wallpaper)) },
                                onClick = {
                                    moreOpen = false
                                    wallpaperEntry = current
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_open_with_short)) },
                                onClick = {
                                    moreOpen = false
                                    openFile(context, current.path, chooser = true)
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    detailsEntry?.let { DetailsDialog(it) { detailsEntry = null } }
    deleteEntry?.let { entry ->
        ConfirmDialog(
            message = stringResource(R.string.dialog_move_to_trash, entry.name),
            action = stringResource(R.string.dialog_move_to_trash_action),
            onDismiss = { deleteEntry = null },
        ) { onDelete(entry) }
    }
    wallpaperEntry?.let { entry ->
        WallpaperDialog(entry) { wallpaperEntry = null }
    }
}

private val imageViewerCache = object : LruCache<String, Bitmap>(
    (Runtime.getRuntime().maxMemory() / 6).coerceAtMost(96L * 1024 * 1024).toInt(),
) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
}

@Composable
private fun ZoomableImagePage(
    entry: FileEntry,
    onTap: () -> Unit,
    onZoomChanged: (Boolean) -> Unit,
) {
    var scale by remember(entry.path) { mutableFloatStateOf(1f) }
    var offset by remember(entry.path) { mutableStateOf(Offset.Zero) }
    var containerSize by remember(entry.path) { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(scale) { onZoomChanged(scale > 1.05f) }

    val loaded by produceState<LoadedImage?>(
        initialValue = imageViewerCache.get(entry.path)?.let { LoadedImage.Static(it) },
        key1 = entry.path,
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { loadImage(entry.path) }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(entry.path) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .pointerInput(entry.path) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            if (nextScale > 1.05f) {
                                val maxX = (containerSize.width * (nextScale - 1f)) / 2f
                                val maxY = (containerSize.height * (nextScale - 1f)) / 2f
                                offset = Offset(
                                    (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    (offset.y + panChange.y).coerceIn(-maxY, maxY),
                                )
                            } else {
                                offset = Offset.Zero
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (pressedCount == 1 && scale > 1.05f) {
                            val panChange = event.calculatePan()
                            val maxX = (containerSize.width * (scale - 1f)) / 2f
                            val maxY = (containerSize.height * (scale - 1f)) / 2f
                            val nextX = (offset.x + panChange.x).coerceIn(-maxX, maxX)
                            val nextY = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                            val movedX = nextX != offset.x
                            val movedY = nextY != offset.y
                            offset = Offset(nextX, nextY)
                            // Only consume when we actually panned; at the left/right edge
                            // let HorizontalPager take over to swipe to the neighbor image.
                            if (movedX || movedY) {
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                        // When scale <= 1.05f and only 1 finger is down, do NOT consume
                        // so HorizontalPager smoothly swipes to prev/next image.
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when (val img = loaded) {
            null -> CircularProgressIndicator(color = Color.White)
            is LoadedImage.Animated -> AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageDrawable(img.drawable)
                        if (img.drawable is AnimatedImageDrawable) img.drawable.start()
                    }
                },
                update = { view ->
                    view.setImageDrawable(img.drawable)
                    if (img.drawable is AnimatedImageDrawable) img.drawable.start()
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y,
                    ),
            )
            is LoadedImage.Static -> Image(
                bitmap = img.bitmap.asImageBitmap(),
                contentDescription = entry.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y,
                    ),
            )
            LoadedImage.Failed -> Text(
                stringResource(R.string.media_cannot_load),
                color = Color.White,
            )
        }
    }
}

private sealed interface LoadedImage {
    class Static(val bitmap: Bitmap) : LoadedImage
    class Animated(val drawable: Drawable) : LoadedImage
    data object Failed : LoadedImage
}

private fun loadImage(path: String): LoadedImage {
    val file = File(path)
    if (!file.isFile) return LoadedImage.Failed
    val ext = file.extension.lowercase()
    if (Build.VERSION.SDK_INT >= 28 && (ext == "gif" || ext == "webp")) {
        runCatching {
            val source = ImageDecoder.createSource(file)
            val drawable = ImageDecoder.decodeDrawable(source)
            if (drawable is AnimatedImageDrawable) {
                return LoadedImage.Animated(drawable)
            }
        }
    }
    val bitmap = decodeScaledBitmap(path, maxDim = 2048) ?: return LoadedImage.Failed
    val rotated = applyExifOrientation(path, bitmap)
    imageViewerCache.put(path, rotated)
    return LoadedImage.Static(rotated)
}

private fun decodeScaledBitmap(path: String, maxDim: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDim * 2) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(path, opts)
}.getOrNull()

private fun applyExifOrientation(path: String, bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(path).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        else -> return bitmap
    }
    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrDefault(bitmap)
}

@Composable
private fun WallpaperDialog(entry: FileEntry, onDismiss: () -> Unit) {
    val context = LocalContext.current
    fun apply(flags: Int) {
        onDismiss()
        val wm = WallpaperManager.getInstance(context)
        runCatching {
            val bitmap = decodeScaledBitmap(entry.path, 2048) ?: error("decode")
            val rotated = applyExifOrientation(entry.path, bitmap)
            wm.setBitmap(rotated, null, true, flags)
            Toast.makeText(
                context,
                localizedContext(context).getString(R.string.media_wallpaper_set),
                Toast.LENGTH_SHORT,
            ).show()
        }.onFailure {
            Toast.makeText(
                context,
                localizedContext(context).getString(R.string.media_wallpaper_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.media_set_wallpaper)) },
        text = {
            Column {
                listOf(
                    R.string.media_wallpaper_home to WallpaperManager.FLAG_SYSTEM,
                    R.string.media_wallpaper_lock to WallpaperManager.FLAG_LOCK,
                    R.string.media_wallpaper_both to (WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK),
                ).forEach { (labelRes, flag) ->
                    Text(
                        stringResource(labelRes),
                        Modifier
                            .fillMaxWidth()
                            .clickable { apply(flag) }
                            .padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoPlayerScreen(
    entry: FileEntry,
    onBack: () -> Unit,
    onDelete: (FileEntry) -> Unit,
    onToggleFullscreen: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("video_pos", Context.MODE_PRIVATE) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableIntStateOf(0) }
    var durationMs by remember { mutableIntStateOf(0) }
    var videoRatio by remember { mutableFloatStateOf(16f / 9f) }
    var showControls by remember { mutableStateOf(true) }
    var fullscreen by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var detailsOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                player?.let { mp ->
                    if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                        runCatching { mp.pause() }
                        isPlaying = false
                    }
                    prefs.edit().putInt(entry.path, runCatching { mp.currentPosition }.getOrDefault(0)).apply()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player?.let { mp ->
                prefs.edit().putInt(entry.path, runCatching { mp.currentPosition }.getOrDefault(0)).apply()
                runCatching { mp.release() }
            }
            player = null
        }
    }

    LaunchedEffect(isPlaying, player) {
        while (isPlaying && player != null) {
            positionMs = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
            delay(300)
        }
    }

    LaunchedEffect(showControls, isPlaying, moreOpen) {
        if (showControls && isPlaying && !moreOpen) {
            delay(4000)
            showControls = false
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable { showControls = !showControls },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            val mp = MediaPlayer()
                            runCatching {
                                mp.setDataSource(entry.path)
                                mp.setDisplay(holder)
                                mp.setOnVideoSizeChangedListener { _, w, h ->
                                    if (w > 0 && h > 0) videoRatio = w.toFloat() / h.toFloat()
                                }
                                mp.setOnPreparedListener { ready ->
                                    durationMs = ready.duration.coerceAtLeast(0)
                                    val savedPos = prefs.getInt(entry.path, 0)
                                    if (savedPos in 1000 until (durationMs - 1500)) {
                                        ready.seekTo(savedPos)
                                        positionMs = savedPos
                                    }
                                    ready.start()
                                    isPlaying = true
                                }
                                mp.setOnCompletionListener {
                                    isPlaying = false
                                    prefs.edit().remove(entry.path).apply()
                                }
                                mp.setOnErrorListener { _, _, _ ->
                                    failed = true
                                    true
                                }
                                mp.prepareAsync()
                                player = mp
                            }.onFailure { failed = true }
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            player?.let { mp ->
                                prefs.edit().putInt(entry.path, runCatching { mp.currentPosition }.getOrDefault(0)).apply()
                                runCatching { mp.release() }
                            }
                            player = null
                        }
                    })
                }
            },
            modifier = Modifier.fillMaxWidth().aspectRatio(videoRatio.coerceIn(0.4f, 3f)),
        )

        if (failed) {
            Text(stringResource(R.string.media_playback_error), color = Color.White)
        }

        AnimatedVisibility(
            visible = showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black.copy(alpha = 0.65f),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White,
                ),
                title = {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.titleMedium.copy(
                            textDirection = TextDirection.Content,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { BackButton(onBack) },
                actions = {
                    ToolbarButton(R.drawable.ic_action_share, stringResource(R.string.action_share)) {
                        shareFiles(context, listOf(entry.path))
                    }
                    ToolbarButton(R.drawable.ic_action_delete, stringResource(R.string.action_delete)) {
                        deleteOpen = true
                    }
                    Box {
                        ToolbarButton(R.drawable.ic_action_more, stringResource(R.string.action_more)) {
                            moreOpen = true
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_details)) },
                                onClick = {
                                    moreOpen = false
                                    detailsOpen = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_open_with_short)) },
                                onClick = {
                                    moreOpen = false
                                    openFile(context, entry.path, chooser = true)
                                },
                            )
                        }
                    }
                },
            )
        }

        AnimatedVisibility(
            visible = showControls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Slider(
                    value = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
                    onValueChange = { frac ->
                        val target = (frac * durationMs).toInt()
                        positionMs = target
                        runCatching { player?.seekTo(target) }
                    },
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatTime(positionMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = {
                        val mp = player ?: return@IconButton
                        if (isPlaying) {
                            runCatching { mp.pause() }
                            isPlaying = false
                        } else {
                            runCatching { mp.start() }
                            isPlaying = true
                        }
                    }) {
                        Icon(
                            painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                            contentDescription = stringResource(if (isPlaying) R.string.media_pause else R.string.media_play),
                            tint = Color.White,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(formatTime(durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                    IconButton(onClick = {
                        fullscreen = !fullscreen
                        onToggleFullscreen(fullscreen)
                    }) {
                        Icon(
                            painterResource(if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen),
                            contentDescription = stringResource(if (fullscreen) R.string.media_exit_fullscreen else R.string.media_fullscreen),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }

    if (detailsOpen) DetailsDialog(entry) { detailsOpen = false }
    if (deleteOpen) {
        ConfirmDialog(
            message = stringResource(R.string.dialog_move_to_trash, entry.name),
            action = stringResource(R.string.dialog_move_to_trash_action),
            onDismiss = { deleteOpen = false },
        ) { onDelete(entry) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MusicPlayerScreen(
    items: List<FileEntry>,
    onBack: () -> Unit,
    onDelete: (FileEntry) -> Unit,
) {
    val context = LocalContext.current
    var detailsOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }

    val current = MusicState.current ?: items.firstOrNull() ?: return
    val dark = true

    Scaffold(
        containerColor = Color.Black,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White,
                ),
                title = {
                    if (MusicState.playlist.size > 1) {
                        Text(
                            stringResource(
                                R.string.media_counter,
                                MusicState.index + 1,
                                MusicState.playlist.size,
                            ),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                },
                navigationIcon = { BackButton(onBack) },
                actions = {
                    ToolbarButton(R.drawable.ic_action_share, stringResource(R.string.action_share)) {
                        shareFiles(context, listOf(current.path))
                    }
                    ToolbarButton(R.drawable.ic_action_delete, stringResource(R.string.action_delete)) {
                        deleteOpen = true
                    }
                    Box {
                        ToolbarButton(R.drawable.ic_action_more, stringResource(R.string.action_more)) {
                            moreOpen = true
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_details)) },
                                onClick = {
                                    moreOpen = false
                                    detailsOpen = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_open_with_short)) },
                                onClick = {
                                    moreOpen = false
                                    openFile(context, current.path, chooser = true)
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .size(260.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(if (dark) Color(0xFF1E1E1E) else Color.DarkGray),
                contentAlignment = Alignment.Center,
            ) {
                val art = MusicState.art
                if (art != null) {
                    Image(
                        bitmap = art.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        painterResource(R.drawable.ic_type_audio),
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.size(96.dp),
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = MusicState.title.ifBlank { current.name },
                    color = Color.White,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        textDirection = TextDirection.Content,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = MusicState.artist.ifBlank { stringResource(R.string.media_unknown_artist) },
                    color = Color.White.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        textDirection = TextDirection.Content,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MusicState.error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            Column(Modifier.fillMaxWidth()) {
                val duration = MusicState.durationMs.coerceAtLeast(0)
                Slider(
                    value = if (duration > 0) MusicState.positionMs.toFloat() / duration else 0f,
                    onValueChange = { frac ->
                        MediaService.seek(context, (frac * duration).toInt())
                    },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatTime(MusicState.positionMs), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelSmall)
                    Text(formatTime(duration), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelSmall)
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { MusicState.shuffle = !MusicState.shuffle }) {
                        Icon(
                            painterResource(R.drawable.ic_shuffle),
                            contentDescription = stringResource(R.string.media_shuffle),
                            tint = if (MusicState.shuffle) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.6f),
                        )
                    }
                    IconButton(onClick = { MediaService.sendAction(context, MediaService.ACTION_PREV) }) {
                        Icon(
                            painterResource(R.drawable.ic_skip_previous),
                            contentDescription = stringResource(R.string.media_prev),
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(
                        onClick = { MediaService.sendAction(context, MediaService.ACTION_TOGGLE) },
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    ) {
                        Icon(
                            painterResource(if (MusicState.isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                            contentDescription = stringResource(if (MusicState.isPlaying) R.string.media_pause else R.string.media_play),
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(onClick = { MediaService.sendAction(context, MediaService.ACTION_NEXT) }) {
                        Icon(
                            painterResource(R.drawable.ic_skip_next),
                            contentDescription = stringResource(R.string.media_next),
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(onClick = {
                        MusicState.repeatMode = when (MusicState.repeatMode) {
                            RepeatMode.OFF -> RepeatMode.ALL
                            RepeatMode.ALL -> RepeatMode.ONE
                            RepeatMode.ONE -> RepeatMode.OFF
                        }
                    }) {
                        val icon = if (MusicState.repeatMode == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
                        val tint = if (MusicState.repeatMode == RepeatMode.OFF) Color.White.copy(alpha = 0.6f) else MaterialTheme.colorScheme.primary
                        Icon(
                            painterResource(icon),
                            contentDescription = stringResource(R.string.media_repeat),
                            tint = tint,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (detailsOpen) DetailsDialog(current) { detailsOpen = false }
    if (deleteOpen) {
        ConfirmDialog(
            message = stringResource(R.string.dialog_move_to_trash, current.name),
            action = stringResource(R.string.dialog_move_to_trash_action),
            onDismiss = { deleteOpen = false },
        ) { onDelete(current) }
    }
}

private fun formatTime(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.ENGLISH, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.ENGLISH, "%d:%02d", m, s)
}
