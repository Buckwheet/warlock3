package warlockfe.warlock3.wrayth.protocol

import warlockfe.warlock3.wrayth.util.unescapeXml

/**
 * A single-pass replacement for the WraythLexer + WraythParser + WraythNodeVisitor pipeline on one
 * line of protocol markup. It reproduces the grammar's token rules and the quirks the protocol
 * relies on: quoted attribute values read past inner quotes, comments are skipped, and malformed
 * tags contribute no element. `WraythProtocolHandlerTests` pins the observable behavior.
 */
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

    // The parser's `content` rule accepts at most one TEXT token in a row, so a second one means the
    // rest of the line is never visited. Only a skipped comment or an unlexable '&' can separate two
    // TEXT tokens without an element or reference between them.
    private var afterText = false

    // A missed '-->' search rules out every later opener, keeping repeated '<!--' linear.
    private var commentSearchExhausted = false

    fun scan() {
        while (index < line.length) {
            when (line[index]) {
                '<' -> {
                    val commentEnd = commentEnd(index)
                    if (commentEnd >= 0) {
                        index = commentEnd
                        continue
                    }
                    index = scanTag(index) ?: break
                    afterText = false
                }

                '&' -> {
                    val end = referenceEnd(index)
                    if (end < 0) {
                        index = failedReferenceEnd(index)
                    } else {
                        emit(CharData(unescapeXml(line.substring(index, end))))
                        index = end
                        afterText = false
                    }
                }

                else -> {
                    var end = index
                    while (end < line.length && line[end] != '<' && line[end] != '&') end++
                    if (afterText) break
                    emit(CharData(line.substring(index, end)))
                    afterText = true
                    index = end
                }
            }
        }
    }

    // COMMENT : '<!--' .*? '-->' -> skip. Only in the default mode, and only when it is complete.
    private fun commentEnd(start: Int): Int {
        if (commentSearchExhausted || !line.startsWith("<!--", start)) return -1
        val end = line.indexOf("-->", start + 4)
        if (end < 0) {
            commentSearchExhausted = true
            return -1
        }
        return end + 3
    }

    // EntityRef : '&' Name ';' | CharRef : '&#' DIGIT+ ';' | '&#x' HEXDIGIT+ ';'.
    private fun referenceEnd(start: Int): Int {
        var i = start + 1
        if (i < line.length && line[i] == '#') {
            i++
            if (i < line.length && line[i] == 'x') {
                i++
                val digits = i
                while (i < line.length && isHexDigit(line[i])) i++
                return if (i > digits && i < line.length && line[i] == ';') i + 1 else -1
            }
            val digits = i
            while (i < line.length && line[i] in '0'..'9') i++
            return if (i > digits && i < line.length && line[i] == ';') i + 1 else -1
        }
        if (i < line.length && isNameStart(line[i])) {
            i++
            while (i < line.length && isNameChar(line[i])) i++
            if (i < line.length && line[i] == ';') return i + 1
        }
        return -1
    }

    // The lexer's recovery from an unmatched '&' consumes the furthest partial match of `&Name;` or
    // `&#…;` plus the character that ended it, so `&#X27;` loses `&#X` and `& x` loses `& `.
    private fun failedReferenceEnd(start: Int): Int {
        var furthest = start + 1
        var i = start + 1
        if (i < line.length && isNameStart(line[i])) {
            i++
            while (i < line.length && isNameChar(line[i])) i++
            furthest = maxOf(furthest, i)
        }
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
        return if (furthest < line.length) furthest + 1 else furthest
    }

    // Lexes OPEN ... CLOSE, OPEN SLASH Name CLOSE, or OPEN Name ... SLASH_CLOSE. Null means the
    // fragment runs off the end of the line, from which the parser builds nothing at all. A
    // malformed but closed tag yields no content and scanning resumes after its closing '>'.
    private fun scanTag(start: Int): Int? {
        // S and stray characters are skipped before the slash or name, so `< /d>` closes like `</d>`.
        var i = skipTagRemovable(start + 1)
        val endTag = i < line.length && line[i] == '/'
        if (endTag) i = skipTagRemovable(i + 1)
        if (i >= line.length || !isNameStart(line[i])) return malformedTag(i)
        val nameStart = i
        i++
        while (i < line.length && isNameChar(line[i])) i++
        tagName = line.substring(nameStart, i)
        return if (endTag) scanEndTag(i) else scanStartTag(i)
    }

    private fun scanEndTag(start: Int): Int? {
        var i = start
        while (i < line.length) {
            when (line[i]) {
                '>' -> {
                    emit(EndElement(tagName))
                    return i + 1
                }

                '/' -> {
                    if (i + 1 < line.length && line[i + 1] == '>') {
                        emit(EndElement(tagName))
                        return i + 2
                    }
                    i++
                }

                '"', '\'' -> {
                    val close = stringEnd(i)
                    if (close < 0) return null
                    i = close + 1
                }

                else -> {
                    i++
                } // Anything else between the name and CLOSE is deleted by recovery.
            }
        }
        return null
    }

    private fun scanStartTag(start: Int): Int? {
        val attributes = HashMap<String, String>()
        var i = start
        while (true) {
            i = skipTagRemovable(i)
            if (i >= line.length) return null
            when (line[i]) {
                '>' -> {
                    emit(StartElement(tagName, attributes))
                    return i + 1
                }

                '/' -> {
                    if (i + 1 < line.length && line[i + 1] == '>') {
                        emit(StartElement(tagName, attributes))
                        emit(EndElement(tagName))
                        return i + 2
                    }
                    return malformedTag(i)
                }

                '=', '"', '\'' -> {
                    return malformedTag(i)
                }

                else -> {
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
                    val close = stringEnd(valueStart)
                    // An unterminated STRING sends the lexer's recovery to the end of the line.
                    if (close < 0) return null
                    attributes[attrName] = unescapeXml(line.substring(valueStart + 1, close))
                    i = close + 1
                }
            }
        }
    }

    // The parser turns a closed but malformed tag into an error node with no content and carries on
    // after its closing '>'. An unterminated quoted string swallows the rest of the line instead.
    private fun malformedTag(start: Int): Int? {
        var i = start
        while (i < line.length) {
            when (line[i]) {
                '>' -> {
                    return i + 1
                }

                '"', '\'' -> {
                    val close = stringEnd(i)
                    if (close < 0) return null
                    i = close + 1
                }

                else -> {
                    i++
                }
            }
        }
        return null
    }

    // STRING : '"' ~'"'* ('"' ~["=>]*)* '"' (and the same for '\''). It reads past inner quotes and
    // extends to the last quote reachable without crossing '=' or '>'; -1 when it never closes.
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
        while (i < line.length) {
            val c = line[i]
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++
                continue
            }
            if (isNameStart(c) || c == '>' || c == '/' || c == '=' || c == '"' || c == '\'') break
            i++
        }
        return i
    }

    private fun isNameStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9'

    private fun isHexDigit(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
