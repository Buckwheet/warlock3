package warlockfe.warlock3.wrayth.protocol

import warlockfe.warlock3.wrayth.util.unescapeXml

// Single-pass replacement for the WraythLexer + WraythParser + WraythNodeVisitor pipeline on one
// line, keeping its quirks (inner quotes in values, skipped comments, malformed tags yielding no
// element). The handler tests pin the behavior.
internal object WraythMarkupScanner {
    fun scan(
        line: String,
        emit: (Content) -> Unit,
    ) = LineScanner(line, emit).scan()
}

private class LineScanner(
    private val line: String,
    private val emit: (Content) -> Unit,
) {
    private var index = 0
    private var tagName = ""

    // `content` accepts one TEXT in a row; a second means the rest of the line is never visited.
    private var afterText = false

    // A missed '-->' search rules out every later opener, keeping repeated '<!--' linear.
    private var commentSearchExhausted = false

    fun scan() {
        while (index < line.length) {
            val c = line[index]
            if (c == '<') {
                val commentEnd = commentEnd(index)
                if (commentEnd >= 0) {
                    index = commentEnd
                    continue
                }
                index = scanTag(index) ?: break
                afterText = false
            } else if (c == '&') {
                val end = referenceEnd(index)
                if (end < 0) {
                    index = -end
                } else {
                    emit(CharData(unescapeXml(line.substring(index, end))))
                    index = end
                    afterText = false
                }
            } else {
                var end = index
                while (end < line.length && line[end] != '<' && line[end] != '&') end++
                if (afterText) break
                emit(CharData(line.substring(index, end)))
                afterText = true
                index = end
            }
        }
    }

    // COMMENT : '<!--' .*? '-->' -> skip, in the default mode and only when it is complete.
    private fun commentEnd(start: Int): Int {
        if (commentSearchExhausted || !line.startsWith("<!--", start)) return -1
        val end = line.indexOf("-->", start + 4)
        if (end >= 0) return end + 3
        commentSearchExhausted = true
        return -1
    }

    // EntityRef : '&' Name ';' | CharRef : '&#' DIGIT+ ';' | '&#x' HEXDIGIT+ ';'. Returns the end of
    // a valid reference, or the negated index to resume at after a failed one: recovery consumes the
    // furthest partial match plus a code point (`&#X27;` loses `&#X`, `&😀x` loses `&😀`).
    private fun referenceEnd(start: Int): Int {
        var i = start + 1
        var furthest = i
        if (i < line.length && line[i] == '#') {
            val hex = i + 1 < line.length && line[i + 1] == 'x'
            i += if (hex) 2 else 1
            val digits = i
            while (i < line.length && (if (hex) isHexDigit(line[i]) else line[i] in '0'..'9')) i++
            if (i > digits && i < line.length && line[i] == ';') return i + 1
        } else if (i < line.length && isNameStart(line[i])) {
            i++
            while (i < line.length && isNameChar(line[i])) i++
            if (i < line.length && line[i] == ';') return i + 1
            furthest = i
            if (i < line.length && line[i] == '#') {
                var digits = i + 1
                while (digits < line.length && line[digits] in '0'..'9') digits++
                furthest = maxOf(furthest, digits)
                var hex = i + 1
                if (hex < line.length && line[hex] == 'x') {
                    hex++
                    while (hex < line.length && isHexDigit(line[hex])) hex++
                    furthest = maxOf(furthest, hex)
                }
            }
        }
        furthest = maxOf(furthest, i)
        if (furthest >= line.length) return -furthest
        val pair = line[furthest].isHighSurrogate() && furthest + 1 < line.length && line[furthest + 1].isLowSurrogate()
        return -(furthest + if (pair) 2 else 1)
    }

    // Lexes OPEN ... CLOSE, OPEN SLASH Name CLOSE, or OPEN Name ... SLASH_CLOSE; null runs off the line.
    private fun scanTag(start: Int): Int? {
        // S and stray characters before the slash or name are skipped, so `< /d>` closes like `</d>`.
        var i = skipTagRemovable(start + 1)
        val endTag = i < line.length && line[i] == '/'
        if (endTag) {
            // `</>` is one SLASH_CLOSE token, which starts no element: it yields no content.
            if (i + 1 < line.length && line[i + 1] == '>') return i + 2
            i = skipEndTagJunk(i + 1)
            if (i < 0) throw IllegalStateException("closing tag without a name")
            // A nameless close inserts a missing name, which matches nothing on the stack.
            if (line[i] == '>') {
                emit(EndElement("<missing Name>"))
                return i + 1
            }
        }
        if (i >= line.length || !isNameStart(line[i])) return malformedTag(i)
        val nameStart = i
        i++
        while (i < line.length && isNameChar(line[i])) i++
        tagName = line.substring(nameStart, i)
        return if (endTag) scanEndTag(i) else scanStartTag(i)
    }

    // The parser deletes stray tokens before an end tag's name, so `</=d>` still closes `d`.
    private fun skipEndTagJunk(start: Int): Int {
        var i = start
        while (true) {
            i = skipTagRemovable(i)
            if (i >= line.length) return -1
            when (line[i]) {
                '>' -> return i
                '"', '\'' -> stringEnd(i).let { i = if (it < 0) i + 1 else it + 1 }
                '=', '/' -> i++
                else -> return i
            }
        }
    }

    private fun scanEndTag(start: Int): Int? {
        var i = start
        while (i < line.length) {
            val c = line[i]
            if (c == '>' || (c == '/' && i + 1 < line.length && line[i + 1] == '>')) {
                emit(EndElement(tagName))
                return i + if (c == '>') 1 else 2
            }
            if (c == '"' || c == '\'') {
                // A failed STRING match makes the lexer swallow the rest of the line; the name closes.
                val close = stringEnd(i)
                if (close < 0) break
                i = close + 1
            } else {
                i++ // Anything else between the name and CLOSE is deleted by recovery.
            }
        }
        // A name with no CLOSE still closes: the parser inserts the missing token at end of line.
        emit(EndElement(tagName))
        return line.length
    }

    private fun scanStartTag(start: Int): Int? {
        val attributes = HashMap<String, String>()
        var i = start
        while (true) {
            i = skipTagRemovable(i)
            if (i >= line.length) return null
            val c = line[i]
            if (c == '>') {
                emit(StartElement(tagName, attributes))
                return i + 1
            }
            if (c == '/') {
                if (i + 1 >= line.length || line[i + 1] != '>') return malformedTag(i)
                emit(StartElement(tagName, attributes))
                emit(EndElement(tagName))
                return i + 2
            }
            if (c == '=' || c == '"' || c == '\'') return malformedTag(i)
            val attrStart = i
            i++
            while (i < line.length && isNameChar(line[i])) i++
            val attrName = line.substring(attrStart, i)
            val equals = skipTagRemovable(i)
            if (equals >= line.length || line[equals] != '=') {
                attributes[attrName] = attrName
                continue
            }
            val valueStart = skipTagRemovable(equals + 1)
            val quote = if (valueStart < line.length) line[valueStart] else '\u0000'
            if (quote != '"' && quote != '\'') return malformedTag(equals)
            // An unterminated STRING sends the lexer's recovery to the end of the line.
            val close = stringEnd(valueStart)
            if (close < 0) return null
            attributes[attrName] = unescapeXml(line.substring(valueStart + 1, close))
            i = close + 1
        }
    }

    // A closed malformed tag becomes an error node with no content; an open quote swallows the line.
    private fun malformedTag(start: Int): Int? {
        var i = start
        while (i < line.length) {
            when (line[i]) {
                '>' -> return i + 1
                '"', '\'' -> stringEnd(i).let { if (it < 0) return null else i = it + 1 }
                else -> i++
            }
        }
        return null
    }

    // STRING : '"' ~'"'* ('"' ~["=>]*)* '"' (same for '\''): past inner quotes, up to '=' or '>', or -1.
    private fun stringEnd(quoteStart: Int): Int {
        val quote = line[quoteStart]
        var i = quoteStart + 1
        while (i < line.length && line[i] != quote) i++
        if (i >= line.length) return -1
        var end = i
        i++
        while (i < line.length) {
            var next = i
            while (next < line.length && line[next] != quote && line[next] != '=' && line[next] != '>') next++
            if (next >= line.length || line[next] != quote) break
            end = next
            i = next + 1
        }
        return end
    }

    // Whitespace (S) and characters no INSIDE-mode rule can start both vanish from the token stream.
    private fun skipTagRemovable(start: Int): Int {
        var i = start
        while (i < line.length && !isNameStart(line[i]) && line[i] !in ">/=\"'") i++
        return i
    }

    private fun isNameStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9'

    private fun isHexDigit(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
