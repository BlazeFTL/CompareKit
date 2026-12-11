package com.example.diff

import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

object SyntaxHighlighter {

    private val KEYWORD_COLOR = Color(0xFF9C27B0) // Purple
    private val STRING_COLOR = Color(0xFF4CAF50)  // Green
    private val NUMBER_COLOR = Color(0xFFFF9800)  // Orange
    private val COMMENT_COLOR = Color(0xFF9E9E9E) // Gray
    private val TAG_COLOR = Color(0xFF00BCD4)     // Teal
    private val ATTR_COLOR = Color(0xFF3F51B5)    // Indigo

    // High-performance LRU Cache for rendered syntax lines
    private val cache = LruCache<String, AnnotatedString>(32768)

    // Precompiled static Regex instances
    private val JSON_STRING_REGEX = "\"[^\"]*\"".toRegex()
    private val JSON_NUMBER_REGEX = "-?\\d+(\\.\\d+)?".toRegex()
    private val JSON_KEYWORD_REGEX = "\\b(true|false|null)\\b".toRegex()

    private val XML_TAG_REGEX = "<[^>]+>".toRegex()
    private val XML_ATTR_STRING_REGEX = "\"[^\"]*\"".toRegex()

    private val CODE_STRING_REGEX = "\"[^\"]*\"|'[^']*'".toRegex()
    private val CODE_KEYWORD_REGEX = "\\b(class|fun|function|var|val|let|const|import|package|return|if|else|for|while|new|this|public|private|protected)\\b".toRegex()
    private val CODE_COMMENT_REGEX = "//.*|/\\*[^*]*\\*+(?:[^/*][^*]*\\*+)*/".toRegex()

    // Smali / Dex bytecode highlighters
    private val SMALI_MODIFIERS = hashSetOf(
        "public", "private", "protected", "static", "final", "abstract", "synthetic", "native",
        "synchronized", "bridge", "varargs", "transient", "volatile", "constructor", "interface",
        "enum", "annotation", "strictfp", "declared-synchronized"
    )

    fun getTargetExt(filename: String, sampleLines: List<String> = emptyList()): String? {
        val ext = filename.lowercase().substringAfterLast('.', "")
        if (ext in setOf("json", "xml", "html", "htm", "js", "ts", "kt", "java", "css", "smali", "dex")) {
            return ext
        }
        if (filename.equals("smali", ignoreCase = true) || ext == "smali" || ext == "dex") {
            return "smali"
        }
        if (sampleLines.isNotEmpty() && sampleLines.take(30).any { 
            it.startsWith(".class") || it.startsWith(".method") || it.contains("invoke-") || it.startsWith("#") 
        }) {
            return "smali"
        }
        return null
    }

    fun highlightWithTargetExt(text: String, targetExt: String?): AnnotatedString {
        if (text.isEmpty()) return AnnotatedString("")
        if (targetExt == null) return AnnotatedString(text)
        if (text.length > 1000) return AnnotatedString(text)
        if (!text.any { it.isLetter() }) return AnnotatedString(text)

        val cacheKey = "$targetExt:$text"
        val cached = cache.get(cacheKey)
        if (cached != null) {
            return cached
        }

        val result = when (targetExt) {
            "json" -> highlightJson(text)
            "xml", "html", "htm" -> highlightXmlHtml(text)
            "smali", "dex" -> highlightSmali(text)
            "js", "ts", "kt", "java", "css" -> highlightCode(text)
            else -> AnnotatedString(text)
        }
        cache.put(cacheKey, result)
        return result
    }

    fun prewarm(lines: List<String>, filename: String) {
        if (lines.isEmpty()) return
        val targetExt = getTargetExt(filename, lines) ?: return

        val limit = minOf(lines.size, 8000)
        for (i in 0 until limit) {
            val text = lines[i]
            if (text.isNotEmpty()) {
                val cacheKey = "$targetExt:$text"
                if (cache.get(cacheKey) == null) {
                    val highlighted = when (targetExt) {
                        "json" -> highlightJson(text)
                        "xml", "html", "htm" -> highlightXmlHtml(text)
                        "smali", "dex" -> highlightSmali(text)
                        "js", "ts", "kt", "java", "css" -> highlightCode(text)
                        else -> AnnotatedString(text)
                    }
                    cache.put(cacheKey, highlighted)
                }
            }
        }
    }

    fun highlight(text: String, filename: String): AnnotatedString {
        if (text.isEmpty()) return AnnotatedString("")
        val ext = filename.lowercase().substringAfterLast('.', "")
        val isKnownExt = ext in setOf("json", "xml", "html", "htm", "js", "ts", "kt", "java", "css", "smali", "dex")
        val isSmaliFile = filename.equals("smali", ignoreCase = true) || ext == "smali" || ext == "dex"
        val looksLikeSmali = !isKnownExt && (
            text.startsWith(".") || text.startsWith("#") || text.contains("const-string") ||
            text.contains("invoke-") || text.contains(".method") || text.contains(".class") ||
            text.contains("goto") || text.contains("return")
        )

        val targetExt = if (isSmaliFile) "smali" else if (isKnownExt) ext else if (looksLikeSmali) "smali" else null
        return highlightWithTargetExt(text, targetExt)
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /**
     * Single pass smali lexer (no regex): directives, opcodes, modifiers, labels, registers,
     * numbers, strings and comments. Much cheaper than the old giant alternation and highlights
     * every opcode (move-result-object, add-int, if-eqz, ...) in full.
     */
    private fun highlightSmali(text: String): AnnotatedString {
        if (text.isEmpty()) return AnnotatedString("")
        val n = text.length
        var s = 0
        while (s < n && text[s].isWhitespace()) s++
        if (s >= n) return AnnotatedString(text)

        val keywordStyle = SpanStyle(color = KEYWORD_COLOR, fontWeight = FontWeight.Bold)

        if (text[s] == '#') {
            return buildAnnotatedString {
                append(text)
                addStyle(SpanStyle(color = COMMENT_COLOR, fontFamily = FontFamily.Monospace), s, n)
            }
        }

        // 1. Strings / char literals and the start of a trailing comment
        var strStarts: IntArray? = null
        var strCount = 0
        var commentStart = -1
        var i = 0
        while (i < n) {
            val c = text[i]
            if (c == '"' || c == '\'') {
                var j = i + 1
                while (j < n && text[j] != c) {
                    if (text[j] == '\\' && j + 1 < n) j++
                    j++
                }
                val end = if (j < n) j + 1 else n
                if (strStarts == null) strStarts = IntArray(16)
                if (strCount * 2 + 2 > strStarts.size) strStarts = strStarts.copyOf(strStarts.size * 2)
                strStarts[strCount * 2] = i
                strStarts[strCount * 2 + 1] = end
                strCount++
                i = end
                continue
            }
            if (c == '#') {
                commentStart = i
                break
            }
            i++
        }
        val limit = if (commentStart >= 0) commentStart else n
        val ss = strStarts ?: IntArray(0)

        return buildAnnotatedString {
            append(text)

            // 2. First token: directive / label / opcode
            var tokenEnd = s
            if (text[s] == '.') {
                while (tokenEnd < limit && !text[tokenEnd].isWhitespace()) tokenEnd++
                var styledEnd = tokenEnd
                if (text.startsWith(".end", s) && tokenEnd - s == 4) {
                    var k = tokenEnd
                    while (k < limit && text[k] == ' ') k++
                    var e = k
                    while (e < limit && !text[e].isWhitespace()) e++
                    styledEnd = e
                }
                addStyle(keywordStyle, s, styledEnd)
                // modifiers of .class / .method / .field / .param ... lines
                var k = styledEnd
                while (k < limit) {
                    while (k < limit && text[k].isWhitespace()) k++
                    var e = k
                    while (e < limit && !text[e].isWhitespace()) e++
                    if (e > k && text.substring(k, e) in SMALI_MODIFIERS) {
                        addStyle(keywordStyle, k, e)
                    } else {
                        break
                    }
                    k = e
                }
                tokenEnd = styledEnd
            } else if (text[s] == ':') {
                while (tokenEnd < limit && !text[tokenEnd].isWhitespace()) tokenEnd++
                addStyle(SpanStyle(color = TAG_COLOR, fontWeight = FontWeight.Medium), s, tokenEnd)
            } else if (text[s] in 'a'..'z') {
                var e = s
                while (e < limit && (text[e] in 'a'..'z' || text[e] in '0'..'9' || text[e] == '-' || text[e] == '/')) e++
                var after = e
                while (after < limit && text[after] == ' ') after++
                val isOpcode = (e >= limit || text[e] == ' ') && !(after < limit && text[after] == '=')
                if (isOpcode) {
                    addStyle(keywordStyle, s, e)
                    tokenEnd = e
                }
            }

            // 3. Remainder: labels, registers, numbers (skipping string literals)
            var strIdx = 0
            var p = tokenEnd
            while (p < limit) {
                if (strIdx < strCount && p == ss[strIdx * 2]) {
                    val st = ss[strIdx * 2]
                    val en = ss[strIdx * 2 + 1]
                    addStyle(SpanStyle(color = STRING_COLOR), st, minOf(en, n))
                    p = en
                    strIdx++
                    continue
                }
                val c = text[p]
                val prev = if (p > 0) text[p - 1] else ' '
                if (c == ':' && !isWordChar(prev) && prev != '>' && p + 1 < limit && text[p + 1] in 'a'..'z') {
                    var e = p + 1
                    while (e < limit && (text[e] in 'a'..'z' || text[e] in '0'..'9' || text[e] == '_')) e++
                    // labels always end with _<index>; a field type like ":Ljava/lang/String;" does not
                    if (text[e - 1] in '0'..'9' && text.substring(p + 1, e).contains('_')) {
                        addStyle(SpanStyle(color = TAG_COLOR, fontWeight = FontWeight.Medium), p, e)
                        p = e
                        continue
                    }
                } else if ((c == 'v' || c == 'p') && !isWordChar(prev) && prev != '>' && prev != '/' && p + 1 < limit && text[p + 1] in '0'..'9') {
                    var e = p + 1
                    while (e < limit && text[e] in '0'..'9') e++
                    if (e >= limit || !isWordChar(text[e])) {
                        addStyle(SpanStyle(color = ATTR_COLOR, fontWeight = FontWeight.Normal), p, e)
                        p = e
                        continue
                    }
                } else if ((c in '0'..'9' || (c == '-' && p + 1 < limit && text[p + 1] in '0'..'9')) &&
                    !isWordChar(prev) && prev != '/' && prev != '.' && prev != '>' && prev != ';'
                ) {
                    var e = p + (if (c == '-') 1 else 0)
                    if (text.startsWith("0x", e) || text.startsWith("0X", e)) {
                        e += 2
                        while (e < limit && (text[e] in '0'..'9' || text[e] in 'a'..'f' || text[e] in 'A'..'F')) e++
                    } else {
                        while (e < limit && text[e] in '0'..'9') e++
                        if (e + 1 < limit && text[e] == '.' && text[e + 1] in '0'..'9') {
                            e++
                            while (e < limit && text[e] in '0'..'9') e++
                        }
                    }
                    if (e < limit && (text[e] == 't' || text[e] == 's' || text[e] == 'L' || text[e] == 'f') &&
                        (e + 1 >= limit || !isWordChar(text[e + 1]))
                    ) e++
                    if (e >= limit || !isWordChar(text[e])) {
                        addStyle(SpanStyle(color = NUMBER_COLOR), p, e)
                        p = e
                        continue
                    }
                }
                p++
            }
            // strings that start before tokenEnd (rare) or were not reached
            while (strIdx < strCount) {
                val st = ss[strIdx * 2]
                if (st >= tokenEnd) {
                    addStyle(SpanStyle(color = STRING_COLOR), st, minOf(ss[strIdx * 2 + 1], n))
                }
                strIdx++
            }

            if (commentStart >= 0) {
                addStyle(SpanStyle(color = COMMENT_COLOR, fontFamily = FontFamily.Monospace), commentStart, n)
            }
        }
    }

    private fun highlightJson(text: String): AnnotatedString {
        val stringMatches = JSON_STRING_REGEX.findAll(text).toList()
        return buildAnnotatedString {
            append(text)
            // String literals
            stringMatches.forEach { match ->
                val isKey = match.range.last + 1 < text.length && text[match.range.last + 1] == ':'
                val color = if (isKey) ATTR_COLOR else STRING_COLOR
                addStyle(SpanStyle(color = color, fontWeight = if (isKey) FontWeight.Bold else FontWeight.Normal), match.range.first, match.range.last + 1)
            }
            // Numbers
            JSON_NUMBER_REGEX.findAll(text).forEach { match ->
                if (!isInsideRanges(match.range.first, stringMatches)) {
                    addStyle(SpanStyle(color = NUMBER_COLOR), match.range.first, match.range.last + 1)
                }
            }
            // Keywords
            JSON_KEYWORD_REGEX.findAll(text).forEach { match ->
                if (!isInsideRanges(match.range.first, stringMatches)) {
                    addStyle(SpanStyle(color = KEYWORD_COLOR, fontWeight = FontWeight.Bold), match.range.first, match.range.last + 1)
                }
            }
        }
    }

    private fun highlightXmlHtml(text: String): AnnotatedString {
        return buildAnnotatedString {
            append(text)
            XML_TAG_REGEX.findAll(text).forEach { match ->
                val tagText = match.value
                val start = match.range.first
                val end = match.range.last + 1

                addStyle(SpanStyle(color = TAG_COLOR, fontWeight = FontWeight.Bold), start, end)

                XML_ATTR_STRING_REGEX.findAll(tagText).forEach { strMatch ->
                    addStyle(SpanStyle(color = STRING_COLOR), start + strMatch.range.first, start + strMatch.range.last + 1)
                }
            }
        }
    }

    private fun highlightCode(text: String): AnnotatedString {
        val stringMatches = CODE_STRING_REGEX.findAll(text).toList()
        return buildAnnotatedString {
            append(text)
            // String literals
            stringMatches.forEach { match ->
                addStyle(SpanStyle(color = STRING_COLOR), match.range.first, match.range.last + 1)
            }
            // Keywords
            CODE_KEYWORD_REGEX.findAll(text).forEach { match ->
                if (!isInsideRanges(match.range.first, stringMatches)) {
                    addStyle(SpanStyle(color = KEYWORD_COLOR, fontWeight = FontWeight.Bold), match.range.first, match.range.last + 1)
                }
            }
            // Comments
            CODE_COMMENT_REGEX.findAll(text).forEach { match ->
                addStyle(SpanStyle(color = COMMENT_COLOR, fontFamily = FontFamily.Monospace), match.range.first, match.range.last + 1)
            }
        }
    }

    private fun isInsideRanges(index: Int, matches: List<MatchResult>): Boolean {
        for (match in matches) {
            if (index in match.range) return true
        }
        return false
    }
}
