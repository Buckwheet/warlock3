package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.text.AnnotatedString
import warlockfe.warlock3.core.text.StyleDefinition

sealed interface StreamLine {
    val serialNumber: Long
}

/**
 * The rendered form of a text line: the annotated text and the entire-line style, produced together
 * by the same render pass.
 */
internal data class StreamLineContent(
    val text: AnnotatedString?,
    val entireLineStyle: StyleDefinition?,
)

/**
 * A text line in a stream. Its rendered content is produced on demand through [contentProvider] so
 * a buffered line costs only its source [warlockfe.warlock3.core.text.StyledString] until something
 * actually reads [text] or [entireLineStyle]. The public constructor takes already-rendered values
 * for callers outside the stream (tests, tooling).
 */
class StreamTextLine internal constructor(
    private val contentProvider: () -> StreamLineContent,
    private val plainTextProvider: () -> String,
    override val serialNumber: Long,
    val showWhenClosed: String?,
    val isPrompt: Boolean,
) : StreamLine {
    constructor(
        text: AnnotatedString?,
        entireLineStyle: StyleDefinition?,
        serialNumber: Long,
        showWhenClosed: String?,
        isPrompt: Boolean,
    ) : this(
        contentProvider = { StreamLineContent(text, entireLineStyle) },
        plainTextProvider = { text?.text ?: "" },
        serialNumber = serialNumber,
        showWhenClosed = showWhenClosed,
        isPrompt = isPrompt,
    )

    val text: AnnotatedString?
        get() = contentProvider().text

    val entireLineStyle: StyleDefinition?
        get() = contentProvider().entireLineStyle

    /**
     * Plain text resolved from the line's source (component variables substituted, no styling or
     * alterations) for filters and sound matching, without forcing an annotated render.
     */
    internal val plainText: String
        get() = plainTextProvider()
}

data class StreamImageLine(
    val url: String,
    override val serialNumber: Long,
) : StreamLine
