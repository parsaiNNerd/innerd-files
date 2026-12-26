package io.github.parsainnerd.filemanager

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

private val keywords = setOf(
    "fun", "val", "var", "class", "object", "interface", "enum", "data", "sealed",
    "return", "if", "else", "when", "for", "while", "do", "break", "continue",
    "try", "catch", "finally", "throw", "import", "package", "private", "public",
    "protected", "internal", "override", "suspend", "true", "false", "null", "this",
    "super", "in", "is", "as", "fn", "let", "mut", "pub", "struct", "impl", "match",
    "mod", "use", "const", "static", "async", "await", "def", "elif", "from", "None",
    "True", "False", "function", "export", "default", "new", "void", "int", "long",
    "float", "double", "boolean", "char", "String",
)

fun highlightText(
    source: String,
    extension: String,
    dark: Boolean,
    matches: List<IntRange>,
    activeMatch: Int,
): AnnotatedString = buildAnnotatedString {
    append(source)
    val kwColor = if (dark) Color(0xFFCF8E6D) else Color(0xFF0033B3)
    val strColor = if (dark) Color(0xFF6AAB73) else Color(0xFF067D17)
    val numColor = if (dark) Color(0xFF2AACB8) else Color(0xFF1750EB)
    val commentColor = if (dark) Color(0xFF7A7E85) else Color(0xFF8C8C8C)
    val tagColor = if (dark) Color(0xFFD5B778) else Color(0xFF0033B3)
    val matchBg = Color(0xFFFFEB3B).copy(alpha = if (dark) 0.35f else 0.55f)
    val activeBg = Color(0xFFFF9800).copy(alpha = if (dark) 0.65f else 0.75f)

    val ext = extension.lowercase()
    val highlightCode = ext in setOf(
        "kt", "kts", "java", "rs", "py", "js", "mjs", "ts", "tsx", "jsx",
        "c", "h", "cpp", "hpp", "cc", "go", "sh", "bash", "zsh", "json", "sql",
        "gradle", "toml", "yaml", "yml",
    )
    val highlightMarkup = ext in setOf("xml", "html", "htm")

    if (highlightCode) {
        var i = 0
        val n = source.length
        while (i < n) {
            val ch = source[i]
            when {
                ch == '/' && i + 1 < n && source[i + 1] == '/' -> {
                    val end = source.indexOf('\n', i).let { if (it < 0) n else it }
                    addStyle(SpanStyle(color = commentColor), i, end)
                    i = end
                }
                ch == '/' && i + 1 < n && source[i + 1] == '*' -> {
                    val end = source.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    addStyle(SpanStyle(color = commentColor), i, end)
                    i = end
                }
                ch == '#' && (ext == "py" || ext == "sh" || ext == "bash" || ext == "zsh" || ext == "toml" || ext == "yaml" || ext == "yml") -> {
                    val end = source.indexOf('\n', i).let { if (it < 0) n else it }
                    addStyle(SpanStyle(color = commentColor), i, end)
                    i = end
                }
                ch == '"' || ch == '\'' -> {
                    val quote = ch
                    var j = i + 1
                    while (j < n) {
                        val c = source[j]
                        if (c == '\\' && j + 1 < n) {
                            j += 2
                        } else if (c == quote || c == '\n') {
                            if (c == quote) j++
                            break
                        } else {
                            j++
                        }
                    }
                    addStyle(SpanStyle(color = strColor), i, j.coerceAtMost(n))
                    i = j
                }
                ch.isDigit() -> {
                    var j = i + 1
                    while (j < n && (source[j].isLetterOrDigit() || source[j] == '.' || source[j] == '_')) j++
                    addStyle(SpanStyle(color = numColor), i, j)
                    i = j
                }
                ch.isLetter() || ch == '_' -> {
                    var j = i + 1
                    while (j < n && (source[j].isLetterOrDigit() || source[j] == '_')) j++
                    val word = source.substring(i, j)
                    if (word in keywords) {
                        addStyle(SpanStyle(color = kwColor, fontWeight = FontWeight.Medium), i, j)
                    }
                    i = j
                }
                else -> i++
            }
        }
    } else if (highlightMarkup) {
        var i = 0
        val n = source.length
        while (i < n) {
            val ch = source[i]
            when {
                ch == '<' && source.startsWith("<!--", i) -> {
                    val end = source.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
                    addStyle(SpanStyle(color = commentColor), i, end)
                    i = end
                }
                ch == '<' -> {
                    val end = source.indexOf('>', i + 1).let { if (it < 0) n else it + 1 }
                    addStyle(SpanStyle(color = tagColor), i, end)
                    i = end
                }
                ch == '"' -> {
                    val end = source.indexOf('"', i + 1).let { if (it < 0) n else it + 1 }
                    addStyle(SpanStyle(color = strColor), i, end)
                    i = end
                }
                else -> i++
            }
        }
    }

    matches.forEachIndexed { idx, range ->
        if (range.first >= 0 && range.last < source.length) {
            addStyle(
                SpanStyle(background = if (idx == activeMatch) activeBg else matchBg),
                range.first,
                range.last + 1,
            )
        }
    }
}
