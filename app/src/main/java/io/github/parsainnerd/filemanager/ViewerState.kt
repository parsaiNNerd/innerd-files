
package io.github.parsainnerd.filemanager



import android.app.Activity

import android.content.Context

import android.content.ContextWrapper

import androidx.compose.runtime.getValue

import androidx.compose.runtime.mutableFloatStateOf

import androidx.compose.runtime.mutableIntStateOf

import androidx.compose.runtime.mutableStateListOf

import androidx.compose.runtime.mutableStateOf

import androidx.compose.runtime.setValue

import androidx.compose.ui.text.input.TextFieldValue

import io.github.parsainnerd.filemanager.core.FileEntry

import java.io.File

import java.nio.ByteBuffer

import java.nio.CharBuffer

import java.nio.charset.CodingErrorAction



val IMAGE\_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

val VIDEO\_EXTENSIONS = setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")

val TEXT\_EXTENSIONS = setOf(

    "txt", "md", "log", "json", "xml", "html", "htm", "csv", "tsv",

    "ini", "cfg", "conf", "properties", "yml", "yaml", "toml",

    "kt", "kts", "java", "rs", "py", "js", "ts", "jsx", "tsx",

    "css", "scss", "c", "cpp", "cc", "h", "hpp",

    "sh", "bash", "zsh", "bat", "ps1", "sql", "gradle", "pro",

    "gitignore", "env",

)



fun fileExtension(name: String): String = name.substringAfterLast('.', "").lowercase()



fun isImageFile(name: String): Boolean = fileExtension(name) in IMAGE\_EXTENSIONS



fun isVideoFile(name: String): Boolean = fileExtension(name) in VIDEO\_EXTENSIONS



fun isMediaFile(name: String): Boolean = isImageFile(name) || isVideoFile(name)



fun isTextExtension(name: String): Boolean = fileExtension(name) in TEXT\_EXTENSIONS



/** Files without an extension, including single-dot dotfiles like ".bashrc". */

fun isExtensionless(name: String): Boolean =

    '.' !in name || (name.startsWith('.') \&\& '.' !in name.drop(1))



/**

 * Checks the first 4 KB to tell plain UTF-8 text from binary files.

 * Blocking; call off the UI thread.

 */

fun isPlainTextFile(path: String): Boolean = runCatching {

    val file = File(path)

    if (!file.isFile) return@runCatching false

    val buf = ByteArray(4096)

    val len = file.inputStream().use { input ->

        var total = 0

        while (total < buf.size) {

            val n = input.read(buf, total, buf.size - total)

            if (n <= 0) break

            total += n

        }

        total

    }

    if (len == 0) return@runCatching true

    for (i in 0 until len) {

        val b = buf\[i].toInt() and 0xFF

        if (b == 0) return@runCatching false

        if (b < 0x20 \&\& b != 0x09 \&\& b != 0x0A \&\& b != 0x0D \&\& b != 0x0C) {

            return@runCatching false

        }

    }

    val decoder = Charsets.UTF\_8.newDecoder()

        .onMalformedInput(CodingErrorAction.REPORT)

        .onUnmappableCharacter(CodingErrorAction.REPORT)

    val endOfInput = file.length() <= buf.size

    val result = decoder.decode(

        ByteBuffer.wrap(buf, 0, len),

        CharBuffer.allocate(len),

        endOfInput,

    )

    !result.isError

}.getOrDefault(false)



tailrec fun Context.findActivity(): Activity? = when (this) {

    is Activity -> this

    is ContextWrapper -> baseContext.findActivity()

    else -> null

}



class MediaSession(initialItems: List<FileEntry>, initialIndex: Int) {

    val items = mutableStateListOf<FileEntry>().apply { addAll(initialItems) }

    var index by mutableIntStateOf(

        initialIndex.coerceIn(0, (initialItems.size - 1).coerceAtLeast(0)),

    )

    var fullscreen by mutableStateOf(false)

}



class TextSession(entry: FileEntry, initialFontSize: Float) {

    var entry by mutableStateOf(entry)

    var loaded by mutableStateOf(false)

    var loadError by mutableStateOf<String?>(null)

    var savedText by mutableStateOf("")

    var lines by mutableStateOf<List<String>>(emptyList())

    var editorValue by mutableStateOf(TextFieldValue(""))

    var editing by mutableStateOf(false)

    var saving by mutableStateOf(false)

    var wordWrap by mutableStateOf(true)

    var fontSizeSp by mutableFloatStateOf(initialFontSize)

    var useCrLf by mutableStateOf(false)

    var hasBom by mutableStateOf(false)

    var readOnlyReason by mutableStateOf<String?>(null)

    var searching by mutableStateOf(false)

    var searchQuery by mutableStateOf("")

    val undoStack = mutableStateListOf<TextFieldValue>()

    val redoStack = mutableStateListOf<TextFieldValue>()

    var lastEditMs = 0L

    var lastEditDelta = 0

}



/**

 * Holds active viewer sessions outside MainActivity so rotation and fullscreen

 * orientation changes keep the playlist, current page, and unsaved edits.

 */

object ViewerState {

    var media by mutableStateOf<MediaSession?>(null)

        private set

    var text by mutableStateOf<TextSession?>(null)

        private set



    fun openMedia(target: FileEntry, list: List<FileEntry>) {

        val mediaItems = list.filter { !it.isDir \&\& isMediaFile(it.name) }

        val items = mediaItems.ifEmpty { listOf(target) }

        val idx = items.indexOfFirst { it.path == target.path }.coerceAtLeast(0)

        text = null

        media = MediaSession(items, idx)

    }



    fun openText(context: Context, entry: FileEntry) {

        val savedSize = context.applicationContext

            .getSharedPreferences("text\_viewer", Context.MODE\_PRIVATE)

            .getFloat("fontSize", 14f)

            .coerceIn(10f, 28f)

        media = null

        text = TextSession(entry, savedSize)

    }



    fun closeMedia() {

        media = null

    }



    fun closeText() {

        text = null

    }

}

