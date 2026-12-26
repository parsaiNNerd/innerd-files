
package io.github.parsainnerd.filemanager



import android.app.WallpaperManager

import android.content.Context

import android.content.Intent

import android.content.pm.ActivityInfo

import android.graphics.Bitmap

import android.graphics.BitmapFactory

import android.graphics.ImageDecoder

import android.graphics.Matrix

import android.graphics.drawable.AnimatedImageDrawable

import android.graphics.drawable.BitmapDrawable

import android.graphics.drawable.Drawable

import android.media.ExifInterface

import android.media.MediaPlayer

import android.os.Build

import android.os.Handler

import android.os.Looper

import android.text.format.DateUtils

import android.view.Surface

import android.view.TextureView

import androidx.activity.compose.BackHandler

import androidx.compose.animation.AnimatedVisibility

import androidx.compose.animation.core.Animatable

import androidx.compose.animation.core.tween

import androidx.compose.animation.fadeIn

import androidx.compose.animation.fadeOut

import androidx.compose.foundation.Canvas

import androidx.compose.foundation.Image

import androidx.compose.foundation.background

import androidx.compose.foundation.gestures.awaitEachGesture

import androidx.compose.foundation.gestures.awaitFirstDown

import androidx.compose.foundation.gestures.calculateCentroid

import androidx.compose.foundation.gestures.calculatePan

import androidx.compose.foundation.gestures.calculateZoom

import androidx.compose.foundation.layout.*

import androidx.compose.foundation.pager.HorizontalPager

import androidx.compose.foundation.pager.rememberPagerState

import androidx.compose.material3.*

import androidx.compose.runtime.*

import androidx.compose.ui.Alignment

import androidx.compose.ui.Modifier

import androidx.compose.ui.geometry.Offset

import androidx.compose.ui.graphics.Brush

import androidx.compose.ui.graphics.Color

import androidx.compose.ui.graphics.ImageBitmap

import androidx.compose.ui.graphics.asImageBitmap

import androidx.compose.ui.graphics.drawscope.drawIntoCanvas

import androidx.compose.ui.graphics.graphicsLayer

import androidx.compose.ui.graphics.nativeCanvas

import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.ui.input.pointer.positionChanged

import androidx.compose.ui.layout.ContentScale

import androidx.compose.ui.layout.onSizeChanged

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.platform.LocalView

import androidx.compose.ui.res.painterResource

import androidx.compose.ui.text.style.TextOverflow

import androidx.compose.ui.unit.IntSize

import androidx.compose.ui.unit.dp

import androidx.compose.ui.viewinterop.AndroidView

import androidx.core.content.FileProvider

import androidx.core.view.WindowCompat

import androidx.core.view.WindowInsetsCompat

import androidx.core.view.WindowInsetsControllerCompat

import androidx.lifecycle.Lifecycle

import androidx.lifecycle.LifecycleEventObserver

import androidx.lifecycle.LifecycleOwner

import io.github.parsainnerd.filemanager.core.FileEntry

import java.io.File

import kotlin.math.min

import kotlin.math.roundToInt

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.Job

import kotlinx.coroutines.delay

import kotlinx.coroutines.launch

import kotlinx.coroutines.withContext



private const val MAX\_IMAGE\_DIM = 3072

private const val FALLBACK\_IMAGE\_DIM = 1536

private const val MAX\_IMAGE\_ZOOM = 5f



@OptIn(ExperimentalMaterial3Api::class)

@Composable

fun MediaViewerOverlay(session: MediaSession, onClose: () -> Unit) {

    val context = LocalContext.current

    val view = LocalView.current

    val activity = remember(context) { context.findActivity() }

    val pagerState = rememberPagerState(

        initialPage = session.index.coerceIn(0, (session.items.size - 1).coerceAtLeast(0)),

        pageCount = { session.items.size },

    )

    var controlsVisible by remember { mutableStateOf(true) }

    var menuOpen by remember { mutableStateOf(false) }

    var detailsEntry by remember { mutableStateOf<FileEntry?>(null) }

    var deleteConfirm by remember { mutableStateOf<FileEntry?>(null) }

    var currentZoomed by remember { mutableStateOf(false) }

    var currentVideoPlaying by remember { mutableStateOf(false) }

    var interactionTick by remember { mutableIntStateOf(0) }



    val currentEntry = session.items.getOrNull(pagerState.currentPage)



    // Keep session.index synced with the pager and exit fullscreen when swiping to an image.

    LaunchedEffect(pagerState.currentPage, session.items.size) {

        if (session.items.isEmpty()) {

            onClose()

            return@LaunchedEffect

        }

        val clamped = pagerState.currentPage.coerceIn(0, session.items.lastIndex)

        session.index = clamped

        currentZoomed = false

        val item = session.items\[clamped]

        if (!isVideoFile(item.name)) {

            currentVideoPlaying = false

            session.fullscreen = false

        }

    }



    // Apply fullscreen landscape \& transient system bars when requested for video.

    LaunchedEffect(session.fullscreen, activity) {

        if (activity == null) return@LaunchedEffect

        val controller = WindowCompat.getInsetsController(activity.window, view)

        if (session.fullscreen) {

            activity.requestedOrientation = ActivityInfo.SCREEN\_ORIENTATION\_SENSOR\_LANDSCAPE

            controller.systemBarsBehavior =

                WindowInsetsControllerCompat.BEHAVIOR\_SHOW\_TRANSIENT\_BARS\_BY\_SWIPE

            controller.hide(WindowInsetsCompat.Type.systemBars())

        } else {

            activity.requestedOrientation = ActivityInfo.SCREEN\_ORIENTATION\_UNSPECIFIED

            controller.show(WindowInsetsCompat.Type.systemBars())

        }

    }



    // Always restore orientation and system bars on exit.

    DisposableEffect(activity) {

        onDispose {

            session.fullscreen = false

            if (activity != null) {

                activity.requestedOrientation = ActivityInfo.SCREEN\_ORIENTATION\_UNSPECIFIED

                WindowCompat.getInsetsController(activity.window, view)

                    .show(WindowInsetsCompat.Type.systemBars())

            }

        }

    }



    // Auto-hide overlay controls after inactivity (paused video keeps controls visible).

    val isCurrentVideo = currentEntry != null \&\& isVideoFile(currentEntry.name)

    LaunchedEffect(

        controlsVisible,

        menuOpen,

        detailsEntry,

        deleteConfirm,

        currentVideoPlaying,

        isCurrentVideo,

        interactionTick,

    ) {

        if (!controlsVisible) return@LaunchedEffect

        if (menuOpen || detailsEntry != null || deleteConfirm != null) return@LaunchedEffect

        if (isCurrentVideo \&\& !currentVideoPlaying) return@LaunchedEffect

        delay(3500)

        controlsVisible = false

    }



    BackHandler {

        when {

            menuOpen -> menuOpen = false

            session.fullscreen -> session.fullscreen = false

            else -> onClose()

        }

    }



    Box(Modifier.fillMaxSize().background(Color.Black)) {

        HorizontalPager(

            state = pagerState,

            key = { page -> session.items.getOrNull(page)?.path ?: page },

            userScrollEnabled = !currentZoomed,

            beyondViewportPageCount = 1,

            modifier = Modifier.fillMaxSize(),

        ) { page ->

            val item = session.items.getOrNull(page) ?: return@HorizontalPager

            val isCurrent = page == pagerState.currentPage

            if (isVideoFile(item.name)) {

                VideoPage(

                    entry = item,

                    isCurrentPage = isCurrent,

                    fullscreen = session.fullscreen,

                    controlsVisible = controlsVisible,

                    onToggleControls = {

                        controlsVisible = !controlsVisible

                        interactionTick++

                    },

                    onPlayingChanged = { playing ->

                        if (isCurrent) currentVideoPlaying = playing

                    },

                    onToggleFullscreen = {

                        session.fullscreen = !session.fullscreen

                        interactionTick++

                    },

                    onUserInteract = { interactionTick++ },

                )

            } else {

                ImagePage(

                    entry = item,

                    isCurrentPage = isCurrent,

                    onTap = {

                        controlsVisible = !controlsVisible

                        interactionTick++

                    },

                    onZoomChanged = { zoomed ->

                        if (isCurrent) currentZoomed = zoomed

                    },

                )

            }

        }



        // Top bar overlay.

        AnimatedVisibility(

            visible = controlsVisible \&\& currentEntry != null,

            enter = fadeIn(),

            exit = fadeOut(),

            modifier = Modifier.align(Alignment.TopCenter),

        ) {

            val entry = currentEntry ?: return@AnimatedVisibility

            Box(

                Modifier

                    .fillMaxWidth()

                    .background(

                        Brush.verticalGradient(

                            listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent),

                        ),

                    )

                    .windowInsetsPadding(

                        WindowInsets.safeDrawing.only(

                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,

                        ),

                    ),

            ) {

                TopAppBar(

                    colors = TopAppBarDefaults.topAppBarColors(

                        containerColor = Color.Transparent,

                        titleContentColor = Color.White,

                        navigationIconContentColor = Color.White,

                        actionIconContentColor = Color.White,

                    ),

                    windowInsets = WindowInsets(0, 0, 0, 0),

                    navigationIcon = {

                        TextButton(

                            onClick = {

                                if (session.fullscreen) session.fullscreen = false else onClose()

                            },

                            colors = ButtonDefaults.textButtonColors(contentColor = Color.White),

                        ) {

                            Text("Back")

                        }

                    },

                    title = {

                        Column {

                            Text(

                                entry.name,

                                maxLines = 1,

                                overflow = TextOverflow.Ellipsis,

                            )

                            Text(

                                "${pagerState.currentPage + 1} / ${session.items.size}",

                                style = MaterialTheme.typography.labelSmall,

                                color = Color.White.copy(alpha = 0.78f),

                            )

                        }

                    },

                    actions = {

                        ToolbarButton(R.drawable.ic\_action\_share, "Share") {

                            interactionTick++

                            shareFiles(context, listOf(entry.path))

                        }

                        ToolbarButton(R.drawable.ic\_info, "Details") {

                            interactionTick++

                            detailsEntry = entry

                        }

                        Box {

                            ToolbarButton(R.drawable.ic\_action\_more, "More") {

                                interactionTick++

                                menuOpen = true

                            }

                            DropdownMenu(

                                expanded = menuOpen,

                                onDismissRequest = { menuOpen = false },

                            ) {

                                DropdownMenuItem(

                                    text = { Text("Open with") },

                                    onClick = {

                                        menuOpen = false

                                        openFile(context, entry.path, chooser = true)

                                    },

                                )

                                if (isImageFile(entry.name)) {

                                    DropdownMenuItem(

                                        text = { Text("Set as wallpaper") },

                                        onClick = {

                                            menuOpen = false

                                            setAsWallpaper(context, entry.path)

                                        },

                                    )

                                }

                                DropdownMenuItem(

                                    text = { Text("Delete") },

                                    onClick = {

                                        menuOpen = false

                                        deleteConfirm = entry

                                    },

                                )

                            }

                        }

                    },

                )

            }

        }

    }



    detailsEntry?.let { entry ->

        DetailsDialog(entry) { detailsEntry = null }

    }



    deleteConfirm?.let { entry ->

        ConfirmDialog(

            message = "Move ${entry.name} to trash?",

            action = "Move to trash",

            onDismiss = { deleteConfirm = null },

        ) {

            FileOps.trash(listOf(entry)) {

                val removedIdx = session.items.indexOfFirst { it.path == entry.path }

                if (removedIdx >= 0) {

                    session.items.removeAt(removedIdx)

                    if (session.items.isEmpty()) {

                        onClose()

                    } else {

                        session.index = session.index.coerceIn(0, session.items.lastIndex)

                    }

                }

            }

        }

    }

}



private sealed interface DecodedImage {

    data object Loading : DecodedImage

    class Static(val bitmap: ImageBitmap) : DecodedImage

    class Animated(val drawable: Drawable) : DecodedImage

    class Failed(val message: String) : DecodedImage

}



@Composable

private fun ImagePage(

    entry: FileEntry,

    isCurrentPage: Boolean,

    onTap: () -> Unit,

    onZoomChanged: (Boolean) -> Unit,

) {

    val decoded by produceState<DecodedImage>(DecodedImage.Loading, entry.path, entry.modifiedUnixSeconds, entry.sizeBytes) {

        value = withContext(Dispatchers.IO) { decodeImageFile(entry.path) }

    }



    var scale by remember(entry.path) { mutableFloatStateOf(1f) }

    var offset by remember(entry.path) { mutableStateOf(Offset.Zero) }

    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    val scope = rememberCoroutineScope()

    var zoomAnimJob by remember { mutableStateOf<Job?>(null) }



    LaunchedEffect(isCurrentPage) {

        if (!isCurrentPage) {

            zoomAnimJob?.cancel()

            scale = 1f

            offset = Offset.Zero

        }

    }



    LaunchedEffect(scale) {

        onZoomChanged(scale > 1.02f)

    }



    fun imageIntrinsicSize(): Pair<Float, Float> = when (val d = decoded) {

        is DecodedImage.Static -> d.bitmap.width.toFloat() to d.bitmap.height.toFloat()

        is DecodedImage.Animated ->

            d.drawable.intrinsicWidth.coerceAtLeast(1).toFloat() to

                d.drawable.intrinsicHeight.coerceAtLeast(1).toFloat()

        else -> 1f to 1f

    }



    fun coerceOffset(nextOffset: Offset, nextScale: Float): Offset {

        if (boxSize.width == 0 || boxSize.height == 0 || nextScale <= 1f) return Offset.Zero

        val (iw, ih) = imageIntrinsicSize()

        val fitScale = min(boxSize.width / iw, boxSize.height / ih)

        val dispW = iw * fitScale * nextScale

        val dispH = ih * fitScale * nextScale

        val maxX = ((dispW - boxSize.width) / 2f).coerceAtLeast(0f)

        val maxY = ((dispH - boxSize.height) / 2f).coerceAtLeast(0f)

        return Offset(

            nextOffset.x.coerceIn(-maxX, maxX),

            nextOffset.y.coerceIn(-maxY, maxY),

        )

    }



    val tapCallback by rememberUpdatedState(onTap)



    Box(

        Modifier

            .fillMaxSize()

            .onSizeChanged { boxSize = it }

            .pointerInput(entry.path) {

                var lastTap = 0L

                var lastPos = Offset.Zero

                var pendingTap: Job? = null

                awaitEachGesture {

                    val down = awaitFirstDown(requireUnconsumed = false)

                    zoomAnimJob?.cancel()

                    var moved = false

                    var multiTouch = false

                    var upTime = down.uptimeMillis

                    var event = currentEvent

                    while (event.changes.any { it.pressed }) {

                        val pressed = event.changes.count { it.pressed }

                        if (pressed > 1) multiTouch = true

                        val totalDist = (event.changes.first().position - down.position).getDistance()

                        if (pressed > 1 || scale > 1.01f) {

                            val zoom = event.calculateZoom()

                            val pan = event.calculatePan()

                            if (zoom != 1f || (scale > 1.01f \&\& pan != Offset.Zero)) {

                                moved = true

                                val centroid = event.calculateCentroid(useCurrent = false)

                                val nextScale = (scale * zoom).coerceIn(1f, MAX\_IMAGE\_ZOOM)

                                val ratio = if (scale > 0f) nextScale / scale else 1f

                                val center = Offset(boxSize.width / 2f, boxSize.height / 2f)

                                val nextOffset =

                                    offset * ratio + (centroid - center) * (1f - ratio) + pan

                                scale = nextScale

                                offset = coerceOffset(nextOffset, nextScale)

                                event.changes.forEach { if (it.positionChanged()) it.consume() }

                            }

                        } else if (totalDist > viewConfiguration.touchSlop) {

                            moved = true

                        }

                        event = awaitPointerEvent()

                        upTime = event.changes.firstOrNull()?.uptimeMillis ?: upTime

                    }

                    if (!moved \&\& !multiTouch) {

                        val isDouble = upTime - lastTap < viewConfiguration.doubleTapTimeoutMillis \&\&

                            (down.position - lastPos).getDistance() < viewConfiguration.touchSlop * 4

                        if (isDouble) {

                            pendingTap?.cancel()

                            lastTap = 0L

                            val targetScale = if (scale > 1.05f) 1f else 2.5f

                            val startScale = scale

                            val startOffset = offset

                            val center = Offset(boxSize.width / 2f, boxSize.height / 2f)

                            val targetOffset = if (targetScale <= 1f) {

                                Offset.Zero

                            } else {

                                val ratio = targetScale / startScale

                                coerceOffset(

                                    startOffset * ratio + (down.position - center) * (1f - ratio),

                                    targetScale,

                                )

                            }

                            zoomAnimJob = scope.launch {

                                val anim = Animatable(0f)

                                anim.animateTo(1f, tween(220)) {

                                    scale = startScale + (targetScale - startScale) * value

                                    offset = Offset(

                                        startOffset.x + (targetOffset.x - startOffset.x) * value,

                                        startOffset.y + (targetOffset.y - startOffset.y) * value,

                                    )

                                }

                            }

                        } else {

                            lastTap = upTime

                            lastPos = down.position

                            val wait = viewConfiguration.doubleTapTimeoutMillis

                            pendingTap = scope.launch {

                                delay(wait)

                                tapCallback()

                            }

                        }

                    }

                }

            },

        contentAlignment = Alignment.Center,

    ) {

        val layerModifier = Modifier

            .fillMaxSize()

            .graphicsLayer {

                scaleX = scale

                scaleY = scale

                translationX = offset.x

                translationY = offset.y

            }



        when (val content = decoded) {

            DecodedImage.Loading -> CircularProgressIndicator(color = Color.White)

            is DecodedImage.Failed -> Column(

                Modifier.padding(32.dp),

                horizontalAlignment = Alignment.CenterHorizontally,

            ) {

                Text(content.message, color = Color.White)

            }

            is DecodedImage.Static -> Image(

                bitmap = content.bitmap,

                contentDescription = entry.name,

                contentScale = ContentScale.Fit,

                modifier = layerModifier,

            )

            is DecodedImage.Animated -> AnimatedImageContent(content.drawable, layerModifier)

        }

    }

}



@Composable

private fun AnimatedImageContent(drawable: Drawable, modifier: Modifier) {

    var frame by remember(drawable) { mutableIntStateOf(0) }

    val handler = remember { Handler(Looper.getMainLooper()) }



    DisposableEffect(drawable) {

        val callback = object : Drawable.Callback {

            override fun invalidateDrawable(who: Drawable) {

                frame++

            }



            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {

                handler.postAtTime(what, who, `when`)

            }



            override fun unscheduleDrawable(who: Drawable, what: Runnable) {

                handler.removeCallbacks(what, who)

            }

        }

        drawable.callback = callback

        if (Build.VERSION.SDK\_INT >= 28 \&\& drawable is AnimatedImageDrawable) {

            drawable.start()

        }

        onDispose {

            if (Build.VERSION.SDK\_INT >= 28 \&\& drawable is AnimatedImageDrawable) {

                drawable.stop()

            }

            drawable.callback = null

            handler.removeCallbacksAndMessages(drawable)

        }

    }



    Canvas(modifier) {

        frame // Read so Compose redraws each animation frame.

        val iw = drawable.intrinsicWidth.coerceAtLeast(1).toFloat()

        val ih = drawable.intrinsicHeight.coerceAtLeast(1).toFloat()

        val fit = min(size.width / iw, size.height / ih)

        val w = iw * fit

        val h = ih * fit

        val left = ((size.width - w) / 2f).roundToInt()

        val top = ((size.height - h) / 2f).roundToInt()

        drawable.setBounds(left, top, (left + w).roundToInt(), (top + h).roundToInt())

        drawIntoCanvas { canvas -> drawable.draw(canvas.nativeCanvas) }

    }

}



private fun decodeImageFile(path: String): DecodedImage {

    val file = File(path)

    if (!file.isFile) return DecodedImage.Failed("File not found")

    return try {

        if (Build.VERSION.SDK\_INT >= 28) {

            decodeWithImageDecoder(file, MAX\_IMAGE\_DIM)

        } else {

            decodeWithBitmapFactory(file, MAX\_IMAGE\_DIM)

        }

    } catch (\_: OutOfMemoryError) {

        try {

            if (Build.VERSION.SDK\_INT >= 28) {

                decodeWithImageDecoder(file, FALLBACK\_IMAGE\_DIM)

            } else {

                decodeWithBitmapFactory(file, FALLBACK\_IMAGE\_DIM)

            }

        } catch (\_: Throwable) {

            DecodedImage.Failed("Image is too large to display")

        }

    } catch (\_: Exception) {

        DecodedImage.Failed("Cannot display this image")

    }

}



private fun decodeWithImageDecoder(file: File, maxDim: Int): DecodedImage {

    if (Build.VERSION.SDK\_INT < 28) return decodeWithBitmapFactory(file, maxDim)

    val source = ImageDecoder.createSource(file)

    val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, \_ ->

        val w = info.size.width

        val h = info.size.height

        val longest = maxOf(w, h)

        if (longest > maxDim) {

            val scale = maxDim.toFloat() / longest

            decoder.setTargetSize(

                (w * scale).toInt().coerceAtLeast(1),

                (h * scale).toInt().coerceAtLeast(1),

            )

        }

        if (!info.isAnimated) {

            decoder.allocator = ImageDecoder.ALLOCATOR\_SOFTWARE

        }

    }

    return if (drawable is AnimatedImageDrawable) {

        DecodedImage.Animated(drawable)

    } else if (drawable is BitmapDrawable \&\& drawable.bitmap != null) {

        DecodedImage.Static(drawable.bitmap.asImageBitmap())

    } else {

        DecodedImage.Failed("Cannot display this image")

    }

}



private fun decodeWithBitmapFactory(file: File, maxDim: Int): DecodedImage {

    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }

    BitmapFactory.decodeFile(file.absolutePath, options)

    if (options.outWidth <= 0 || options.outHeight <= 0) {

        return DecodedImage.Failed("Cannot display this image")

    }

    var sample = 1

    while (maxOf(options.outWidth, options.outHeight) / sample > maxDim) sample *= 2

    options.inJustDecodeBounds = false

    options.inSampleSize = sample

    val decoded = BitmapFactory.decodeFile(file.absolutePath, options)

        ?: return DecodedImage.Failed("Cannot display this image")

    val oriented = applyExifOrientation(decoded, file.absolutePath)

    return DecodedImage.Static(oriented.asImageBitmap())

}



private fun applyExifOrientation(bitmap: Bitmap, path: String): Bitmap {

    val orientation = runCatching {

        ExifInterface(path).getAttributeInt(

            ExifInterface.TAG\_ORIENTATION,

            ExifInterface.ORIENTATION\_NORMAL,

        )

    }.getOrDefault(ExifInterface.ORIENTATION\_NORMAL)

    val matrix = Matrix()

    when (orientation) {

        ExifInterface.ORIENTATION\_ROTATE\_90 -> matrix.postRotate(90f)

        ExifInterface.ORIENTATION\_ROTATE\_180 -> matrix.postRotate(180f)

        ExifInterface.ORIENTATION\_ROTATE\_270 -> matrix.postRotate(270f)

        ExifInterface.ORIENTATION\_FLIP\_HORIZONTAL -> matrix.postScale(-1f, 1f)

        ExifInterface.ORIENTATION\_FLIP\_VERTICAL -> matrix.postScale(1f, -1f)

        ExifInterface.ORIENTATION\_TRANSPOSE -> {

            matrix.postRotate(90f)

            matrix.postScale(-1f, 1f)

        }

        ExifInterface.ORIENTATION\_TRANSVERSE -> {

            matrix.postRotate(270f)

            matrix.postScale(-1f, 1f)

        }

        else -> return bitmap

    }

    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {

        if (it !== bitmap) bitmap.recycle()

    }

}



@Composable

private fun VideoPage(

    entry: FileEntry,

    isCurrentPage: Boolean,

    fullscreen: Boolean,

    controlsVisible: Boolean,

    onToggleControls: () -> Unit,

    onPlayingChanged: (Boolean) -> Unit,

    onToggleFullscreen: () -> Unit,

    onUserInteract: () -> Unit,

) {

    val context = LocalContext.current

    val prefs = remember { context.applicationContext.getSharedPreferences("video\_pos", Context.MODE\_PRIVATE) }

    val posKey = "${entry.path}|${entry.modifiedUnixSeconds}|${entry.sizeBytes}"



    var prepared by remember(entry.path) { mutableStateOf(false) }

    var isPlaying by remember(entry.path) { mutableStateOf(false) }

    var durationMs by remember(entry.path) { mutableIntStateOf(0) }

    var positionMs by remember(entry.path) { mutableIntStateOf(0) }

    var seeking by remember(entry.path) { mutableStateOf(false) }

    var seekPreviewMs by remember(entry.path) { mutableIntStateOf(0) }

    var videoWidth by remember(entry.path) { mutableIntStateOf(0) }

    var videoHeight by remember(entry.path) { mutableIntStateOf(0) }

    var error by remember(entry.path) { mutableStateOf<String?>(null) }



    val player = remember(entry.path) { MediaPlayer() }

    var surface by remember(entry.path) { mutableStateOf<Surface?>(null) }

    var textureView by remember(entry.path) { mutableStateOf<TextureView?>(null) }



    fun savePosition(pos: Int) {

        val toSave = if (durationMs > 4000 \&\& pos in 2000..(durationMs - 2000)) pos else 0

        prefs.edit().putInt(posKey, toSave).apply()

    }



    fun pauseAndSave() {

        if (!prepared) return

        runCatching {

            if (player.isPlaying) player.pause()

            positionMs = player.currentPosition

        }

        isPlaying = false

        savePosition(positionMs)

    }



    LaunchedEffect(isPlaying) {

        onPlayingChanged(isPlaying)

        textureView?.keepScreenOn = isCurrentPage \&\& isPlaying

    }



    // Pause when swiped away from this page.

    LaunchedEffect(isCurrentPage) {

        textureView?.keepScreenOn = isCurrentPage \&\& isPlaying

        if (!isCurrentPage) {

            pauseAndSave()

        } else if (prepared \&\& !isPlaying \&\& error == null \&\& positionMs == 0) {

            runCatching {

                player.start()

                isPlaying = true

            }

        }

    }



    // Pause when app goes to background.

    val lifecycleOwner = context as? LifecycleOwner

    DisposableEffect(lifecycleOwner, entry.path) {

        val observer = LifecycleEventObserver { \_, event ->

            if (event == Lifecycle.Event.ON\_PAUSE || event == Lifecycle.Event.ON\_STOP) {

                pauseAndSave()

            }

        }

        lifecycleOwner?.lifecycle?.addObserver(observer)

        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }

    }



    // Poll progress while playing.

    LaunchedEffect(isPlaying, prepared, seeking) {

        if (!isPlaying || !prepared) return@LaunchedEffect

        while (true) {

            if (!seeking) {

                positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)

            }

            delay(250)

        }

    }



    // Release player and save position on dispose.

    DisposableEffect(entry.path) {

        onDispose {

            if (prepared) {

                val pos = runCatching { player.currentPosition }.getOrDefault(positionMs)

                savePosition(pos)

            }

            textureView?.keepScreenOn = false

            runCatching { player.setSurface(null) }

            runCatching { player.release() }

            surface?.release()

            surface = null

        }

    }



    val aspectRatio =

        if (videoWidth > 0 \&\& videoHeight > 0) videoWidth.toFloat() / videoHeight.toFloat()

        else 16f / 9f



    Box(

        Modifier

            .fillMaxSize()

            .pointerInput(entry.path) {

                awaitEachGesture {

                    val down = awaitFirstDown()

                    var moved = false

                    var event = currentEvent

                    while (event.changes.any { it.pressed }) {

                        if ((event.changes.first().position - down.position).getDistance() >

                            viewConfiguration.touchSlop

                        ) {

                            moved = true

                        }

                        event = awaitPointerEvent()

                    }

                    if (!moved) onToggleControls()

                }

            },

        contentAlignment = Alignment.Center,

    ) {

        if (error != null) {

            Text(error!!, color = Color.White, modifier = Modifier.padding(32.dp))

        } else {

            AndroidView(

                factory = { ctx ->

                    TextureView(ctx).apply {

                        textureView = this

                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {

                            override fun onSurfaceTextureAvailable(

                                st: android.graphics.SurfaceTexture,

                                width: Int,

                                height: Int,

                            ) {

                                val s = Surface(st)

                                surface = s

                                runCatching {

                                    player.setSurface(s)

                                    if (!prepared \&\& error == null) {

                                        player.reset()

                                        player.setDataSource(entry.path)

                                        player.setSurface(s)

                                        player.setOnVideoSizeChangedListener { \_, w, h ->

                                            if (w > 0 \&\& h > 0) {

                                                videoWidth = w

                                                videoHeight = h

                                            }

                                        }

                                        player.setOnPreparedListener { mp ->

                                            prepared = true

                                            durationMs = mp.duration.coerceAtLeast(0)

                                            val saved = prefs.getInt(posKey, 0)

                                            if (saved in 2000..(durationMs - 2000)) {

                                                mp.seekTo(saved)

                                                positionMs = saved

                                            }

                                            if (isCurrentPage) {

                                                mp.start()

                                                isPlaying = true

                                            }

                                        }

                                        player.setOnCompletionListener {

                                            isPlaying = false

                                            positionMs = durationMs

                                            prefs.edit().putInt(posKey, 0).apply()

                                        }

                                        player.setOnErrorListener { \_, \_, \_ ->

                                            error = "Cannot play this video"

                                            isPlaying = false

                                            true

                                        }

                                        player.prepareAsync()

                                    }

                                }.onFailure {

                                    error = "Cannot play this video"

                                }

                            }



                            override fun onSurfaceTextureSizeChanged(

                                st: android.graphics.SurfaceTexture,

                                width: Int,

                                height: Int,

                            ) {

                            }



                            override fun onSurfaceTextureDestroyed(

                                st: android.graphics.SurfaceTexture,

                            ): Boolean {

                                runCatching { player.setSurface(null) }

                                surface?.release()

                                surface = null

                                return true

                            }



                            override fun onSurfaceTextureUpdated(

                                st: android.graphics.SurfaceTexture,

                            ) {

                            }

                        }

                    }

                },

                modifier = Modifier

                    .fillMaxWidth()

                    .aspectRatio(aspectRatio),

            )

            if (!prepared) {

                CircularProgressIndicator(color = Color.White)

            }

        }



        // Video playback controls at bottom.

        AnimatedVisibility(

            visible = controlsVisible \&\& isCurrentPage \&\& error == null,

            enter = fadeIn(),

            exit = fadeOut(),

            modifier = Modifier.align(Alignment.BottomCenter),

        ) {

            Column(

                Modifier

                    .fillMaxWidth()

                    .background(

                        Brush.verticalGradient(

                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)),

                        ),

                    )

                    .windowInsetsPadding(

                        WindowInsets.safeDrawing.only(

                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,

                        ),

                    )

                    .padding(horizontal = 12.dp, vertical = 8.dp),

            ) {

                val displayMs = if (seeking) seekPreviewMs else positionMs

                val maxMs = durationMs.coerceAtLeast(1)

                Slider(

                    value = displayMs.coerceIn(0, maxMs).toFloat(),

                    onValueChange = { v ->

                        onUserInteract()

                        seeking = true

                        seekPreviewMs = v.toInt()

                    },

                    onValueChangeFinished = {

                        onUserInteract()

                        if (prepared) {

                            runCatching { player.seekTo(seekPreviewMs) }

                            positionMs = seekPreviewMs

                            savePosition(seekPreviewMs)

                        }

                        seeking = false

                    },

                    valueRange = 0f..maxMs.toFloat(),

                    enabled = prepared \&\& durationMs > 0,

                    colors = SliderDefaults.colors(

                        thumbColor = Color.White,

                        activeTrackColor = Color.White,

                        inactiveTrackColor = Color.White.copy(alpha = 0.3f),

                    ),

                )

                Row(

                    Modifier.fillMaxWidth(),

                    verticalAlignment = Alignment.CenterVertically,

                ) {

                    IconButton(

                        enabled = prepared,

                        onClick = {

                            onUserInteract()

                            if (!prepared) return@IconButton

                            if (isPlaying) {

                                pauseAndSave()

                            } else {

                                runCatching {

                                    if (positionMs >= durationMs - 200 \&\& durationMs > 0) {

                                        player.seekTo(0)

                                        positionMs = 0

                                    }

                                    player.start()

                                    isPlaying = true

                                }

                            }

                        },

                    ) {

                        Icon(

                            painterResource(if (isPlaying) R.drawable.ic\_pause else R.drawable.ic\_play),

                            contentDescription = if (isPlaying) "Pause" else "Play",

                            tint = Color.White,

                        )

                    }

                    Text(

                        "${formatVideoTime(displayMs)} / ${formatVideoTime(durationMs)}",

                        color = Color.White,

                        style = MaterialTheme.typography.bodySmall,

                        modifier = Modifier.weight(1f),

                    )

                    IconButton(onClick = onToggleFullscreen) {

                        Icon(

                            painterResource(

                                if (fullscreen) R.drawable.ic\_fullscreen\_exit

                                else R.drawable.ic\_fullscreen,

                            ),

                            contentDescription = if (fullscreen) "Exit fullscreen" else "Fullscreen",

                            tint = Color.White,

                        )

                    }

                }

            }

        }

    }

}



private fun formatVideoTime(ms: Int): String =

    DateUtils.formatElapsedTime((ms.coerceAtLeast(0)) / 1000L)



private fun setAsWallpaper(context: Context, path: String) {

    val file = File(path)

    if (!file.isFile) {

        FileOps.error = "File not found"

        return

    }

    try {

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

        val manager = WallpaperManager.getInstance(context)

        val intent = try {

            manager.getCropAndSetWallpaperIntent(uri)

        } catch (\_: Exception) {

            val mime = mimeType(file.name)

            Intent(Intent.ACTION\_ATTACH\_DATA)

                .setDataAndType(uri, mime)

                .putExtra("mimeType", mime)

                .addFlags(Intent.FLAG\_GRANT\_READ\_URI\_PERMISSION)

        }

        intent.addFlags(Intent.FLAG\_GRANT\_READ\_URI\_PERMISSION)

        context.startActivity(intent)

    } catch (\_: Exception) {

        FileOps.error = "No app can set this image as wallpaper"

    }

}

