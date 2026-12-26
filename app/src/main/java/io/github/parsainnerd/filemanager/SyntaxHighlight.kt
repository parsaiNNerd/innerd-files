
package io.github.parsainnerd.filemanager



import androidx.compose.ui.graphics.Color

import androidx.compose.ui.text.AnnotatedString

import androidx.compose.ui.text.SpanStyle

import androidx.compose.ui.text.buildAnnotatedString



private val codeKeywords = mapOf(

    "kt" to setOf(

        "package", "import", "class", "interface", "object", "fun", "val", "var",

        "if", "else", "when", "for", "while", "do", "return", "break", "continue",

        "true", "false", "null", "is", "in", "as", "try", "catch", "finally",

        "throw", "private", "public", "internal", "protected", "override", "open",

        "data", "sealed", "enum", "companion", "suspend", "inline", "this", "super",

    ),

    "java" to setOf(

        "package", "import", "class", "interface", "enum", "void", "int", "long",

        "boolean", "float", "double", "String", "if", "else", "switch", "case",

        "for", "while", "return", "break", "continue", "true", "false", "null",

        "new", "try", "catch", "finally", "throw", "throws", "private", "public",

        "protected", "static", "final", "abstract", "extends", "implements", "this",

    ),

    "rs" to setOf(

        "use", "mod", "pub", "fn", "let", "mut", "const", "static", "struct",

        "enum", "trait", "impl", "for", "in", "while", "loop", "if", "else",

        "match", "return", "break", "continue", "true", "false", "Some", "None",

        "Ok", "Err", "self", "Self", "super", "crate", "async", "await", "unsafe",

    ),

    "py" to setOf(

        "import", "from", "as", "def", "class", "if", "elif", "else", "for",

        "in", "while", "return", "break", "continue", "pass", "True", "False",

        "None", "try", "except", "finally", "raise", "with", "yield", "lambda",

        "and", "or", "not", "is", "async", "await", "self",

    ),

    "js" to setOf(

        "import", "export", "from", "function", "const", "let", "var", "class",

        "if", "else", "switch", "case", "for", "while", "return", "break",

        "continue", "true", "false", "null", "undefined", "new", "try", "catch",

        "finally", "throw", "async", "await", "this", "typeof", "of", "in",

    ),

    "c" to setOf(

        "include", "define", "struct", "enum", "typedef", "void", "int", "long",

        "char", "float", "double", "const", "static", "if", "else", "switch",

        "case", "for", "while", "do", "return", "break", "continue", "sizeof",

        "true", "false", "NULL", "nullptr", "class", "public", "private", "namespace",

    ),

    "sh" to setOf(

        "if", "then", "elif", "else", "fi", "for", "in", "do", "done", "while",

        "case", "esac", "function", "return", "exit", "local", "export", "true", "false",

    ),

)



private fun langGroup(ext: String): String? = when (ext) {

    "kt", "kts" -> "kt"

    "java" -> "java"

    "rs" -> "rs"

    "py" -> "py"

    "js", "ts", "jsx", "tsx" -> "js"

    "c", "cpp", "cc", "h", "hpp" -> "c"

    "sh", "bash", "zsh" -> "sh"

    "json" -> "json"

    "xml", "html", "htm" -> "xml"

    "css", "scss" -> "css"

    "md" -> "md"

    "yml", "yaml", "toml", "ini", "cfg", "conf", "properties", "gradle", "pro" -> "cfg"

    else -> null

}



private class SyntaxColors(dark: Boolean) {

    val keyword = Color(if (dark) 0xFFC792EA else 0xFF7B1FA2)

    val string = Color(if (dark) 0xFFC3E88D else 0xFF2E7D32)

    val comment = Color(if (dark) 0xFF7F8C8D else 0xFF757575)

    val number = Color(if (dark) 0xFFF78C6C else 0xFFD84315)

    val tag = Color(if (dark) 0xFF82AAFF else 0xFF1565C0)

}



/**

 * Applies lightweight per-line syntax highlighting and search match highlights

 * without modifying the underlying characters.

 */

fun highlightTextLine(

    line: String,

    ext: String,

    dark: Boolean,

    query: String,

    activeMatchStart: Int = -1,

): AnnotatedString = buildAnnotatedString {

    append(line)

    val group = langGroup(ext)

    if (group != null \&\& line.length <= 2000) {

        val colors = SyntaxColors(dark)

        when (group) {

            "xml" -> highlightXml(line, colors)

            "md" -> highlightMarkdown(line, colors)

            "json" -> highlightJson(line, colors)

            "cfg" -> highlightConfig(line, colors)

            else -> highlightCode(line, group, colors)

        }

    }

    if (query.isNotEmpty()) {

        var from = 0

        while (from <= line.length - query.length) {

            val found = line.indexOf(query, from, ignoreCase = true)

            if (found < 0) break

            val bg = if (found == activeMatchStart) {

                Color(0xFFFF9800)

            } else {

                Color(0xFFFFEB3B).copy(alpha = if (dark) 0.45f else 0.7f)

            }

            addStyle(

                SpanStyle(background = bg, color = Color.Black),

                found,

                found + query.length,

            )

            from = found + query.length.coerceAtLeast(1)

        }

    }

}



/** Highlights search matches (and lightweight syntax for reasonably sized files) in Edit mode. */

fun highlightFullBuffer(

    text: String,

    ext: String,

    dark: Boolean,

    query: String,

    activeOffset: Int,

): AnnotatedString = buildAnnotatedString {

    append(text)

    val group = langGroup(ext)

    if (group != null \&\& text.length <= 100\_000) {

        val colors = SyntaxColors(dark)

        var lineStart = 0

        while (lineStart <= text.length) {

            val nl = text.indexOf('\\n', lineStart)

            val lineEnd = if (nl < 0) text.length else nl

            if (lineEnd - lineStart in 1..2000) {

                val slice = text.substring(lineStart, lineEnd)

                val lineAnnotated = highlightTextLine(slice, ext, dark, "")

                lineAnnotated.spanStyles.forEach { span ->

                    addStyle(span.item, lineStart + span.start, lineStart + span.end)

                }

            }

            if (nl < 0) break

            lineStart = nl + 1

        }

    }

    if (query.isNotEmpty()) {

        var from = 0

        var count = 0

        while (from <= text.length - query.length \&\& count < 5000) {

            val found = text.indexOf(query, from, ignoreCase = true)

            if (found < 0) break

            val bg = if (found == activeOffset) {

                Color(0xFFFF9800)

            } else {

                Color(0xFFFFEB3B).copy(alpha = if (dark) 0.45f else 0.7f)

            }

            addStyle(

                SpanStyle(background = bg, color = Color.Black),

                found,

                found + query.length,

            )

            count++

            from = found + query.length.coerceAtLeast(1)

        }

    }

}



private fun AnnotatedString.Builder.highlightCode(

    line: String,

    group: String,

    colors: SyntaxColors,

) {

    val keywords = codeKeywords\[group].orEmpty()

    val hashComment = group == "py" || group == "sh"

    var i = 0

    val n = line.length

    while (i < n) {

        val c = line\[i]

        if (c == '/' \&\& i + 1 < n \&\& line\[i + 1] == '/') {

            addStyle(SpanStyle(color = colors.comment), i, n)

            return

        }

        if (hashComment \&\& c == '#') {

            addStyle(SpanStyle(color = colors.comment), i, n)

            return

        }

        if (c == '"' || c == '\\'') {

            val start = i

            i++

            while (i < n) {

                if (line\[i] == '\\\\' \&\& i + 1 < n) i += 2

                else if (line\[i] == c) {

                    i++

                    break

                } else i++

            }

            addStyle(SpanStyle(color = colors.string), start, i)

            continue

        }

        if (c.isDigit()) {

            val start = i

            while (i < n \&\& (line\[i].isLetterOrDigit() || line\[i] == '.' || line\[i] == '\_')) i++

            addStyle(SpanStyle(color = colors.number), start, i)

            continue

        }

        if (c.isLetter() || c == '\_') {

            val start = i

            while (i < n \&\& (line\[i].isLetterOrDigit() || line\[i] == '\_')) i++

            if (line.substring(start, i) in keywords) {

                addStyle(SpanStyle(color = colors.keyword), start, i)

            }

            continue

        }

        i++

    }

}



private fun AnnotatedString.Builder.highlightJson(line: String, colors: SyntaxColors) {

    var i = 0

    val n = line.length

    while (i < n) {

        val c = line\[i]

        if (c == '"') {

            val start = i

            i++

            while (i < n) {

                if (line\[i] == '\\\\' \&\& i + 1 < n) i += 2

                else if (line\[i] == '"') {

                    i++

                    break

                } else i++

            }

            var j = i

            while (j < n \&\& line\[j] == ' ') j++

            val isKey = j < n \&\& line\[j] == ':'

            addStyle(SpanStyle(color = if (isKey) colors.tag else colors.string), start, i)

            continue

        }

        if (c.isDigit() || (c == '-' \&\& i + 1 < n \&\& line\[i + 1].isDigit())) {

            val start = i

            i++

            while (i < n \&\& (line\[i].isDigit() || line\[i] in ".eE+-")) i++

            addStyle(SpanStyle(color = colors.number), start, i)

            continue

        }

        if (c.isLetter()) {

            val start = i

            while (i < n \&\& line\[i].isLetter()) i++

            val word = line.substring(start, i)

            if (word == "true" || word == "false" || word == "null") {

                addStyle(SpanStyle(color = colors.keyword), start, i)

            }

            continue

        }

        i++

    }

}



private fun AnnotatedString.Builder.highlightXml(line: String, colors: SyntaxColors) {

    var i = 0

    val n = line.length

    while (i < n) {

        if (line.startsWith("<!--", i)) {

            val end = line.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }

            addStyle(SpanStyle(color = colors.comment), i, end)

            i = end

            continue

        }

        if (line\[i] == '<') {

            val start = i

            i++

            if (i < n \&\& (line\[i] == '/' || line\[i] == '?')) i++

            while (i < n \&\& !line\[i].isWhitespace() \&\& line\[i] != '>' \&\& line\[i] != '/') i++

            addStyle(SpanStyle(color = colors.tag), start, i)

            continue

        }

        if (line\[i] == '"' || line\[i] == '\\'') {

            val q = line\[i]

            val start = i

            i++

            while (i < n \&\& line\[i] != q) i++

            if (i < n) i++

            addStyle(SpanStyle(color = colors.string), start, i)

            continue

        }

        i++

    }

}



private fun AnnotatedString.Builder.highlightMarkdown(line: String, colors: SyntaxColors) {

    val trimmed = line.trimStart()

    if (trimmed.startsWith("#")) {

        addStyle(SpanStyle(color = colors.tag), 0, line.length)

        return

    }

    var i = 0

    while (i < line.length) {

        if (line\[i] == '`') {

            val end = line.indexOf('`', i + 1)

            if (end > i) {

                addStyle(SpanStyle(color = colors.string), i, end + 1)

                i = end + 1

                continue

            }

        }

        i++

    }

}



private fun AnnotatedString.Builder.highlightConfig(line: String, colors: SyntaxColors) {

    val trimmed = line.trimStart()

    if (trimmed.startsWith("#") || trimmed.startsWith(";")) {

        addStyle(SpanStyle(color = colors.comment), 0, line.length)

        return

    }

    val eq = line.indexOfFirst { it == '=' || it == ':' }

    if (eq > 0) {

        addStyle(SpanStyle(color = colors.tag), 0, eq)

    }

}

