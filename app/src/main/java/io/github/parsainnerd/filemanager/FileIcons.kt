package io.github.parsainnerd.filemanager

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/** The icon of a file type, with one color for light and one for dark. */
enum class FileType(
    val icon: Int,
    private val onLight: Long,
    private val onDark: Long,
    private val extensions: Set<String>,
) {
    PDF(R.drawable.ic_type_pdf, 0xFFD32F2F, 0xFFEF9A9A, setOf("pdf")),
    DOCUMENT(
        R.drawable.ic_type_document, 0xFF1565C0, 0xFF90CAF9,
        setOf("doc", "docx", "odt", "rtf", "epub"),
    ),
    SHEET(R.drawable.ic_type_sheet, 0xFF2E7D32, 0xFFA5D6A7, setOf("xls", "xlsx", "ods", "csv")),
    SLIDES(R.drawable.ic_type_slides, 0xFFE65100, 0xFFFFB74D, setOf("ppt", "pptx", "odp")),
    ARCHIVE(
        R.drawable.ic_type_archive, 0xFFB26A00, 0xFFFFD54F,
        setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst"),
    ),
    AUDIO(
        R.drawable.ic_type_audio, 0xFF7B1FA2, 0xFFCE93D8,
        setOf("mp3", "m4a", "flac", "ogg", "wav", "aac", "opus", "amr"),
    ),
    VIDEO(
        R.drawable.ic_type_video, 0xFFC2185B, 0xFFF48FB1,
        setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v"),
    ),
    IMAGE(
        R.drawable.ic_type_image, 0xFF388E3C, 0xFF81C784,
        setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "svg"),
    ),
    APK(R.drawable.ic_type_apk, 0xFF2E7D32, 0xFF9CCC65, setOf("apk")),
    TEXT(
        R.drawable.ic_type_text, 0xFF616161, 0xFFBDBDBD,
        setOf(
            "txt", "md", "log", "json", "xml", "html", "htm", "ini", "cfg", "yml", "yaml",
            "toml", "kt", "java", "rs", "py", "js", "css", "c", "cpp", "h", "sh",
        ),
    ),
    UNKNOWN(R.drawable.ic_type_unknown, 0xFF616161, 0xFFBDBDBD, emptySet());

    fun color(dark: Boolean) = Color(if (dark) onDark else onLight)

    companion object {
        fun of(name: String): FileType {
            val extension = name.substringAfterLast('.', "").lowercase()
            return values().firstOrNull { extension in it.extensions } ?: UNKNOWN
        }
    }
}

@Composable
fun isDarkTheme(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

/** A folder, or the icon of the file's type on a soft rounded background. */
@Composable
fun FileIcon(name: String, isDir: Boolean, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (isDir) {
            Image(
                painterResource(R.drawable.ic_folder),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(0.92f),
            )
        } else {
            val type = FileType.of(name)
            val dark = isDarkTheme()
            val color = type.color(dark)
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        color.copy(alpha = if (dark) 0.2f else 0.13f),
                        RoundedCornerShape(12.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(type.icon),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(0.58f),
                    tint = color,
                )
            }
        }
    }
}
