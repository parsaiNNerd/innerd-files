package io.github.parsainnerd.filemanager

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.github.parsainnerd.filemanager.core.PdfBox
import io.github.parsainnerd.filemanager.core.PdfDocument
import io.github.parsainnerd.filemanager.core.PdfSize
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_ZOOM = 5f
private const val TILE = 512
private const val BASE_PIXELS = 4_000_000f

/** A rectangle of a page scaled to [fullWidth] by [fullHeight] pixels. */
private data class Part(
    val page: Int,
    val fullWidth: Int,
    val fullHeight: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/**
 * Where the pages are. [x] and [y] are the top left of the view inside the
 * zoomed document, in pixels.
 */
class PdfViewport(private val sizes: List<PdfSize>, private val gap: Float) {
    var width by mutableFloatStateOf(0f)
    var height by mutableFloatStateOf(0f)

    /** Room kept free for the bars at the two ends of the document. */
    var topRoom = 0f
    var bottomRoom = 0f
    var zoom by mutableFloatStateOf(1f)
        private set
    var x by mutableFloatStateOf(0f)
        private set
    var y by mutableFloatStateOf(0f)
        private set
    var moving by mutableStateOf(false)

    /** Height of all pages above page i, for a width of 1. */
    private val above = FloatArray(sizes.size + 1).also {
        sizes.forEachIndexed { i, s -> it[i + 1] = it[i] + s.height / s.width }
    }

    fun pageWidth() = width * zoom
    fun pageTop(i: Int) = above[i] * pageWidth() + i * gap * zoom
    fun pageHeight(i: Int) = sizes[i].height / sizes[i].width * pageWidth()

    fun pageAt(documentY: Float): Int {
        var low = 0
        var high = sizes.lastIndex
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (pageTop(middle) <= documentY) low = middle else high = middle - 1
        }
        return low
    }

    /** The page in the middle of the view. */
    fun current() = pageAt(y + height / 2)

    fun visible(): IntRange = pageAt(y)..pageAt(y + height)

    fun moveTo(nextX: Float, nextY: Float) {
        if (width <= 0f) return
        x = nextX.coerceIn(0f, max(0f, pageWidth() - width))
        val end = pageTop(sizes.lastIndex) + pageHeight(sizes.lastIndex) + bottomRoom - height
        y = nextY.coerceIn(-topRoom, max(-topRoom, end))
    }

    /** Zooms so that what is under [focus] stays under it. */
    fun zoomTo(next: Float, focus: Offset) {
        val page = pageAt(y + focus.y)
        val within = (y + focus.y - pageTop(page)) / pageHeight(page)
        val across = (x + focus.x) / pageWidth()
        zoom = next.coerceIn(1f, MAX_ZOOM)
        moveTo(
            across * pageWidth() - focus.x,
            pageTop(page) + within * pageHeight(page) - focus.y,
        )
    }

    fun goTo(page: Int, within: Float = 0f) {
        val i = page.coerceIn(0, sizes.lastIndex)
        val room = if (within == 0f) topRoom else 0f
        moveTo(x, pageTop(i) + within * pageHeight(i) - room)
    }

    /** Brings a place on a page into view. */
    fun show(page: Int, box: PdfBox) {
        moveTo(
            (box.left + box.right) / 2 * pageWidth() - width / 2,
            pageTop(page) + box.top * pageHeight(page) - height / 3,
        )
    }

    /** The page and the place on it (0..1) under a point of the view. */
    fun locate(point: Offset): Pair<Int, Offset> {
        val page = pageAt(y + point.y)
        return page to Offset(
            (x + point.x) / pageWidth(),
            (y + point.y - pageTop(page)) / pageHeight(page),
        )
    }

    private fun base(page: Int): Part {
        val s = sizes[page]
        val w = min(width, sqrt(BASE_PIXELS * s.width / s.height)).toInt().coerceAtLeast(1)
        val h = (w * s.height / s.width).toInt().coerceIn(1, 7900)
        return Part(page, w, h, 0, 0, w, h)
    }

    private fun tiles(page: Int): List<Part> {
        val w = pageWidth().roundToInt()
        val h = pageHeight(page).roundToInt()
        if (w <= base(page).width + 1) return emptyList()
        val left = x.toInt().coerceAtLeast(0)
        val top = (y - pageTop(page)).toInt().coerceAtLeast(0)
        val right = min(w, (x + width).toInt())
        val bottom = min(h, (y + height - pageTop(page)).toInt())
        if (right <= left || bottom <= top) return emptyList()
        return (top / TILE..(bottom - 1) / TILE).flatMap { row ->
            (left / TILE..(right - 1) / TILE).map { column ->
                val tx = column * TILE
                val ty = row * TILE
                Part(page, w, h, tx, ty, min(TILE, w - tx), min(TILE, h - ty))
            }
        }
    }

    /** Everything worth rendering now, most urgent first. */
    internal fun wanted(): List<Any> {
        if (width <= 0f || height <= 0f) return emptyList()
        val shown = visible()
        val list = mutableListOf<Any>()
        shown.forEach { list.add(base(it)) }
        // No sharp tiles while fingers are still changing the view.
        if (!moving) shown.forEach { list.addAll(tiles(it)) }
        if (shown.last < sizes.lastIndex) list.add(base(shown.last + 1))
        if (shown.first > 0) list.add(base(shown.first - 1))
        return list
    }

    internal fun baseKey(page: Int): Any = base(page)
    internal fun tileKeys(page: Int): List<Any> = tiles(page)
}

/** Rendered bitmaps, limited by their total size. */
class PdfRenderer(private val document: PdfDocument) {
    private val cache = object : LruCache<Any, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 3).coerceAtMost(192L * 1024 * 1024).toInt(),
    ) {
        override fun sizeOf(key: Any, value: Bitmap) = value.allocationByteCount
    }
    private val failed = HashSet<Any>()

    /** Changes when a bitmap arrives, so the pages are drawn again. */
    var version by mutableIntStateOf(0)
        private set

    fun get(key: Any): Bitmap? = cache.get(key)

    suspend fun run(viewport: PdfViewport) {
        snapshotFlow { viewport.wanted() }.collectLatest { wanted ->
            for (key in wanted) {
                if (cache.get(key) != null || key in failed) continue
                // Counted inside: a finished bitmap is drawn even if the view moved on.
                withContext(Dispatchers.Default) {
                    render(key)
                    version++
                }
            }
        }
    }

    private fun render(key: Any) {
        val part = key as? Part ?: return
        try {
            val bytes = document.render(
                part.page, part.fullWidth, part.fullHeight,
                part.x, part.y, part.width, part.height,
            )
            val bitmap = Bitmap.createBitmap(part.width, part.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
            cache.put(key, bitmap)
        } catch (e: OutOfMemoryError) {
            cache.evictAll()
            failed.add(key)
        } catch (e: Exception) {
            failed.add(key)
        }
    }
}

class PdfMark(val page: Int, val boxes: List<PdfBox>, val color: Color)

private val invert = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)

/** Draws the visible pages and handles scroll, fling, pinch, taps and selection. */
@Composable
fun PdfPagesView(
    viewport: PdfViewport,
    renderer: PdfRenderer,
    dark: Boolean,
    marks: List<PdfMark>,
    onTap: () -> Unit,
    onSelect: (page: Int, at: Offset, start: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val tap by rememberUpdatedState(onTap)
    val select by rememberUpdatedState(onSelect)
    LaunchedEffect(renderer, viewport) { renderer.run(viewport) }

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged {
                // Stay on the same place when the width changes (rotation).
                val ready = viewport.width > 0f
                val page = if (ready) viewport.current() else 0
                viewport.width = it.width.toFloat()
                viewport.height = it.height.toFloat()
                if (ready) viewport.goTo(page) else viewport.moveTo(viewport.x, viewport.y)
            }
            .pointerInput(viewport) {
                var motion: Job? = null
                var lastTap = 0L
                var lastPlace = Offset.Zero
                var pendingTap: Job? = null
                val decay = splineBasedDecay<Float>(density)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    motion?.cancel()
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var moved = false
                    var pinched = false
                    var total = Offset.Zero
                    var upTime = down.uptimeMillis
                    // Held still long enough: select text.
                    var held = false
                    try {
                        withTimeout(viewConfiguration.longPressTimeoutMillis) {
                            while (true) {
                                val event = awaitPointerEvent()
                                val first = event.changes.first()
                                total = first.position - down.position
                                upTime = first.uptimeMillis
                                if (event.changes.size > 1 || !first.pressed ||
                                    total.getDistance() > viewConfiguration.touchSlop
                                ) {
                                    break
                                }
                            }
                        }
                    } catch (e: PointerEventTimeoutCancellationException) {
                        held = true
                    }
                    if (held) {
                        val start = viewport.locate(down.position)
                        select(start.first, start.second, true)
                        while (true) {
                            val event = awaitPointerEvent()
                            val first = event.changes.first()
                            event.changes.forEach { it.consume() }
                            if (!first.pressed) break
                            val at = viewport.locate(first.position)
                            select(at.first, at.second, false)
                        }
                        viewport.moving = false
                        return@awaitEachGesture
                    }
                    var event = currentEvent
                    while (event.changes.any { it.pressed }) {
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        if (event.changes.count { it.pressed } > 1) pinched = true
                        if (moved || pinched ||
                            total.getDistance() > viewConfiguration.touchSlop
                        ) {
                            moved = true
                            viewport.moving = true
                            if (zoom != 1f) {
                                viewport.zoomTo(
                                    viewport.zoom * zoom,
                                    event.calculateCentroid(useCurrent = false),
                                )
                            }
                            viewport.moveTo(viewport.x - pan.x, viewport.y - pan.y)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                        event = awaitPointerEvent()
                        val first = event.changes.first()
                        total = first.position - down.position
                        upTime = first.uptimeMillis
                        if (!pinched) tracker.addPosition(first.uptimeMillis, first.position)
                    }
                    if (moved) {
                        val speed = tracker.calculateVelocity()
                        if (pinched || abs(speed.x) + abs(speed.y) < 100f) {
                            viewport.moving = false
                        } else {
                            motion = scope.launch {
                                launch { fling(decay, speed.x) { d -> viewport.moveTo(viewport.x - d, viewport.y) } }
                                launch { fling(decay, speed.y) { d -> viewport.moveTo(viewport.x, viewport.y - d) } }
                            }.also { job ->
                                job.invokeOnCompletion { if (!job.isCancelled) viewport.moving = false }
                            }
                        }
                    } else {
                        viewport.moving = false
                        val twice = upTime - lastTap < viewConfiguration.doubleTapTimeoutMillis &&
                            (down.position - lastPlace).getDistance() < viewConfiguration.touchSlop * 4
                        if (twice) {
                            pendingTap?.cancel()
                            lastTap = 0L
                            motion = scope.launch { zoomSmoothly(viewport, down.position) }
                        } else {
                            lastTap = upTime
                            lastPlace = down.position
                            val wait = viewConfiguration.doubleTapTimeoutMillis
                            pendingTap = scope.launch {
                                kotlinx.coroutines.delay(wait)
                                tap()
                            }
                        }
                    }
                }
            },
    ) {
        renderer.version // Read, so that new bitmaps are drawn.
        if (viewport.width <= 0f) return@Canvas
        val filter = if (dark) invert else null
        val paper = if (dark) Color.Black else Color.White
        for (page in viewport.visible()) {
            val left = -viewport.x
            val top = viewport.pageTop(page) - viewport.y
            val w = viewport.pageWidth()
            val h = viewport.pageHeight(page)
            drawRect(paper, Offset(left, top), Size(w, h))
            renderer.get(viewport.baseKey(page))?.let {
                drawImage(
                    it.asImageBitmap(),
                    dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                    dstSize = IntSize(w.roundToInt(), h.roundToInt()),
                    colorFilter = filter,
                )
            }
            viewport.tileKeys(page).forEach { key ->
                val bitmap = renderer.get(key) ?: return@forEach
                drawTile(key, bitmap, left, top, filter)
            }
            marks.filter { it.page == page }.forEach { mark ->
                mark.boxes.forEach { box ->
                    drawRect(
                        mark.color,
                        Offset(left + box.left * w, top + box.top * h),
                        Size((box.right - box.left) * w, (box.bottom - box.top) * h),
                        blendMode = if (dark) BlendMode.Screen else BlendMode.Multiply,
                    )
                }
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTile(
    key: Any,
    bitmap: Bitmap,
    left: Float,
    top: Float,
    filter: ColorFilter?,
) {
    val part = key as? Part ?: return
    drawImage(
        bitmap.asImageBitmap(),
        dstOffset = IntOffset(left.roundToInt() + part.x, top.roundToInt() + part.y),
        dstSize = IntSize(part.width, part.height),
        colorFilter = filter,
    )
}

private suspend fun fling(
    decay: androidx.compose.animation.core.DecayAnimationSpec<Float>,
    velocity: Float,
    move: (Float) -> Unit,
) {
    var last = 0f
    AnimationState(initialValue = 0f, initialVelocity = velocity).animateDecay(decay) {
        move(value - last)
        last = value
    }
}

private suspend fun CoroutineScope.zoomSmoothly(viewport: PdfViewport, focus: Offset) {
    val target = if (viewport.zoom > 1.05f) 1f else 2.5f
    viewport.moving = true
    AnimationState(initialValue = viewport.zoom).animateTo(target, tween(220)) {
        viewport.zoomTo(value, focus)
    }
    viewport.moving = false
}
