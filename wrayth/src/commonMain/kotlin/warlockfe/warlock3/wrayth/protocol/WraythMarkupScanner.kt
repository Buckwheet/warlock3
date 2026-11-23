package warlockfe.warlock3.wrayth.protocol

import warlockfe.warlock3.wrayth.util.unescapeXml

// Single-pass replacement for the WraythLexer + WraythParser + WraythNodeVisitor pipeline, quirks included.
internal class WraythMarkupScanner(
    private val line: CharSequence,
    private val emit: (Content) -> Unit,
) {
    private var index = 0
    private var tagName = ""
    private var afterText = false // `content` takes one TEXT in a row; a second ends the visit.
    private var commentFrom = 0 // Cursor for the comment search: no comment closes before it.
    private var stringTokenEnd = -1 // Closing quote of the complete STRING skipTagRemovable stopped on.

    fun scan() {
        while (index < line.length) {
            val c = line[index]
            if (c == '<') {
                val end = commentEnd(index)
                index = if (end >= 0) end else scanTag(index) ?: return
                if (end < 0) afterText = false
            } else if (c == '&') {
                val end = referenceEnd(index)
                if (end < 0) index = -end
                if (end > 0) {
                    emit(CharData(unescapeXml(line.substring(index, end))))
                    index = end
                    afterText = false
                }
            } else {
                var end = index
                while (end < line.length && line[end] != '<' && line[end] != '&' && !outOfRange(end)) end++
                // No token starts at an unrepresentable code point, so recovery drops it alone.
                if (end == index) index++
                if (end <= index) continue
                if (afterText) return
                emit(CharData(line.substring(index, end)))
                afterText = true
                index = end
            }
        }
    }

    // COMMENT : '<!--' .*? '-->' -> skip, but `.` matches no code point past U+10FFFF, so a '-->' beyond
    // one leaves the comment unmatched and the opener parses as a tag instead.
    private fun commentEnd(start: Int): Int {
        if (!line.startsWith("<!--", start)) return -1
        var i = maxOf(start + 4, commentFrom)
        while (i < line.length && !outOfRange(i)) {
            if (i > start + 5 && line[i] == '>' && line[i - 1] == '-' && line[i - 2] == '-') return i + 1
            i++
        }
        commentFrom = i // No comment closes here; no later search can close one before this point.
        return -1
    }

    // EntityRef : '&' Name ';' | CharRef : '&#' DIGIT+ ';' | '&#x' HEXDIGIT+ ';'. Returns the end, or the
    // negated resume index after a failure: recovery drops the match and one more code point (`&#X27;`
    // loses `&#X`, `&bad#12;x` loses `&bad#`).
    private fun referenceEnd(start: Int): Int {
        var i = start + 1
        if (i < line.length && line[i] == '#') {
            val hex = i + 1 < line.length && line[i + 1] == 'x'
            i += if (hex) 2 else 1
            val digits = i
            while (i < line.length && (if (hex) line[i] in "0123456789abcdefABCDEF" else line[i] in '0'..'9')) i++
            if (i > digits && i < line.length && line[i] == ';') return i + 1
        } else if (i < line.length && isNameStart(line[i])) {
            i++
            while (i < line.length && isNameChar(line[i])) i++
            if (i < line.length && line[i] == ';') return i + 1
        }
        if (i >= line.length) return -i
        return -(i + if (i + 1 < line.length && line[i].isHighSurrogate() && line[i + 1].isLowSurrogate()) 2 else 1)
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
            if (line[i] == '>') return (i + 1).also { emit(EndElement("<missing Name>")) }
        }
        // A complete STRING before the name is skipped by scanToClose anyway, so resume past its close.
        if (i >= line.length || !isNameStart(line[i])) return malformedTag(if (stringTokenEnd < 0) i else stringTokenEnd + 1)
        val nameStart = i++
        while (i < line.length && isNameChar(line[i])) i++
        tagName = line.substring(nameStart, i)
        return if (endTag) scanEndTag(i) else scanStartTag(i)
    }

    // Stray tokens before the name are deleted (`</=d>` closes `d`); a missing name inserts only at CLOSE.
    private fun skipEndTagJunk(start: Int): Int {
        var i = start
        var junk = false // Tokens deleted between SLASH and CLOSE block the missing-name insertion.
        while (true) {
            i = skipTagRemovable(i)
            if (i >= line.length) return -1
            if (line[i] == '>') return if (junk) -1 else i
            if (line[i] == '=' || line[i] == '/') {
                junk = true
                i++
                continue
            }
            if (line[i] != '"' && line[i] != '\'') return i
            // Skip left only a complete STRING here, and it is a deleted token either way.
            junk = true
            i = stringTokenEnd + 1
        }
    }

    private fun scanEndTag(start: Int): Int {
        emit(EndElement(tagName)) // No CLOSE still closes: the parser inserts the token at end of line.
        return scanToClose(start) ?: line.length
    }

    // A closed malformed tag becomes an error node with no content; an open quote swallows the line.
    private fun malformedTag(start: Int): Int? = scanToClose(start)

    // Scans to the '>' that closes the tag (or past SLASH_CLOSE's '/'), skipping over STRINGs; null when
    // the line runs out, which closes an end tag but swallows a malformed one.
    private fun scanToClose(start: Int): Int? {
        var i = start
        while (i < line.length) {
            val c = line[i]
            if (c == '>') return i + 1
            if (c == '/' && i + 1 < line.length && line[i + 1] == '>') return i + 2
            if (c == '"' || c == '\'') {
                val close = stringEnd(i)
                if (close == -1) return null // An unfinished STRING swallows the line.
                i = if (close < 0) -close else close + 1
            } else {
                i++ // Anything else before CLOSE is deleted by recovery.
            }
        }
        return null
    }

    private fun scanStartTag(start: Int): Int? {
        val attributes = HashMap<String, String>()
        var i = start
        var stringEnd = -1 // Closing quote of the STRING token at [i] the previous lookahead recognized.
        while (true) {
            if (stringEnd < 0) {
                i = skipTagRemovable(i)
                stringEnd = stringTokenEnd
            }
            val c = line.getOrNull(i) ?: return null
            if (c == '>' || c == '/') {
                val slashClose = c == '/'
                if (slashClose && (i + 1 >= line.length || line[i + 1] != '>')) return malformedTag(i)
                // Decode on acceptance only: a discarded tag never pays for attribute values.
                emit(StartElement(tagName, attributes.mapValues { unescapeXml(it.value) }))
                if (slashClose) emit(EndElement(tagName))
                return i + if (slashClose) 2 else 1
            }
            // Failed STRINGs were already skipped, so a quote here is a token the grammar cannot use.
            if (c == '=' || c == '"' || c == '\'') return malformedTag(if (c == '=') i else stringEnd + 1)
            val attrStart = i
            while (i < line.length && isNameChar(line[i])) i++
            val attrName = line.substring(attrStart, i)
            val equals = skipTagRemovable(i)
            if (equals >= line.length || line[equals] != '=') {
                attributes[attrName] = attrName
                i = equals // Continue from the lookahead cursor, keeping the STRING it stopped on.
                stringEnd = stringTokenEnd
                continue
            }
            // Failed STRINGs were skipped while looking for the value, so a quote here always closes.
            val quote = skipTagRemovable(equals + 1)
            val quoteEnd = stringTokenEnd
            // Recovery starts where lookahead stopped: scanToClose would skip exactly those characters.
            if (quote >= line.length || line[quote] !in "\"'") return malformedTag(quote)
            attributes[attrName] = line.substring(quote + 1, quoteEnd)
            i = quoteEnd + 1
            stringEnd = -1
        }
    }

    // STRING : '"' ~'"'* ('"' ~["=>]*)* '"' (same for '\''): past inner quotes, up to '=' or '>'. Returns
    // the closing quote's index, or -1 when the line runs out. `~` cannot match a code point past
    // U+10FFFF, so the lexer drops the partial match and resumes after it; a later run that fails
    // backtracks to the last quote, so only a failure before the first needs a new position.
    private fun stringEnd(quoteStart: Int): Int {
        val quote = line[quoteStart]
        var i = quoteStart + 1
        while (i < line.length && line[i] != quote) {
            if (outOfRange(i)) return -i - 2
            i++
        }
        if (i >= line.length) return -1
        var end = i++
        while (i < line.length) {
            var next = i
            while (next < line.length && line[next] != quote && line[next] != '=' && line[next] != '>' && !outOfRange(next)) next++
            if (next >= line.length || line[next] != quote) break
            end = next
            i = next + 1
        }
        return end
    }

    // Whitespace (S) and characters no INSIDE-mode rule can start both vanish from the token stream.
    // A failed STRING emits nothing either, so recognition resumes after its voided code point; a
    // complete STRING is a token, so skipping stops on it and leaves its end in [stringTokenEnd].
    private fun skipTagRemovable(start: Int): Int {
        stringTokenEnd = -1
        var i = start
        while (i < line.length) {
            val c = line[i]
            if (isNameStart(c) || c in ">/=") return i
            if (c == '"' || c == '\'') {
                val close = stringEnd(i)
                if (close == -1) return line.length // An unterminated STRING swallows the line.
                if (close > 0) return i.also { stringTokenEnd = close }
                i = -close
                continue
            }
            i++
        }
        return i
    }

    // A lead surrogate plus a non-low char can exceed U+10FFFF; no token matches it, so recovery drops it.
    private fun outOfRange(i: Int) =
        line[i].isHighSurrogate() && i + 1 < line.length && !line[i + 1].isLowSurrogate() &&
            (line[i].code shl 10) + line[i + 1].code - 56613888 > 0x10FFFF

    private fun isNameStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

    private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9'
}
