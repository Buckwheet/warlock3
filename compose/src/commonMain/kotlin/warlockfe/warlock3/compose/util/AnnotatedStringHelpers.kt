package warlockfe.warlock3.compose.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import warlockfe.warlock3.compose.model.LiteralHighlight
import warlockfe.warlock3.compose.model.RegexHighlight
import warlockfe.warlock3.compose.model.ViewHighlight
import warlockfe.warlock3.compose.model.isWordBoundary
import warlockfe.warlock3.compose.model.isWordChar
import warlockfe.warlock3.compose.model.wordTokensOf
import warlockfe.warlock3.compose.ui.settings.toStyleDefinition
import warlockfe.warlock3.core.text.FontConfig
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyleLayer
import warlockfe.warlock3.core.text.resolve

// Lists this small are cheaper to scan directly than to tokenize every line and build a candidate
// list; the probe-token index only pays off once the list is large (the reported real profile is
// ~975 highlights).
private const val DIRECT_SCAN_THRESHOLD = 16

fun AnnotatedString.highlight(
    index: HighlightIndex,
    monoFont: FontConfig? = null,
): AnnotatedStringHighlightResult {
    if (index.isEmpty) return AnnotatedStringHighlightResult(this, emptyList())
    val sourceText = this.text
    val lineWords: Set<String>?
    val candidates: List<ViewHighlight>
    if (index.scanAll) {
        // No per-line tokenization or candidate list: check each highlight in configured order.
        lineWords = null
        candidates = index.highlights
    } else {
        // The set of the line's lowercased word tokens, computed once. The index uses it to pick out the
        // highlights that could possibly match, and applyLiteralHighlight reuses it as a per-highlight filter.
        lineWords = if (index.usesLineWords) wordTokensOf(sourceText) else emptySet()
        candidates = index.candidatesFor(lineWords)
        // Nothing can match: return the source (and an empty list) rather than copying its spans.
        if (candidates.isEmpty()) return AnnotatedStringHighlightResult(this, emptyList())
    }
    val applier = HighlightApplier(this, monoFont)
    for (highlight in candidates) {
        when (highlight) {
            is LiteralHighlight -> applyLiteralHighlight(highlight, sourceText, lineWords, applier)
            is RegexHighlight -> applyRegexHighlight(highlight, sourceText, applier)
        }
    }
    return applier.result()
}

// Convenience for tests, benchmarks, and other non-hot-path callers: builds a throwaway index for a single
// call. Per-line production callers should build a [HighlightIndex] once per highlight-list change (see
// HighlightIndex) and reuse it, so the O(highlights) index build stays off the per-line path.
fun AnnotatedString.highlight(highlights: List<ViewHighlight>): AnnotatedStringHighlightResult = highlight(HighlightIndex(highlights))

/**
 * A reusable index over a highlight list that lets [highlight] skip the highlights that cannot match a
 * given line. A power user can have hundreds of highlights, almost none of which match any single line;
 * checking each one per line is O(highlights). Building this index once per highlight-list change turns
 * the per-line cost into O(line words + actual candidates).
 *
 * A whole-word literal can only occur in a line if every one of its word tokens is itself a word token of
 * that line, so each such highlight is filed under one representative "probe" token (its longest token,
 * which occurs in the fewest lines); a line need only consider highlights whose probe token it contains.
 * Highlights that cannot be excluded this way (regexes, partial-word literals, and literals made entirely
 * of non-word characters) are checked against every line.
 */
class HighlightIndex(
    val highlights: List<ViewHighlight>,
) {
    private class Indexed(
        val order: Int,
        val highlight: ViewHighlight,
    )

    // Checked against every line.
    private val unindexed = ArrayList<Indexed>()

    // Whole-word literals filed under their probe token.
    private val byProbeToken = HashMap<String, MutableList<Indexed>>()

    // Small lists, or lists with nothing probe-indexed, are scanned directly: tokenizing every line
    // and allocating a candidate list costs more than checking the few highlights in order.
    internal val scanAll: Boolean

    // Whether highlight() needs the line's word tokens: only probe-indexed whole-word literals consult them.
    internal val usesLineWords: Boolean

    internal val isEmpty: Boolean = highlights.isEmpty()

    init {
        highlights.forEachIndexed { order, highlight ->
            val probe = (highlight as? LiteralHighlight)?.takeIf { !it.matchPartialWord }?.probeToken
            val entry = Indexed(order, highlight)
            if (probe == null) {
                unindexed.add(entry)
            } else {
                byProbeToken.getOrPut(probe) { ArrayList() }.add(entry)
            }
        }
        scanAll = highlights.size <= DIRECT_SCAN_THRESHOLD || byProbeToken.isEmpty()
        usesLineWords = !scanAll
    }

    // The highlights that could match a line with these word tokens, in original (configured) order so
    // overlapping highlights resolve exactly as they would if the whole list were applied. Excluded
    // highlights are whole-word literals whose probe token is absent from the line, which therefore
    // cannot match and would add no styling.
    internal fun candidatesFor(lineWords: Set<String>): List<ViewHighlight> {
        if (scanAll) return highlights
        // Stay on a null list until something actually lands in it, so the common case of no matching
        // probe token allocates nothing beyond the emptyList() result.
        var matched: ArrayList<Indexed>? = if (unindexed.isEmpty()) null else ArrayList(unindexed)
        for (word in lineWords) {
            val bucket = byProbeToken[word] ?: continue
            val list = matched
            if (list == null) {
                val created = ArrayList<Indexed>(bucket.size)
                created.addAll(bucket)
                matched = created
            } else {
                list.addAll(bucket)
            }
        }
        val entries = matched ?: return emptyList()
        if (entries.isEmpty()) return emptyList()
        if (entries.size > 1) {
            entries.sortBy { it.order }
            return entries.map { it.highlight }
        }
        return listOf(entries[0].highlight)
    }

    // For diagnostics: how many highlights a line with these word tokens is actually checked against
    // (the rest are excluded by probe token). Lean — no list/sort allocation, since slow-line logging
    // calls it on the hot path's behalf.
    internal fun candidateCount(lineWords: Set<String>): Int {
        if (scanAll) return highlights.size
        var count = unindexed.size
        if (byProbeToken.isNotEmpty()) {
            for (word in lineWords) count += byProbeToken[word]?.size ?: 0
        }
        return count
    }
}

private fun applyLiteralHighlight(
    highlight: LiteralHighlight,
    text: String,
    lineWords: Set<String>?,
    applier: HighlightApplier,
) {
    val style = highlight.style ?: return
    val needle = highlight.literal
    val wordTokens = if (highlight.matchPartialWord) emptySet() else highlight.wordTokens
    // A whole-word literal can only occur in this line if every one of its word tokens is also a word
    // token of the line, so skip the scan when the line is missing any of them. This catches the common
    // non-matching highlights (often hundreds per line, including multi-word ones like "greater orc") with
    // an O(tokens) membership check instead of a case-insensitive scan of the whole line. The scan below
    // still confirms the actual match (adjacency, boundaries, and case for case-sensitive highlights).
    // Small lists are scanned directly without computing lineWords (null); for those the same check runs
    // only if a boundary match is found, so the result cannot change when unrelated highlights are added.
    if (lineWords != null && wordTokens.isNotEmpty() && !lineWords.containsAll(wordTokens)) {
        return
    }
    var tokensPresent: Boolean? = if (lineWords == null && wordTokens.isNotEmpty()) null else true
    val needleLen = needle.length
    var idx = text.indexOf(needle, startIndex = 0, ignoreCase = highlight.ignoreCase)
    while (idx >= 0) {
        val end = idx + needleLen
        if (highlight.matchPartialWord || isWordBoundary(text, idx, end)) {
            val present = tokensPresent ?: wordTokens.all { containsWordToken(text, it) }.also { tokensPresent = it }
            if (!present) return
            applier.apply(style, idx, end)
            idx = text.indexOf(needle, startIndex = end, ignoreCase = highlight.ignoreCase)
        } else {
            idx = text.indexOf(needle, startIndex = idx + 1, ignoreCase = highlight.ignoreCase)
        }
    }
}

// True when [text] contains [token] as one of its lowercased ASCII word tokens, the same notion
// wordTokensOf uses. A case-insensitive scan can match a non-ASCII character against an ASCII letter
// (e.g. U+212A KELVIN SIGN against 'k'), so every matched character must also be an ASCII word character.
private fun containsWordToken(
    text: String,
    token: String,
): Boolean {
    var idx = text.indexOf(token, startIndex = 0, ignoreCase = true)
    while (idx >= 0) {
        val end = idx + token.length
        if (isWordBoundary(text, idx, end) && (idx until end).all { isWordChar(text[it]) }) return true
        idx = text.indexOf(token, startIndex = idx + 1, ignoreCase = true)
    }
    return false
}

private fun applyRegexHighlight(
    highlight: RegexHighlight,
    text: String,
    applier: HighlightApplier,
) {
    highlight.regex.findAll(text).forEach { result ->
        for ((index, group) in result.groups.withIndex()) {
            if (group != null) {
                highlight.styles[index]?.let { style ->
                    val matchStart = group.range_.first
                    val matchEnd = group.range_.last + 1
                    applier.apply(style, matchStart, matchEnd)
                }
            }
        }
    }
}

// Applies highlight styles lazily: the Builder (and its copy of the source text and spans) is created
// only when a highlight actually matches, so a line with no matches returns the source AnnotatedString
// unchanged instead of copying it.
private class HighlightApplier(
    private val source: AnnotatedString,
    private val monoFont: FontConfig?,
) {
    private var builder: AnnotatedString.Builder? = null
    private var entireLineStyles: MutableList<StyleDefinition>? = null

    fun apply(
        style: StyleLayer,
        matchStart: Int,
        matchEnd: Int,
    ) {
        if (style.entireLine == true) {
            (entireLineStyles ?: ArrayList<StyleDefinition>().also { entireLineStyles = it })
                .add(style.toStyleDefinition())
            add(resolve(listOf(style)).toSpanStyle(monoFont), 0, source.length)
        } else {
            val spanStyle = resolve(listOf(style)).toSpanStyle(monoFont)
            add(spanStyle, matchStart, matchEnd)
            // Compose's span merge picks the most recently started active
            // style, so a wider highlight that started before a span would
            // lose to the span's color. Re-apply the highlight on each
            // overlapping span range so it starts at (or after) the link.
            source.spanStyles.forEach { linkRange ->
                val overlapStart = maxOf(linkRange.start, matchStart)
                val overlapEnd = minOf(linkRange.end, matchEnd)
                if (overlapStart < overlapEnd) add(spanStyle, overlapStart, overlapEnd)
            }
        }
    }

    private fun add(
        style: SpanStyle,
        start: Int,
        end: Int,
    ) {
        val target = builder ?: AnnotatedString.Builder(source).also { builder = it }
        target.addStyle(style, start, end)
    }

    fun result(): AnnotatedStringHighlightResult =
        AnnotatedStringHighlightResult(
            text = builder?.toAnnotatedString() ?: source,
            entireLineStyles = entireLineStyles ?: emptyList(),
        )
}

data class AnnotatedStringHighlightResult(
    val text: AnnotatedString,
    val entireLineStyles: List<StyleDefinition>,
)

expect fun AnnotatedString.Builder.markLinks(
    text: AnnotatedString,
    presets: Map<String, StyleLayer>,
)

expect val MatchGroup.range_: IntRange
