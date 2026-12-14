// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

/*
 * Editing images from the preview (select → delete / zoom).
 *
 * The parser stores, for every image it renders, the [ImageSpan] of its markup: offsets in the
 * `\n`-normalized text it parsed. A preview action calls [removeImageAt] or [resizeImageAt] with that
 * span and the editor text is replaced with the result. Offsets are mapped back to the raw text first,
 * so files with `\r\n` line endings keep them. Both functions re-check that the span still holds an
 * image and return null otherwise (stale preview), so an edit can never hit unrelated text.
 */

/** Markup of one image, `[start, end)` in the `\n`-normalized source. */
internal data class ImageSpan(val start: Int, val end: Int)

/** Zoom steps offered in the preview: percent of the text column, as in `width:50%` for HTML / PDF. */
internal val ImageZoomSteps = listOf(25, 50, 75, 100)

/** What the preview asks the editor to do with the selected image. */
internal sealed interface ImageEdit {
    val span: ImageSpan
    data class Remove(override val span: ImageSpan) : ImageEdit
    /** [percent] = null drops any explicit width (natural size, capped by the column). */
    data class Resize(override val span: ImageSpan, val percent: Int?) : ImageEdit
}

internal fun applyImageEdit(markdown: String, edit: ImageEdit): String? = when (edit) {
    is ImageEdit.Remove -> removeImageAt(markdown, edit.span)
    is ImageEdit.Resize -> resizeImageAt(markdown, edit.span, edit.percent)
}

/**
 * Deletes the image markup at [span]. When the image was alone on its line, the whole line goes and
 * the blank lines around it collapse to one, so no gap is left behind.
 */
internal fun removeImageAt(markdown: String, span: ImageSpan): String? {
    val (start, end) = rawRange(markdown, span) ?: return null
    if (!isImageMarkup(markdown.substring(start, end))) return null
    var lineStart = start
    while (lineStart > 0 && markdown[lineStart - 1] != '\n' && markdown[lineStart - 1] != '\r') lineStart--
    var lineEnd = end
    while (lineEnd < markdown.length && markdown[lineEnd] != '\n' && markdown[lineEnd] != '\r') lineEnd++
    val aloneOnLine = markdown.substring(lineStart, start).isBlank() && markdown.substring(end, lineEnd).isBlank()
    if (!aloneOnLine) return markdown.substring(0, start) + markdown.substring(end)

    // Drop the line with its line break, then squeeze 3+ consecutive breaks (2+ blank lines) to one blank line.
    val breakEnd = when {
        markdown.startsWith("\r\n", lineEnd) -> lineEnd + 2
        lineEnd < markdown.length -> lineEnd + 1
        else -> lineEnd
    }
    val before = markdown.substring(0, lineStart)
    val after = markdown.substring(breakEnd)
    val newline = if ("\r\n" in markdown) "\r\n" else "\n"
    val leadingBreaks = before.takeLastWhile { it == '\n' || it == '\r' }
    val trailingBreaks = after.takeWhile { it == '\n' || it == '\r' }
    val breaks = (leadingBreaks + trailingBreaks).replace("\r\n", "\n").length
    val kept = when {
        before.length == leadingBreaks.length -> "" // image was the first block
        after.length == trailingBreaks.length -> newline.repeat(minOf(breaks, 1)) // image was the last block
        else -> newline.repeat(breaks.coerceIn(1, 2))
    }
    return before.dropLast(leadingBreaks.length) + kept + after.drop(trailingBreaks.length)
}

/**
 * Sets the display width of the image at [span] to [percent] of the column (null = natural size).
 * The markup is rewritten as an `<img>` tag (Markdown has no width), keeping alt, source and alignment.
 * A Markdown image with no width asked stays Markdown.
 */
internal fun resizeImageAt(markdown: String, span: ImageSpan, percent: Int?): String? {
    val (start, end) = rawRange(markdown, span) ?: return null
    val markup = markdown.substring(start, end)
    val image = parsePreviewImage(markup) ?: return null
    if (percent == null && !markup.trimStart().startsWith("<")) return markdown
    val resized = imageHtml(image.alt, image.source, image.alignment, percent?.coerceIn(1, 100))
    return markdown.substring(0, start) + resized + markdown.substring(end)
}

/** Block `<img>` as the toolbar inserts it, plus `width:N%` when [widthPercent] is set. */
internal fun imageHtml(alt: String, source: String, alignment: ImageAlignment, widthPercent: Int? = null): String {
    val margins = when (alignment) {
        ImageAlignment.Left -> "margin-left:0;margin-right:auto;"
        ImageAlignment.Center -> "margin-left:auto;margin-right:auto;"
        ImageAlignment.Right -> "margin-left:auto;margin-right:0;"
    }
    val width = widthPercent?.let { "width:$it%;" }.orEmpty()
    return "<img src=\"${escapeHtmlAttribute(source)}\" alt=\"${escapeHtmlAttribute(alt)}\" style=\"display:block;max-width:100%;$width$margins\" />"
}

/** True for a Markdown image (inline, reference or block) or an `<img>` tag. */
private fun isImageMarkup(markup: String): Boolean {
    val trimmed = markup.trim()
    return trimmed.startsWith("![") || parsePreviewImage(trimmed) != null
}

/** Maps a span over the `\n`-normalized text to raw offsets (`\r\n` counts as one char there). */
private fun rawRange(markdown: String, span: ImageSpan): Pair<Int, Int>? {
    if (span.start < 0 || span.end <= span.start) return null
    var normalized = 0
    var raw = 0
    var rawStart = -1
    while (raw <= markdown.length) {
        if (normalized == span.start && rawStart < 0) rawStart = raw
        if (normalized == span.end) return rawStart to raw
        if (raw == markdown.length) break
        raw += if (markdown[raw] == '\r' && raw + 1 < markdown.length && markdown[raw + 1] == '\n') 2 else 1
        normalized++
    }
    return null
}
