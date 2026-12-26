
package io.github.parsainnerd.filemanager



import android.content.Context

import android.widget.Toast

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.Canvas

import androidx.compose.foundation.background

import androidx.compose.foundation.gestures.awaitEachGesture

import androidx.compose.foundation.gestures.calculateZoom

import androidx.compose.foundation.horizontalScroll

import androidx.compose.foundation.layout.*

import androidx.compose.foundation.lazy.LazyColumn

import androidx.compose.foundation.lazy.itemsIndexed

import androidx.compose.foundation.lazy.rememberLazyListState

import androidx.compose.foundation.rememberScrollState

import androidx.compose.foundation.text.BasicTextField

import androidx.compose.foundation.text.KeyboardActions

import androidx.compose.foundation.text.KeyboardOptions

import androidx.compose.foundation.text.selection.DisableSelection

import androidx.compose.foundation.text.selection.SelectionContainer

import androidx.compose.foundation.verticalScroll

import androidx.compose.material3.*

import androidx.compose.runtime.*

import androidx.compose.ui.Alignment

import androidx.compose.ui.Modifier

import androidx.compose.ui.focus.FocusRequester

import androidx.compose.ui.focus.focusRequester

import androidx.compose.ui.geometry.Offset

import androidx.compose.ui.graphics.SolidColor

import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.ui.input.pointer.positionChanged

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.platform.LocalDensity

import androidx.compose.ui.platform.LocalFocusManager

import androidx.compose.ui.res.painterResource

import androidx.compose.ui.text.AnnotatedString

import androidx.compose.ui.text.TextLayoutResult

import androidx.compose.ui.text.TextStyle

import androidx.compose.ui.text.drawText

import androidx.compose.ui.text.font.FontFamily

import androidx.compose.ui.text.input.ImeAction

import androidx.compose.ui.text.input.OffsetMapping

import androidx.compose.ui.text.input.TextFieldValue

import androidx.compose.ui.text.input.TransformedText

import androidx.compose.ui.text.input.VisualTransformation

import androidx.compose.ui.text.rememberTextMeasurer

import androidx.compose.ui.text.style.TextAlign

import androidx.compose.ui.text.style.TextDirection

import androidx.compose.ui.text.style.TextOverflow

import androidx.compose.ui.unit.dp

import androidx.compose.ui.unit.sp

import io.github.parsainnerd.filemanager.core.FileEntry

import java.io.File

import java.nio.ByteBuffer

import java.nio.CharBuffer

import java.nio.charset.CodingErrorAction

import java.nio.file.AtomicMoveNotSupportedException

import java.nio.file.Files

import java.nio.file.StandardCopyOption

import kotlin.math.abs

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.launch

import kotlinx.coroutines.withContext



private const val MAX\_EDIT\_BYTES = 5L * 1024 * 1024

private const val MAX\_VIEW\_BYTES = 15L * 1024 * 1024

private const val MAX\_SEARCH\_MATCHES = 5000

private const val MAX\_UNDO = 60



private data class TextMatch(val line: Int, val col: Int, val offset: Int)



private class LoadedText(

    val text: String,

    val lines: List<String>,

    val useCrLf: Boolean,

    val hasBom: Boolean,

    val readOnlyReason: String?,

)



@OptIn(ExperimentalMaterial3Api::class)

@Composable

fun TextViewerOverlay(session: TextSession, onClose: () -> Unit) {

    val context = LocalContext.current

    val scope = rememberCoroutineScope()

    val focus = LocalFocusManager.current

    val dark = isDarkTheme()

    val ext = remember(session.entry.name) { fileExtension(session.entry.name) }



    var menuOpen by remember { mutableStateOf(false) }

    var detailsOpen by remember { mutableStateOf(false) }

    var unsavedPrompt by remember { mutableStateOf<(() -> Unit)?>(null) }

    var currentMatchIdx by remember { mutableIntStateOf(0) }



    val viewListState = rememberLazyListState()

    val editVScroll = rememberScrollState()

    val editHScroll = rememberScrollState()

    val viewHScroll = rememberScrollState()

    var editLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

    val editorFocus = remember { FocusRequester() }



    val isDirty = session.editing \&\& session.editorValue.text != session.savedText



    // Load file contents once per session.

    LaunchedEffect(session) {

        if (session.loaded) return@LaunchedEffect

        val result = withContext(Dispatchers.IO) { readTextFile(session.entry.path) }

        result.fold(

            onSuccess = { loaded ->

                session.savedText = loaded.text

                session.lines = loaded.lines

                session.editorValue = TextFieldValue(loaded.text)

                session.useCrLf = loaded.useCrLf

                session.hasBom = loaded.hasBom

                session.readOnlyReason = loaded.readOnlyReason

                session.loadError = null

                session.loaded = true

            },

            onFailure = { err ->

                session.loadError = err.message ?: "Cannot read this file"

                session.loaded = true

            },

        )

    }



    fun saveFontSize(next: Float) {

        val clamped = next.coerceIn(10f, 28f)

        session.fontSizeSp = clamped

        context.applicationContext

            .getSharedPreferences("text\_viewer", Context.MODE\_PRIVATE)

            .edit()

            .putFloat("fontSize", clamped)

            .apply()

    }



    fun enterEdit() {

        val reason = session.readOnlyReason

        if (reason != null) {

            Toast.makeText(context, reason, Toast.LENGTH\_LONG).show()

            return

        }

        session.editorValue = TextFieldValue(session.savedText)

        session.undoStack.clear()

        session.redoStack.clear()

        session.editing = true

    }



    fun finishCloseOrLeaveEdit(afterSave: () -> Unit) {

        if (isDirty) {

            unsavedPrompt = afterSave

        } else {

            afterSave()

        }

    }



    fun performSave(then: (() -> Unit)? = null) {

        if (session.saving) return

        val contentToSave = session.editorValue.text

        session.saving = true

        scope.launch {

            val res = withContext(Dispatchers.IO) {

                writeTextAtomically(

                    session.entry.path,

                    contentToSave,

                    session.useCrLf,

                    session.hasBom,

                )

            }

            session.saving = false

            res.fold(

                onSuccess = { updatedFile ->

                    session.savedText = contentToSave

                    session.lines = contentToSave.split('\\n')

                    session.entry = FileEntry(

                        name = updatedFile.name,

                        path = updatedFile.absolutePath,

                        isDir = false,

                        sizeBytes = updatedFile.length().toULong(),

                        modifiedUnixSeconds = updatedFile.lastModified() / 1000L,

                    )

                    FileOps.notifyFileUpdated(updatedFile.absolutePath)

                    Toast.makeText(context, "Saved", Toast.LENGTH\_SHORT).show()

                    then?.invoke()

                },

                onFailure = { err ->

                    FileOps.error = err.message ?: "Failed to save file"

                },

            )

        }

    }



    fun updateEditorValue(next: TextFieldValue) {

        val prev = session.editorValue

        if (next.text != prev.text) {

            session.redoStack.clear()

            val now = System.currentTimeMillis()

            val delta = next.text.length - prev.text.length

            val coalesce = session.undoStack.isNotEmpty() \&\&

                now - session.lastEditMs < 600L \&\&

                abs(delta) <= 2 \&\&

                ((delta >= 0 \&\& session.lastEditDelta >= 0) ||

                    (delta < 0 \&\& session.lastEditDelta < 0))

            if (!coalesce) {

                if (session.undoStack.size >= MAX\_UNDO) session.undoStack.removeAt(0)

                session.undoStack.add(prev)

            }

            session.lastEditMs = now

            session.lastEditDelta = delta

        }

        session.editorValue = next

    }



    fun undo() {

        if (session.undoStack.isEmpty()) return

        session.redoStack.add(session.editorValue)

        session.editorValue = session.undoStack.removeAt(session.undoStack.lastIndex)

    }



    fun redo() {

        if (session.redoStack.isEmpty()) return

        session.undoStack.add(session.editorValue)

        session.editorValue = session.redoStack.removeAt(session.redoStack.lastIndex)

    }



    // Search matches computed over lines (view) or editor buffer (edit).

    val query = if (session.searching) session.searchQuery else ""

    val matches by remember(query, session.editing, session.lines, session.editorValue.text) {

        derivedStateOf {

            if (query.isEmpty()) {

                emptyList()

            } else if (session.editing) {

                findBufferMatches(session.editorValue.text, query)

            } else {

                findLineMatches(session.lines, query)

            }

        }

    }



    LaunchedEffect(matches.size, query) {

        currentMatchIdx = 0

    }



    fun scrollToMatch(idx: Int) {

        val m = matches.getOrNull(idx) ?: return

        scope.launch {

            if (session.editing) {

                val layout = editLayoutResult ?: return@launch

                val vLine = layout.getLineForOffset(m.offset.coerceIn(0, session.editorValue.text.length))

                val y = layout.getLineTop(vLine).toInt()

                editVScroll.animateScrollTo((y - 120).coerceAtLeast(0))

            } else {

                viewListState.animateScrollToItem(m.line)

            }

        }

    }



    fun stepMatch(by: Int) {

        if (matches.isEmpty()) return

        currentMatchIdx = (currentMatchIdx + by + matches.size) % matches.size

        scrollToMatch(currentMatchIdx)

        focus.clearFocus()

    }



    BackHandler {

        when {

            menuOpen -> menuOpen = false

            session.searching -> {

                session.searching = false

                session.searchQuery = ""

            }

            session.editing -> finishCloseOrLeaveEdit {

                session.editing = false

                session.editorValue = TextFieldValue(session.savedText)

            }

            else -> onClose()

        }

    }



    val activeMatch = matches.getOrNull(currentMatchIdx)



    Scaffold(

        contentWindowInsets = WindowInsets.safeDrawing,

        bottomBar = { BottomBars {} },

        topBar = {

            Column {

                TopAppBar(

                    navigationIcon = {

                        TextButton(

                            onClick = {

                                if (session.editing) {

                                    finishCloseOrLeaveEdit {

                                        session.editing = false

                                        session.editorValue = TextFieldValue(session.savedText)

                                    }

                                } else {

                                    onClose()

                                }

                            },

                        ) { Text("Back") }

                    },

                    title = {

                        Text(

                            if (isDirty) "${session.entry.name} *" else session.entry.name,

                            maxLines = 1,

                            overflow = TextOverflow.Ellipsis,

                        )

                    },

                    actions = {

                        if (session.editing) {

                            IconButton(

                                onClick = { undo() },

                                enabled = session.undoStack.isNotEmpty(),

                            ) {

                                Icon(painterResource(R.drawable.ic\_undo), contentDescription = "Undo")

                            }

                            IconButton(

                                onClick = { redo() },

                                enabled = session.redoStack.isNotEmpty(),

                            ) {

                                Icon(painterResource(R.drawable.ic\_redo), contentDescription = "Redo")

                            }

                            IconButton(

                                onClick = { performSave() },

                                enabled = isDirty \&\& !session.saving,

                            ) {

                                Icon(painterResource(R.drawable.ic\_save), contentDescription = "Save")

                            }

                        } else if (session.loaded \&\& session.loadError == null) {

                            IconButton(onClick = { enterEdit() }) {

                                Icon(painterResource(R.drawable.ic\_edit), contentDescription = "Edit")

                            }

                        }

                        ToolbarButton(R.drawable.ic\_search, "Search") {

                            session.searching = !session.searching

                            if (!session.searching) session.searchQuery = ""

                        }

                        Box {

                            ToolbarButton(R.drawable.ic\_action\_more, "More") { menuOpen = true }

                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {

                                DropdownMenuItem(

                                    text = {

                                        Text(if (session.wordWrap) "Word wrap: On" else "Word wrap: Off")

                                    },

                                    onClick = {

                                        menuOpen = false

                                        session.wordWrap = !session.wordWrap

                                    },

                                )

                                DropdownMenuItem(

                                    text = { Text("Font size: Smaller (${session.fontSizeSp.toInt()}sp)") },

                                    onClick = {

                                        menuOpen = false

                                        saveFontSize(session.fontSizeSp - 2f)

                                    },

                                )

                                DropdownMenuItem(

                                    text = { Text("Font size: Larger (${session.fontSizeSp.toInt()}sp)") },

                                    onClick = {

                                        menuOpen = false

                                        saveFontSize(session.fontSizeSp + 2f)

                                    },

                                )

                                DropdownMenuItem(

                                    text = { Text("Share") },

                                    onClick = {

                                        menuOpen = false

                                        shareFiles(context, listOf(session.entry.path))

                                    },

                                )

                                DropdownMenuItem(

                                    text = { Text("Details") },

                                    onClick = {

                                        menuOpen = false

                                        detailsOpen = true

                                    },

                                )

                                DropdownMenuItem(

                                    text = { Text("Open with") },

                                    onClick = {

                                        menuOpen = false

                                        openFile(context, session.entry.path, chooser = true)

                                    },

                                )

                            }

                        }

                    },

                )

                if (session.searching) {

                    val searchFocus = remember { FocusRequester() }

                    LaunchedEffect(Unit) { searchFocus.requestFocus() }

                    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {

                        Row(

                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),

                            verticalAlignment = Alignment.CenterVertically,

                        ) {

                            OutlinedTextField(

                                value = session.searchQuery,

                                onValueChange = { session.searchQuery = it },

                                modifier = Modifier.weight(1f).focusRequester(searchFocus),

                                placeholder = { Text("Find in file") },

                                singleLine = true,

                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),

                                keyboardActions = KeyboardActions(onSearch = {

                                    if (matches.isNotEmpty()) scrollToMatch(currentMatchIdx)

                                    focus.clearFocus()

                                }),

                            )

                            Spacer(Modifier.width(8.dp))

                            val status = when {

                                session.searchQuery.isEmpty() -> ""

                                matches.isEmpty() -> "0/0"

                                else -> "${currentMatchIdx + 1}/${matches.size}"

                            }

                            if (status.isNotEmpty()) {

                                Text(status, style = MaterialTheme.typography.labelMedium)

                            }

                            IconButton(

                                onClick = { stepMatch(-1) },

                                enabled = matches.isNotEmpty(),

                            ) {

                                Icon(painterResource(R.drawable.ic\_arrow\_up), contentDescription = "Previous")

                            }

                            IconButton(

                                onClick = { stepMatch(1) },

                                enabled = matches.isNotEmpty(),

                            ) {

                                Icon(painterResource(R.drawable.ic\_arrow\_down), contentDescription = "Next")

                            }

                            IconButton(

                                onClick = {

                                    session.searching = false

                                    session.searchQuery = ""

                                },

                            ) {

                                Icon(painterResource(R.drawable.ic\_close), contentDescription = "Close search")

                            }

                        }

                    }

                }

                session.readOnlyReason?.let { reason ->

                    if (session.loaded \&\& session.loadError == null) {

                        Surface(

                            color = MaterialTheme.colorScheme.secondaryContainer,

                            modifier = Modifier.fillMaxWidth(),

                        ) {

                            Text(

                                reason,

                                style = MaterialTheme.typography.bodySmall,

                                color = MaterialTheme.colorScheme.onSecondaryContainer,

                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),

                            )

                        }

                    }

                }

            }

        },

    ) { padding ->

        val pinchModifier = Modifier.pointerInput(Unit) {

            awaitEachGesture {

                var event = awaitPointerEvent()

                while (event.changes.any { it.pressed }) {

                    if (event.changes.count { it.pressed } >= 2) {

                        val zoom = event.calculateZoom()

                        if (zoom != 1f) {

                            saveFontSize(session.fontSizeSp * zoom)

                            event.changes.forEach { if (it.positionChanged()) it.consume() }

                        }

                    }

                    event = awaitPointerEvent()

                }

            }

        }



        Box(

            Modifier

                .fillMaxSize()

                .padding(padding)

                .then(pinchModifier),

            contentAlignment = Alignment.Center,

        ) {

            when {

                !session.loaded -> CircularProgressIndicator()

                session.loadError != null -> Text(

                    session.loadError!!,

                    Modifier.padding(32.dp),

                )

                session.editing -> {

                    val gutterColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)

                    val gutterBg = MaterialTheme.colorScheme.surfaceContainerLow

                    val textColor = MaterialTheme.colorScheme.onSurface

                    val cursorColor = MaterialTheme.colorScheme.primary

                    val lineDigits = remember(session.editorValue.text) {

                        (session.editorValue.text.count { it == '\\n' } + 1)

                            .toString().length.coerceAtLeast(2)

                    }

                    val density = LocalDensity.current

                    val gutterWidth = with(density) {

                        ((lineDigits * session.fontSizeSp * 0.65f) + 16f).sp.toDp()

                    }

                    val activeOffset = activeMatch?.offset ?: -1

                    val visualTransformation = remember(

                        session.editorValue.text,

                        ext,

                        dark,

                        query,

                        activeOffset,

                    ) {

                        VisualTransformation { input ->

                            val highlighted = highlightFullBuffer(

                                input.text,

                                ext,

                                dark,

                                query,

                                activeOffset,

                            )

                            TransformedText(highlighted, OffsetMapping.Identity)

                        }

                    }



                    LaunchedEffect(session.editing) {

                        if (session.editing) editorFocus.requestFocus()

                    }



                    BoxWithConstraints(Modifier.fillMaxSize()) {

                        val viewportHeightPx = with(density) { maxHeight.toPx() }

                        Row(

                            Modifier

                                .fillMaxSize()

                                .verticalScroll(editVScroll),

                        ) {

                            LineNumberGutter(

                                text = session.editorValue.text,

                                layoutResult = editLayoutResult,

                                fontSizeSp = session.fontSizeSp,

                                scrollTopPx = editVScroll.value.toFloat(),

                                viewportHeightPx = viewportHeightPx,

                                color = gutterColor,

                                modifier = Modifier

                                    .width(gutterWidth)

                                    .background(gutterBg)

                                    .padding(vertical = 8.dp),

                            )

                            Box(

                                Modifier

                                    .weight(1f)

                                    .then(

                                        if (!session.wordWrap) Modifier.horizontalScroll(editHScroll)

                                        else Modifier,

                                    )

                                    .padding(horizontal = 10.dp, vertical = 8.dp),

                            ) {

                                BasicTextField(

                                    value = session.editorValue,

                                    onValueChange = ::updateEditorValue,

                                    modifier = Modifier

                                        .fillMaxWidth()

                                        .focusRequester(editorFocus),

                                    textStyle = TextStyle(

                                        fontFamily = FontFamily.Monospace,

                                        fontSize = session.fontSizeSp.sp,

                                        lineHeight = (session.fontSizeSp * 1.38f).sp,

                                        color = textColor,

                                        textDirection = TextDirection.Content,

                                    ),

                                    cursorBrush = SolidColor(cursorColor),

                                    visualTransformation = visualTransformation,

                                    onTextLayout = { editLayoutResult = it },

                                )

                            }

                        }

                    }

                }

                else -> {

                    val lineDigits = remember(session.lines.size) {

                        session.lines.size.coerceAtLeast(1).toString().length.coerceAtLeast(2)

                    }

                    val density = LocalDensity.current

                    val gutterWidth = with(density) {

                        ((lineDigits * session.fontSizeSp * 0.65f) + 12f).sp.toDp()

                    }

                    val gutterColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)

                    val textColor = MaterialTheme.colorScheme.onSurface

                    val lineHeight = (session.fontSizeSp * 1.38f).sp



                    BoxWithConstraints(Modifier.fillMaxSize()) {

                        val minWidth = maxWidth

                        val listModifier = if (session.wordWrap) {

                            Modifier.fillMaxSize()

                        } else {

                            Modifier

                                .fillMaxHeight()

                                .widthIn(min = minWidth)

                        }

                        val outerModifier = if (session.wordWrap) {

                            Modifier.fillMaxSize()

                        } else {

                            Modifier.fillMaxSize().horizontalScroll(viewHScroll)

                        }



                        SelectionContainer(outerModifier) {

                            LazyColumn(

                                modifier = listModifier,

                                state = viewListState,

                                contentPadding = PaddingValues(vertical = 8.dp),

                            ) {

                                itemsIndexed(session.lines) { idx, line ->

                                    val activeCol =

                                        if (activeMatch?.line == idx) activeMatch.col else -1

                                    val styled = remember(line, ext, dark, query, activeCol) {

                                        highlightTextLine(line, ext, dark, query, activeCol)

                                    }

                                    Row(

                                        Modifier

                                            .then(

                                                if (session.wordWrap) Modifier.fillMaxWidth()

                                                else Modifier,

                                            )

                                            .padding(end = 12.dp),

                                    ) {

                                        DisableSelection {

                                            Text(

                                                "${idx + 1}",

                                                modifier = Modifier

                                                    .width(gutterWidth)

                                                    .padding(end = 8.dp),

                                                color = gutterColor,

                                                fontFamily = FontFamily.Monospace,

                                                fontSize = session.fontSizeSp.sp,

                                                lineHeight = lineHeight,

                                                textAlign = TextAlign.End,

                                                maxLines = 1,

                                            )

                                        }

                                        Text(

                                            text = styled.ifEmpty { AnnotatedString(" ") },

                                            modifier = if (session.wordWrap) Modifier.weight(1f) else Modifier,

                                            style = TextStyle(

                                                fontFamily = FontFamily.Monospace,

                                                fontSize = session.fontSizeSp.sp,

                                                lineHeight = lineHeight,

                                                color = textColor,

                                                textDirection = TextDirection.Content,

                                            ),

                                            softWrap = session.wordWrap,

                                            overflow = TextOverflow.Visible,

                                        )

                                    }

                                }

                            }

                        }

                    }

                }

            }

        }

    }



    if (detailsOpen) {

        DetailsDialog(session.entry) { detailsOpen = false }

    }



    unsavedPrompt?.let { leaveAction ->

        AlertDialog(

            onDismissRequest = { unsavedPrompt = null },

            title = { Text("Unsaved changes") },

            text = { Text("Save changes to ${session.entry.name} before closing?") },

            confirmButton = {

                TextButton(

                    onClick = {

                        unsavedPrompt = null

                        performSave(then = leaveAction)

                    },

                ) { Text("Save") }

            },

            dismissButton = {

                Row {

                    TextButton(onClick = { unsavedPrompt = null }) { Text("Cancel") }

                    TextButton(

                        onClick = {

                            unsavedPrompt = null

                            leaveAction()

                        },

                    ) { Text("Discard") }

                }

            },

        )

    }

}



@Composable

private fun LineNumberGutter(

    text: String,

    layoutResult: TextLayoutResult?,

    fontSizeSp: Float,

    scrollTopPx: Float,

    viewportHeightPx: Float,

    color: androidx.compose.ui.graphics.Color,

    modifier: Modifier,

) {

    val measurer = rememberTextMeasurer()

    val density = LocalDensity.current

    val lineStarts = remember(text) {

        val list = ArrayList<Int>(64)

        list.add(0)

        for (i in text.indices) {

            if (text\[i] == '\\n') list.add(i + 1)

        }

        list.toIntArray()

    }

    val heightDp = with(density) { (layoutResult?.size?.height ?: 0).toDp() }

    val numStyle = TextStyle(

        fontFamily = FontFamily.Monospace,

        fontSize = fontSizeSp.sp,

        color = color,

    )



    Canvas(modifier.height(heightDp)) {

        val layout = layoutResult ?: return@Canvas

        val totalVisual = layout.lineCount

        if (totalVisual == 0 || lineStarts.isEmpty()) return@Canvas

        val layoutLen = layout.layoutInput.text.length

        val firstV = layout.getLineForVerticalPosition(

            (scrollTopPx - 40f).coerceAtLeast(0f),

        )

        val lastV = layout.getLineForVerticalPosition(

            (scrollTopPx + viewportHeightPx + 40f).coerceAtLeast(0f),

        )

        val firstChar = layout.getLineStart(firstV)

        val lastChar = layout.getLineEnd(lastV)



        // Binary search for first logical line near firstChar.

        var lo = 0

        var hi = lineStarts.lastIndex

        while (lo < hi) {

            val mid = (lo + hi + 1) / 2

            if (lineStarts\[mid] <= firstChar) lo = mid else hi = mid - 1

        }



        for (logicalIdx in lo until lineStarts.size) {

            val offset = lineStarts\[logicalIdx]

            if (offset > lastChar) break

            val safeOffset = offset.coerceIn(0, layoutLen)

            val vLine = layout.getLineForOffset(safeOffset)

            val top = layout.getLineTop(vLine)

            val label = (logicalIdx + 1).toString()

            val measured = measurer.measure(label, numStyle)

            val x = (size.width - measured.size.width - 8.dp.toPx()).coerceAtLeast(0f)

            drawText(measured, topLeft = Offset(x, top))

        }

    }

}



private fun findLineMatches(lines: List<String>, query: String): List<TextMatch> {

    if (query.isEmpty()) return emptyList()

    val out = ArrayList<TextMatch>()

    for (lineIdx in lines.indices) {

        val line = lines\[lineIdx]

        var from = 0

        while (from <= line.length - query.length) {

            val col = line.indexOf(query, from, ignoreCase = true)

            if (col < 0) break

            out.add(TextMatch(lineIdx, col, 0))

            if (out.size >= MAX\_SEARCH\_MATCHES) return out

            from = col + query.length.coerceAtLeast(1)

        }

    }

    return out

}



private fun findBufferMatches(text: String, query: String): List<TextMatch> {

    if (query.isEmpty()) return emptyList()

    val out = ArrayList<TextMatch>()

    var from = 0

    while (from <= text.length - query.length) {

        val pos = text.indexOf(query, from, ignoreCase = true)

        if (pos < 0) break

        out.add(TextMatch(0, 0, pos))

        if (out.size >= MAX\_SEARCH\_MATCHES) return out

        from = pos + query.length.coerceAtLeast(1)

    }

    return out

}



private fun readTextFile(path: String): Result<LoadedText> = runCatching {

    val file = File(path)

    check(file.isFile) { "File not found" }

    val length = file.length()

    val truncated = length > MAX\_VIEW\_BYTES

    val toRead = minOf(length, MAX\_VIEW\_BYTES).toInt()

    val bytes = ByteArray(toRead)

    file.inputStream().use { input ->

        var total = 0

        while (total < toRead) {

            val n = input.read(bytes, total, toRead - total)

            if (n <= 0) break

            total += n

        }

        val actual = if (total == toRead) bytes else bytes.copyOf(total)

        val hasBom = actual.size >= 3 \&\&

            actual\[0] == 0xEF.toByte() \&\&

            actual\[1] == 0xBB.toByte() \&\&

            actual\[2] == 0xBF.toByte()

        val payloadOffset = if (hasBom) 3 else 0

        val payloadLen = actual.size - payloadOffset



        var invalidUtf8 = false

        val raw = if (payloadLen == 0) {

            ""

        } else {

            val decoder = Charsets.UTF\_8.newDecoder()

                .onMalformedInput(CodingErrorAction.REPORT)

                .onUnmappableCharacter(CodingErrorAction.REPORT)

            val out = CharBuffer.allocate(payloadLen)

            val res = decoder.decode(

                ByteBuffer.wrap(actual, payloadOffset, payloadLen),

                out,

                !truncated,

            )

            if (res.isError) {

                invalidUtf8 = true

                String(actual, payloadOffset, payloadLen, Charsets.UTF\_8)

            } else {

                out.flip()

                out.toString()

            }

        }



        val useCrLf = raw.contains("\\r\\n")

        val normalized = if (useCrLf) raw.replace("\\r\\n", "\\n") else raw

        val readOnlyReason = when {

            truncated -> "Large file (> 15 MB) — showing first 15 MB (view-only)"

            length > MAX\_EDIT\_BYTES -> "Large file (> 5 MB) — view-only"

            invalidUtf8 -> "Not valid UTF-8 — view-only"

            !file.canWrite() -> "Read-only file"

            else -> null

        }

        LoadedText(

            text = normalized,

            lines = normalized.split('\\n'),

            useCrLf = useCrLf,

            hasBom = hasBom,

            readOnlyReason = readOnlyReason,

        )

    }

}



private fun writeTextAtomically(

    path: String,

    text: String,

    useCrLf: Boolean,

    hasBom: Boolean,

): Result<File> = runCatching {

    val target = File(path)

    val parent = target.parentFile ?: error("Missing parent folder")

    val body = if (useCrLf) text.replace("\\n", "\\r\\n") else text

    val payload = body.toByteArray(Charsets.UTF\_8)

    val temp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")

    try {

        temp.outputStream().use { out ->

            if (hasBom) {

                out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))

            }

            out.write(payload)

            out.flush()

            out.fd.sync()

        }

        try {

            Files.move(

                temp.toPath(),

                target.toPath(),

                StandardCopyOption.REPLACE\_EXISTING,

                StandardCopyOption.ATOMIC\_MOVE,

            )

        } catch (\_: AtomicMoveNotSupportedException) {

            Files.move(

                temp.toPath(),

                target.toPath(),

                StandardCopyOption.REPLACE\_EXISTING,

            )

        }

        target

    } finally {

        if (temp.exists()) temp.delete()

    }

}

