// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import coil3.compose.AsyncImage
import androidx.compose.ui.graphics.FilterQuality
import kotlinx.coroutines.delay

internal sealed interface MdInline {
    data class Text(val value: String) : MdInline
    data class Code(val value: String) : MdInline
    data class Bold(val children: List<MdInline>) : MdInline
    data class Italic(val children: List<MdInline>) : MdInline
    data class Strike(val children: List<MdInline>) : MdInline
    data class Link(val children: List<MdInline>, val url: String) : MdInline
    data class Image(val alt: String, val source: String, val span: ImageSpan? = null) : MdInline
    data class Styled(val children: List<MdInline>, val look: InlineLook) : MdInline
}

internal enum class InlineBaseline { None, Sup, Sub }

internal data class InlineLook(
    val color: Color? = null,
    val background: Color? = null,
    val fontWeight: FontWeight? = null,
    val fontStyle: FontStyle? = null,
    val decoration: TextDecoration? = null,
    val baseline: InlineBaseline = InlineBaseline.None,
    val monospace: Boolean = false,
    val scale: Float = 1f,
    val pad: Boolean = false,
)

internal sealed interface MdBlock {
    data class Heading(val level: Int, val inlines: List<MdInline>) : MdBlock
    data class Paragraph(val inlines: List<MdInline>) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class Bullets(val items: List<BulletItem>) : MdBlock
    /** Ordered list: item i shows number [start] + i. */
    data class Numbers(val start: Int, val items: List<BulletItem>) : MdBlock
    data class Code(val text: String, val language: String? = null) : MdBlock
    data class Table(val header: List<List<MdInline>>, val aligns: List<MdAlign>, val rows: List<List<List<MdInline>>>) : MdBlock
    data class Image(val image: PreviewImage, val span: ImageSpan? = null) : MdBlock
    data object Rule : MdBlock
}

internal enum class MdAlign { Left, Center, Right }

/**
 * A list item: [inlines] is its first paragraph, [blocks] what follows (more paragraphs, nested lists, code…).
 * [line] is the 0-based source line of the item, used to toggle task items from the preview (-1 = unknown).
 */
internal data class BulletItem(
    val checked: Boolean?,
    val inlines: List<MdInline>,
    val line: Int = -1,
    val blocks: List<MdBlock> = emptyList(),
)


/** Folder of the previewed document: relative image sources are resolved against it. */
internal val LocalDocumentDirectory = staticCompositionLocalOf<String?> { null }

/** Applies a delete / zoom of a selected preview image to the editor text; null = images not selectable. */
internal val LocalImageEditor = staticCompositionLocalOf<((ImageEdit) -> Unit)?> { null }

/** Called with the source line of a task item when its checkbox is clicked; null = read-only preview. */
internal val LocalTaskToggle = staticCompositionLocalOf<((Int) -> Unit)?> { null }

@Composable
internal fun MarkdownDocument(markdown: String, imageUnsupported: String) {
    val blocks = remember(markdown) { parseMarkdown(markdown) }
    val search = LocalPreviewSearch.current
    val query = search?.query.orEmpty()
    // Global ordinal of the first rendered hit in each block, in render order.
    val bases = remember(blocks, query) { blocks.runningFold(0) { acc, block -> acc + searchCount(block, query) } }
    val total = bases.last()
    // Pair the current source match with the rendered hit of the same order (clamped).
    val clamped = search?.takeIf { it.current >= 0 && total > 0 }?.let {
        PreviewSearch(it.query, it.current.coerceAtMost(total - 1), it.soft, it.strong, it.anchor)
    } ?: search?.let { PreviewSearch(it.query, -1, it.soft, it.strong, it.anchor) }
    CompositionLocalProvider(LocalPreviewSearch provides clamped) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
            blocks.forEachIndexed { index, block -> MarkdownBlock(block, imageUnsupported, bases[index]) }
        }
    }
}

/**
 * Number of search hits in the rendered text of [block]. It walks the units in the same
 * order as [MarkdownBlock] renders them, so the running sums are the ordinals used for highlighting.
 */
internal fun searchCount(block: MdBlock, query: String): Int {
    if (query.length < MIN_SEARCH_LENGTH) return 0
    return when (block) {
        is MdBlock.Heading -> richCount(block.inlines, query)
        is MdBlock.Paragraph -> richCount(block.inlines, query)
        is MdBlock.Quote -> block.blocks.sumOf { searchCount(it, query) }
        is MdBlock.Bullets -> block.items.sumOf { itemCount(it, query) }
        is MdBlock.Numbers -> block.items.sumOf { itemCount(it, query) }
        // A rendered diagram has no searchable text runs: its hits are not counted (nor highlighted).
        is MdBlock.Code -> if (isMermaidLanguage(block.language) && parseMermaidFlowchart(block.text) != null) 0
            else findMatches(block.text.ifEmpty { " " }, query).size
        is MdBlock.Table -> (block.header + block.rows.flatMap { row -> List(block.header.size.coerceAtLeast(1)) { row.getOrElse(it) { emptyList() } } })
            .sumOf { richCount(it, query) }
        is MdBlock.Image, MdBlock.Rule -> 0
    }
}

/** Hits per text run of a [RichText] (images split the runs and are not searched). */
private fun richRunCounts(inlines: List<MdInline>, query: String): List<Int> =
    splitByImages(inlines).map { segment ->
        if (segment is RichSegment.TextRun) findMatches(renderedText(segment.inlines), query).size else 0
    }

private fun richCount(inlines: List<MdInline>, query: String): Int = richRunCounts(inlines, query).sum()

private fun itemCount(item: BulletItem, query: String): Int =
    richCount(item.inlines, query) + item.blocks.sumOf { searchCount(it, query) }

/** Plain text exactly as [appendInlines] emits it (thin spaces around code and padded spans included). */
internal fun renderedText(inlines: List<MdInline>): String = buildString {
    fun walk(items: List<MdInline>) {
        items.forEach { item ->
            when (item) {
                is MdInline.Text -> append(item.value)
                is MdInline.Code -> append("\u2009").append(item.value).append("\u2009")
                is MdInline.Bold -> walk(item.children)
                is MdInline.Italic -> walk(item.children)
                is MdInline.Strike -> walk(item.children)
                is MdInline.Link -> walk(item.children)
                is MdInline.Image -> append(item.alt.ifEmpty { item.source })
                is MdInline.Styled -> if (item.look.pad) {
                    append("\u2009"); walk(item.children); append("\u2009")
                } else walk(item.children)
            }
        }
    }
    walk(inlines)
}

@Composable
private fun MarkdownBlock(block: MdBlock, imageUnsupported: String, base: Int = 0) {
    val query = LocalPreviewSearch.current?.query.orEmpty()
    val colors = KomdTheme.colors
    when (block) {
        is MdBlock.Heading -> {
            val (size, line, top, bottom, weight) = when (block.level) {
                1 -> HeadingStyle(36.sp, 42.sp, 2.dp, 12.dp, FontWeight.Bold)
                2 -> HeadingStyle(26.sp, 32.sp, 28.dp, 22.dp, FontWeight.Bold)
                3 -> HeadingStyle(20.sp, 26.sp, 22.dp, 18.dp, FontWeight.SemiBold)
                else -> HeadingStyle(17.sp, 24.sp, 18.dp, 6.dp, FontWeight.SemiBold)
            }
            RichText(
                block.inlines,
                TextStyle(color = colors.heading, fontSize = size, lineHeight = line, fontWeight = weight),
                colors.heading,
                Modifier.fillMaxWidth().padding(top = top, bottom = bottom),
                base = base
            )
        }
        is MdBlock.Paragraph -> {
            val breaks = lineBreakOnlyCount(block.inlines)
            if (breaks > 0) {
                // A paragraph made only of <br>: one empty line per break, like the HTML / PDF export.
                val lineHeight = with(LocalDensity.current) { bodyStyle(colors).lineHeight.toDp() }
                Spacer(Modifier.fillMaxWidth().height(lineHeight * breaks + 14.dp))
            } else RichText(
                block.inlines,
                bodyStyle(colors),
                colors.foreground,
                Modifier.fillMaxWidth().padding(bottom = 14.dp),
                base = base
            )
        }
        is MdBlock.Quote -> {
            val bar = colors.accent
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = 4.dp, bottom = 16.dp)) {
                Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(bar))
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    var childBase = base
                    block.blocks.forEach { child ->
                        MarkdownBlock(child, imageUnsupported, childBase)
                        childBase += searchCount(child, query)
                    }
                }
            }
        }
        is MdBlock.Bullets, is MdBlock.Numbers -> ListBlock(block, imageUnsupported, base, nested = false)
        is MdBlock.Code -> if (isMermaidLanguage(block.language)) {
            MermaidBlock(block.text, base) { CodeBlock(block.text, base) }
        } else CodeBlock(block.text, base)
        is MdBlock.Table -> MarkdownTable(block, base)
        is MdBlock.Image -> MarkdownImage(block.image, imageUnsupported, block.span, zoomable = true)
        MdBlock.Rule -> Box(
            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 18.dp).height(1.dp).background(colors.divider)
        )
    }
}

/** A bullet or numbered list; [nested] lists (inside an item) sit tighter. Tasks show a checkbox instead of the marker. */
@Composable
private fun ListBlock(block: MdBlock, imageUnsupported: String, base: Int, nested: Boolean) {
    val colors = KomdTheme.colors
    when (block) {
        is MdBlock.Bullets -> ListItems(block.items, imageUnsupported, base, nested) { _ ->
            Text("•", Modifier.width(22.dp), color = colors.accent, fontSize = 16.sp, lineHeight = 26.sp)
        }
        is MdBlock.Numbers -> ListItems(block.items, imageUnsupported, base, nested) { index ->
            Text(
                "${block.start + index}.",
                Modifier.widthIn(min = 28.dp).padding(end = 6.dp),
                color = colors.foreground,
                fontSize = 16.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Medium
            )
        }
        else -> Unit
    }
}

@Composable
private fun ListItems(
    items: List<BulletItem>,
    imageUnsupported: String,
    base: Int,
    nested: Boolean,
    marker: @Composable (Int) -> Unit,
) {
    val query = LocalPreviewSearch.current?.query.orEmpty()
    val colors = KomdTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(top = if (nested) 4.dp else 0.dp, bottom = if (nested) 0.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (nested) 4.dp else 8.dp),
    ) {
        var itemBase = base
        items.forEachIndexed { index, item ->
            val thisBase = itemBase
            itemBase += itemCount(item, query)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                if (item.checked == null) marker(index)
                else {
                    val onToggle = LocalTaskToggle.current
                    val markModifier = Modifier.padding(top = 4.dp, end = 10.dp)
                    TaskMark(
                        item.checked,
                        if (onToggle != null && item.line >= 0) {
                            markModifier.clip(CircleShape)
                                .pointerHoverIcon(PointerIcon.Hand)
                                .toggleable(value = item.checked, role = Role.Checkbox) { onToggle(item.line) }
                        } else markModifier
                    )
                }
                Column(Modifier.weight(1f)) {
                    if (item.inlines.isNotEmpty()) {
                        RichText(item.inlines, bodyStyle(colors), colors.foreground, Modifier.fillMaxWidth(), base = thisBase)
                    }
                    var childBase = thisBase + richCount(item.inlines, query)
                    item.blocks.forEachIndexed { childIndex, child ->
                        if (child is MdBlock.Bullets || child is MdBlock.Numbers) {
                            ListBlock(child, imageUnsupported, childBase, nested = true)
                        } else {
                            if (childIndex > 0 || item.inlines.isNotEmpty()) Spacer(Modifier.height(10.dp))
                            MarkdownBlock(child, imageUnsupported, childBase)
                        }
                        childBase += searchCount(child, query)
                    }
                }
            }
        }
    }
}

private data class HeadingStyle(
    val size: androidx.compose.ui.unit.TextUnit,
    val line: androidx.compose.ui.unit.TextUnit,
    val top: Dp,
    val bottom: Dp,
    val weight: FontWeight,
)

@Composable
private fun TaskMark(checked: Boolean, modifier: Modifier = Modifier) {
    val colors = KomdTheme.colors
    val fill = colors.accent
    val ring = colors.faint
    val check = colors.onAccent
    Canvas(modifier.size(18.dp)) {
        if (checked) {
            drawCircle(fill)
            val mark = Path().apply {
                moveTo(size.width * 0.28f, size.height * 0.52f)
                lineTo(size.width * 0.44f, size.height * 0.68f)
                lineTo(size.width * 0.74f, size.height * 0.34f)
            }
            drawPath(
                mark,
                check,
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        } else {
            drawCircle(ring, style = Stroke(width = 1.5.dp.toPx()))
        }
    }
}

@Composable
private fun CodeBlock(code: String, base: Int = 0) {
    val ui = LocalUiStrings.current
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }
    val colors = KomdTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp)
            .clip(shape)
            .border(1.dp, colors.divider, shape)
            .background(colors.codeBackground)
    ) {
        val palette = if (colors.isDark) darkCodePalette else lightCodePalette
        val syntax = remember(code, palette) { highlightCode(code.ifEmpty { " " }, palette) }
        val hit = rememberSearchHighlight(syntax, base)
        Text(
            hit.text,
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 18.dp, end = 88.dp, top = 16.dp, bottom = 16.dp).then(hit.modifier),
            onTextLayout = hit.onTextLayout,
            color = colors.codeText,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.5.sp,
            lineHeight = 22.sp
        )
        DisableSelection {
            Text(
                if (copied) ui.copied else ui.copyCode,
                Modifier.align(Alignment.TopEnd).padding(8.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(colors.background)
                    .border(1.dp, colors.divider, RoundedCornerShape(7.dp))
                    .clickable {
                        clipboard.setText(AnnotatedString(code))
                        copied = true
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                color = colors.secondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

/** Syntax colors of code blocks, tuned for the Ink light and dark surfaces. */
private data class CodePalette(val keyword: Color, val declare: Color, val returns: Color, val string: Color, val comment: Color, val number: Color)

private val lightCodePalette = CodePalette(
    keyword = Color(0xFF0A84C2), declare = Color(0xFF17345A), returns = Color(0xFFC2410C),
    string = Color(0xFF0F7B6C), comment = Color(0xFF8A93A6), number = Color(0xFFB45309),
)
private val darkCodePalette = CodePalette(
    keyword = Color(0xFF7DCBF5), declare = Color(0xFFB4C6FF), returns = Color(0xFFFFA48A),
    string = Color(0xFF7FD6C2), comment = Color(0xFF6B7891), number = Color(0xFFF5C27D),
)

private val codeDeclarations = setOf("def", "class", "fun", "function", "fn", "func", "interface", "struct", "enum", "trait")
private val codeReturns = setOf("return", "yield", "throw", "raise")
private val codeWords = setOf(
    "if", "elif", "else", "for", "while", "in", "is", "and", "or", "not", "as", "with",
    "import", "from", "try", "except", "finally", "pass", "break", "continue", "lambda",
    "None", "True", "False", "val", "var", "when", "object", "package", "const", "let",
    "new", "this", "public", "private", "static", "void", "null", "undefined", "async",
    "await", "switch", "case", "default", "typeof", "instanceof", "mut", "impl", "pub",
    "use", "mod", "match", "loop", "where", "data", "sealed", "override", "open"
)

private fun highlightCode(code: String, palette: CodePalette) = buildAnnotatedString {
    var index = 0
    while (index < code.length) {
        val char = code[index]
        when {
            char == '#' || (char == '/' && code.getOrNull(index + 1) == '/') -> {
                val end = code.indexOf('\n', index).let { if (it < 0) code.length else it }
                withStyle(SpanStyle(color = palette.comment)) { append(code.substring(index, end)) }
                index = end
            }
            char == '"' || char == '\'' -> {
                val triple = code.startsWith("$char$char$char", index)
                val quote = if (triple) "$char$char$char" else char.toString()
                var cursor = index + quote.length
                while (cursor < code.length) {
                    if (code[cursor] == '\\') {
                        cursor += 2
                        continue
                    }
                    if (code.startsWith(quote, cursor)) {
                        cursor += quote.length
                        break
                    }
                    cursor++
                }
                withStyle(SpanStyle(color = palette.string)) { append(code.substring(index, cursor.coerceAtMost(code.length))) }
                index = cursor
            }
            char.isDigit() -> {
                var cursor = index + 1
                while (cursor < code.length && (code[cursor].isDigit() || code[cursor] == '.')) cursor++
                withStyle(SpanStyle(color = palette.number)) { append(code.substring(index, cursor)) }
                index = cursor
            }
            char.isLetter() || char == '_' -> {
                var cursor = index + 1
                while (cursor < code.length && (code[cursor].isLetterOrDigit() || code[cursor] == '_')) cursor++
                val word = code.substring(index, cursor)
                val color = when (word) {
                    in codeDeclarations -> palette.declare
                    in codeReturns -> palette.returns
                    in codeWords -> palette.keyword
                    else -> null
                }
                if (color == null) append(word) else withStyle(SpanStyle(color = color)) { append(word) }
                index = cursor
            }
            else -> {
                append(char)
                index++
            }
        }
    }
}

/** Number of `<br>` in a paragraph that holds nothing else (spaces aside), 0 otherwise. */
internal fun lineBreakOnlyCount(inlines: List<MdInline>): Int {
    if (inlines.isEmpty() || inlines.any { it !is MdInline.Text }) return 0
    val text = inlines.joinToString("") { (it as MdInline.Text).value }
    return if (text.isBlank()) text.count { it == '\n' } else 0
}

private fun bodyStyle(colors: KomdColors) = TextStyle(
    color = colors.foreground,
    fontSize = 16.5.sp,
    lineHeight = 27.sp,
    fontWeight = FontWeight.Normal
)

@Composable
private fun MarkdownTable(table: MdBlock.Table, base: Int = 0) {
    val query = LocalPreviewSearch.current?.query.orEmpty()
    val colors = KomdTheme.colors
    val headerBg = colors.codeBackground
    val grid = colors.divider
    val cols = table.header.size.coerceAtLeast(1)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
        val minCol = 152.dp
        val natural = minCol * cols
        val target = if (maxWidth != Dp.Infinity && maxWidth >= natural) maxWidth else natural
        val colWidth = target / cols
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Column(Modifier.width(colWidth * cols).border(1.dp, grid)) {
                var rowBase = base
                TableRow(table.header, table.aligns, colWidth, header = true, headerBg, grid, colors, rowBase)
                rowBase += table.header.sumOf { richCount(it, query) }
                table.rows.forEach { row ->
                    Box(Modifier.fillMaxWidth().height(1.dp).background(grid))
                    val padded = List(cols) { index -> row.getOrElse(index) { emptyList() } }
                    TableRow(padded, table.aligns, colWidth, header = false, Color.Transparent, grid, colors, rowBase)
                    rowBase += padded.sumOf { richCount(it, query) }
                }
            }
        }
    }
}

@Composable
private fun TableRow(
    cells: List<List<MdInline>>,
    aligns: List<MdAlign>,
    colWidth: Dp,
    header: Boolean,
    background: Color,
    grid: Color,
    colors: KomdColors,
    base: Int = 0,
) {
    val query = LocalPreviewSearch.current?.query.orEmpty()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).background(background)) {
        var cellBase = base
        cells.forEachIndexed { index, cell ->
            val thisBase = cellBase
            cellBase += richCount(cell, query)
            if (index > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(grid))
            val align = aligns.getOrElse(index) { MdAlign.Left }
            val textAlign = if (header) TextAlign.Center else when (align) {
                MdAlign.Left -> TextAlign.Start
                MdAlign.Center -> TextAlign.Center
                MdAlign.Right -> TextAlign.End
            }
            Box(
                Modifier.width(colWidth).padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = if (header || align == MdAlign.Center) Alignment.Center else Alignment.CenterStart
            ) {
                RichText(
                    cell,
                    TextStyle(
                        color = colors.foreground,
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                        textAlign = textAlign
                    ),
                    colors.foreground,
                    Modifier.fillMaxWidth(),
                    textAlign,
                    base = thisBase
                )
            }
        }
    }
}

/**
 * A preview image. With an editor ([LocalImageEditor]) and a source [span] it is selectable:
 * click = focus = selected (accent ring + toolbar), Delete/Backspace removes its markup, Esc deselects,
 * a click elsewhere moves focus away and deselects. [zoomable] adds the width chips (block images only).
 */
@Composable
private fun MarkdownImage(image: PreviewImage, imageUnsupported: String, span: ImageSpan? = null, zoomable: Boolean = false) {
    val colors = KomdTheme.colors
    val model = resolveImageModel(image.source, LocalDocumentDirectory.current)
    val editor = LocalImageEditor.current.takeIf { span != null }
    if (model == null) {
        Text(
            imageUnsupported.replace("{source}", image.source),
            Modifier.padding(bottom = 12.dp),
            color = colors.secondary,
            fontSize = 13.sp
        )
        return
    }
    val alignment = when (image.alignment) {
        ImageAlignment.Left -> Alignment.CenterStart
        ImageAlignment.Center -> Alignment.Center
        ImageAlignment.Right -> Alignment.CenterEnd
    }
    var selected by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
        if (editor != null && span != null && selected) {
            DisableSelection {
                ImageToolbar(image, zoomable, Modifier.align(
                    when (image.alignment) {
                        ImageAlignment.Left -> Alignment.Start
                        ImageAlignment.Center -> Alignment.CenterHorizontally
                        ImageAlignment.Right -> Alignment.End
                    }
                ), onResize = { percent ->
                    editor(ImageEdit.Resize(span, percent))
                    focus.requestFocus()
                }, onDelete = { editor(ImageEdit.Remove(span)) })
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
            // Like GitHub's `max-width:100%`: natural size, capped only by the column width. The old
            // 420dp height cap shrank a 1080×2404 phone screenshot to ~18% and made its text unreadable.
            val sizeModifier = when {
                image.widthPercent != null -> Modifier.fillMaxWidth(image.widthPercent / 100f)
                image.width != null -> Modifier.width(image.width.dp)
                else -> Modifier
            }
            val selectModifier = if (editor != null && span != null) {
                Modifier
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Delete, Key.Backspace -> { editor(ImageEdit.Remove(span)); true }
                            Key.Escape -> { focusManager.clearFocus(); true }
                            else -> false
                        }
                    }
                    .onFocusChanged { selected = it.isFocused }
                    .focusRequester(focus)
                    .focusable()
                    .pointerHoverIcon(PointerIcon.Hand)
                    .pointerInput(span) { detectTapGestures { focus.requestFocus() } }
                    .border(2.dp, if (selected) colors.accent else Color.Transparent, RoundedCornerShape(3.dp))
                    .padding(2.dp)
            } else Modifier
            AsyncImage(
                model = model,
                contentDescription = image.alt,
                contentScale = ContentScale.Fit,
                // Default is Low (bilinear, no mipmaps): downscaling a 1080×2404 screenshot to ~420dp
                // aliases text badly. High uses mipmapped/cubic sampling on Skia.
                filterQuality = FilterQuality.High,
                modifier = sizeModifier.then(selectModifier)
            )
        }
    }
}

/** Chips shown above a selected image: zoom steps (percent of the column), natural size, delete. */
@Composable
private fun ImageToolbar(
    image: PreviewImage,
    zoomable: Boolean,
    modifier: Modifier,
    onResize: (Int?) -> Unit,
    onDelete: () -> Unit,
) {
    val colors = KomdTheme.colors
    val ui = LocalUiStrings.current
    Row(
        modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(8.dp)).background(colors.chrome)
            .border(1.dp, colors.divider, RoundedCornerShape(8.dp)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        @Composable
        fun chip(label: String, active: Boolean, onTap: () -> Unit) {
            // Tap gestures, not clickable: a click must not take focus from the image (= keep it selected).
            Text(
                label,
                Modifier.clip(RoundedCornerShape(6.dp))
                    .background(if (active) colors.accentSoft else Color.Transparent)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .pointerInput(label) { detectTapGestures { onTap() } }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                color = if (active) colors.accent else colors.foreground,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
            )
        }
        if (zoomable) {
            ImageZoomSteps.forEach { percent -> chip("$percent%", image.widthPercent == percent) { onResize(percent) } }
            chip(ui.imageOriginalSize, image.widthPercent == null && image.width == null) { onResize(null) }
            Box(Modifier.padding(horizontal = 3.dp).width(1.dp).height(16.dp).background(colors.divider))
        }
        KomdTooltip(ui.deleteImage, "⌫") {
            Box(
                Modifier.clip(RoundedCornerShape(6.dp))
                    .pointerHoverIcon(PointerIcon.Hand)
                    .pointerInput(Unit) { detectTapGestures { onDelete() } }
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) { KomdIcon(KomdIcons.Trash, colors.secondary, size = 15.dp) }
        }
    }
}

private sealed interface RichSegment {
    data class TextRun(val inlines: List<MdInline>) : RichSegment
    data class ImageRun(val alt: String, val source: String, val span: ImageSpan?) : RichSegment
}

@Composable
private fun RichText(
    inlines: List<MdInline>,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start,
    base: Int = 0,
) {
    val segments = remember(inlines) { splitByImages(inlines) }
    if (segments.size == 1 && segments.first() is RichSegment.TextRun) {
        InlineText((segments.first() as RichSegment.TextRun).inlines, style, color, modifier, textAlign, base)
        return
    }
    val query = LocalPreviewSearch.current?.query.orEmpty()
    val runBases = remember(inlines, query) { richRunCounts(inlines, query).runningFold(base) { acc, n -> acc + n } }
    Column(modifier) {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is RichSegment.TextRun -> InlineText(segment.inlines, style, color, Modifier.fillMaxWidth(), textAlign, runBases[index])
                // Inline images can be selected and deleted; zoom needs an <img> block of its own.
                is RichSegment.ImageRun -> MarkdownImage(
                    PreviewImage(segment.alt, segment.source, ImageAlignment.Left),
                    segment.source,
                    segment.span,
                    zoomable = false
                )
            }
        }
    }
}

@Composable
private fun InlineText(
    inlines: List<MdInline>,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start,
    base: Int = 0,
) {
    val colors = KomdTheme.colors
    val annotated = remember(inlines, color, colors.accent, colors.codeBackground, style.fontSize) {
        buildAnnotatedString {
            appendInlines(inlines, SpanStyle(color = color), colors, style.fontSize)
        }
    }
    val hit = rememberSearchHighlight(annotated, base)
    Text(hit.text, modifier.then(hit.modifier), style = style, textAlign = textAlign, onTextLayout = hit.onTextLayout)
}

private fun androidx.compose.ui.text.AnnotatedString.Builder.appendInlines(
    inlines: List<MdInline>,
    extra: SpanStyle,
    colors: KomdColors,
    fontSize: TextUnit,
) {
    inlines.forEach { item ->
        when (item) {
            is MdInline.Text -> withStyle(extra) { append(item.value) }
            is MdInline.Code -> withStyle(
                extra.merge(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Normal,
                        fontStyle = FontStyle.Normal,
                        background = colors.codeBackground,
                        fontSize = fontSize * 0.9f
                    )
                )
            ) {
                append("\u2009")
                append(item.value)
                append("\u2009")
            }
            is MdInline.Bold -> appendInlines(item.children, extra.merge(SpanStyle(fontWeight = FontWeight.Bold)), colors, fontSize)
            is MdInline.Italic -> appendInlines(item.children, extra.merge(SpanStyle(fontStyle = FontStyle.Italic)), colors, fontSize)
            is MdInline.Strike -> appendInlines(
                item.children,
                extra.merge(SpanStyle(textDecoration = TextDecoration.LineThrough)),
                colors,
                fontSize
            )
            is MdInline.Link -> withLink(
                LinkAnnotation.Url(
                    item.url,
                    TextLinkStyles(
                        style = extra.merge(
                            SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline)
                        )
                    )
                )
            ) {
                appendInlines(item.children, SpanStyle(), colors, fontSize)
            }
            is MdInline.Image -> withStyle(extra) { append(item.alt.ifEmpty { item.source }) }
            is MdInline.Styled -> appendStyled(item, extra, colors, fontSize)
        }
    }
}

private fun androidx.compose.ui.text.AnnotatedString.Builder.appendStyled(
    item: MdInline.Styled,
    extra: SpanStyle,
    colors: KomdColors,
    fontSize: TextUnit,
) {
    val look = item.look
    val size = if (look.scale != 1f) fontSize * look.scale else fontSize
    var span = extra
    look.color?.let { span = span.merge(SpanStyle(color = it)) }
    look.background?.let { span = span.merge(SpanStyle(background = it)) }
    look.fontWeight?.let { span = span.merge(SpanStyle(fontWeight = it)) }
    look.fontStyle?.let { span = span.merge(SpanStyle(fontStyle = it)) }
    if (look.monospace) span = span.merge(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = look.fontWeight ?: FontWeight.Medium))
    if (look.scale != 1f) span = span.merge(SpanStyle(fontSize = size))
    val decorations = listOfNotNull(extra.textDecoration, look.decoration)
    if (decorations.isNotEmpty()) span = span.merge(SpanStyle(textDecoration = TextDecoration.combine(decorations)))
    val shift = when (look.baseline) {
        InlineBaseline.Sup -> BaselineShift.Superscript
        InlineBaseline.Sub -> BaselineShift.Subscript
        InlineBaseline.None -> null
    }
    if (shift != null) span = span.merge(SpanStyle(baselineShift = shift))
    if (look.pad) {
        withStyle(span) {
            append("\u2009")
            appendInlines(item.children, span, colors, size)
            append("\u2009")
        }
    } else {
        appendInlines(item.children, span, colors, size)
    }
}

private fun splitByImages(inlines: List<MdInline>): List<RichSegment> {
    val segments = mutableListOf<RichSegment>()
    val buffer = mutableListOf<MdInline>()
    fun flush() {
        if (buffer.isNotEmpty()) {
            segments += RichSegment.TextRun(buffer.toList())
            buffer.clear()
        }
    }
    inlines.forEach { item ->
        if (item is MdInline.Image) {
            flush()
            segments += RichSegment.ImageRun(item.alt, item.source, item.span)
        } else buffer += item
    }
    flush()
    return segments
}

internal fun parseHtmlAttributes(raw: String): Map<String, String> {
    val source = raw.trim().removeSuffix("/").trim()
    val attrs = mutableMapOf<String, String>()
    var index = 0
    while (index < source.length) {
        while (index < source.length && source[index].isWhitespace()) index++
        if (index >= source.length) break
        val nameStart = index
        while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '-' || source[index] == ':')) index++
        val name = source.substring(nameStart, index).lowercase()
        while (index < source.length && source[index].isWhitespace()) index++
        if (name.isEmpty()) {
            index++
            continue
        }
        if (index >= source.length || source[index] != '=') {
            attrs[name] = ""
            continue
        }
        index++
        while (index < source.length && source[index].isWhitespace()) index++
        if (index >= source.length) break
        val quote = source[index]
        if (quote == '"' || quote == '\'') {
            val end = source.indexOf(quote, index + 1)
            if (end < 0) break
            attrs[name] = decodeBasicEntities(source.substring(index + 1, end))
            index = end + 1
        } else {
            val end = source.indexOfAny(charArrayOf(' ', '\t', '\n'), index).let { if (it < 0) source.length else it }
            attrs[name] = decodeBasicEntities(source.substring(index, end))
            index = end
        }
    }
    return attrs
}

internal fun htmlInline(name: String, attrs: Map<String, String>, children: List<MdInline>): MdInline {
    var look = cssLook(attrs["style"].orEmpty())
    attrs["color"]?.let { parseCssColor(it) }?.let { if (look.color == null) look = look.copy(color = it) }
    look = when (name) {
        "mark" -> look.copy(
            background = look.background ?: Color(0xFFFFF3A0),
            color = look.color ?: Color(0xFF2A2416)
        )
        "sup" -> look.copy(baseline = InlineBaseline.Sup, scale = if (look.scale == 1f) 0.72f else look.scale)
        "sub" -> look.copy(baseline = InlineBaseline.Sub, scale = if (look.scale == 1f) 0.72f else look.scale)
        "kbd" -> look.copy(
            background = look.background ?: Color(0xFFF3F4F6),
            color = look.color ?: Color(0xFF1F2933),
            monospace = true,
            scale = if (look.scale == 1f) 0.86f else look.scale,
            pad = true,
            fontWeight = look.fontWeight ?: FontWeight.Medium
        )
        "b", "strong" -> look.copy(fontWeight = FontWeight.Bold)
        "i", "em" -> look.copy(fontStyle = FontStyle.Italic)
        "u" -> look.copy(decoration = TextDecoration.Underline)
        "s", "del", "strike" -> look.copy(decoration = TextDecoration.LineThrough)
        "code" -> look.copy(monospace = true, pad = true, scale = if (look.scale == 1f) 0.9f else look.scale)
        else -> look
    }
    val bare = look.color == null && look.background == null && look.fontWeight == null && look.fontStyle == null &&
        look.decoration == null && look.baseline == InlineBaseline.None && !look.monospace && look.scale == 1f && !look.pad
    return if (bare) MdInline.Styled(children, InlineLook()) else MdInline.Styled(children, look)
}

private fun cssLook(style: String): InlineLook {
    if (style.isBlank()) return InlineLook()
    var look = InlineLook()
    style.split(';').forEach { declaration ->
        val parts = declaration.split(':', limit = 2)
        if (parts.size < 2) return@forEach
        val key = parts[0].trim().lowercase()
        val value = parts[1].substringBefore("!important").trim().lowercase()
        when (key) {
            "color" -> parseCssColor(value)?.let { look = look.copy(color = it) }
            "background", "background-color" -> parseCssColor(value)?.let { look = look.copy(background = it) }
            "font-weight" -> if (value == "bold" || value == "bolder" || (value.toIntOrNull() ?: 0) >= 600) {
                look = look.copy(fontWeight = FontWeight.Bold)
            }
            "font-style" -> if (value == "italic" || value == "oblique") look = look.copy(fontStyle = FontStyle.Italic)
            "text-decoration", "text-decoration-line" -> when {
                "underline" in value -> look = look.copy(decoration = TextDecoration.Underline)
                "line-through" in value -> look = look.copy(decoration = TextDecoration.LineThrough)
            }
        }
    }
    return look
}

internal fun parseCssColor(raw: String): Color? {
    val value = raw.trim().lowercase().removeSuffix(";")
    if (value.isEmpty() || value == "inherit" || value == "currentcolor") return null
    cssNamedColors[value]?.let { return colorFromArgb(it) }
    if (value.startsWith("#")) return parseHexColor(value.drop(1))
    val rgb = Regex("""rgba?\(\s*([0-9.]+%?)\s*,\s*([0-9.]+%?)\s*,\s*([0-9.]+%?)(?:\s*,\s*([0-9.]+%?))?\s*\)""")
        .matchEntire(value) ?: return null
    val red = cssChannel(rgb.groupValues[1]) ?: return null
    val green = cssChannel(rgb.groupValues[2]) ?: return null
    val blue = cssChannel(rgb.groupValues[3]) ?: return null
    val alpha = rgb.groupValues[4].let { channel ->
        when {
            channel.isEmpty() -> 1f
            channel.endsWith("%") -> channel.dropLast(1).toFloatOrNull()?.div(100f)
            else -> channel.toFloatOrNull()
        }
    } ?: return null
    return Color(red, green, blue, alpha.coerceIn(0f, 1f))
}

private fun parseHexColor(hex: String): Color? {
    val expanded = when (hex.length) {
        3, 4 -> hex.map { "$it$it" }.joinToString("")
        6, 8 -> hex
        else -> return null
    }
    val argb = expanded.toLongOrNull(16) ?: return null
    return if (expanded.length == 6) colorFromArgb(0xFF000000 or argb) else colorFromArgb(argb)
}

private fun cssChannel(raw: String): Float? = when {
    raw.endsWith("%") -> raw.dropLast(1).toFloatOrNull()?.div(100f)
    else -> raw.toFloatOrNull()?.div(255f)
}

private fun colorFromArgb(argb: Long): Color {
    val value = argb.toInt()
    return Color(
        alpha = ((value ushr 24) and 0xFF) / 255f,
        red = ((value ushr 16) and 0xFF) / 255f,
        green = ((value ushr 8) and 0xFF) / 255f,
        blue = (value and 0xFF) / 255f,
    )
}

private val decimalEntity = Regex("""&#(\d+);""")
private val hexEntity = Regex("""&#x([0-9a-fA-F]+);""")

private fun decodeBasicEntities(text: String): String {
    if ('&' !in text) return text
    val named = text
        .replace("&nbsp;", "\u00A0")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
    val decimal = decimalEntity.replace(named) { match ->
        val code = match.groupValues[1].toIntOrNull()
        if (code != null && code in 0..0xFFFF) code.toChar().toString() else match.value
    }
    return hexEntity.replace(decimal) { match ->
        val code = match.groupValues[1].toIntOrNull(16)
        if (code != null && code in 0..0xFFFF) code.toChar().toString() else match.value
    }
}

private val cssNamedColors = mapOf(
    "black" to 0xFF000000L,
    "white" to 0xFFFFFFFFL,
    "red" to 0xFFFF0000L,
    "green" to 0xFF008000L,
    "lime" to 0xFF00FF00L,
    "blue" to 0xFF0000FFL,
    "yellow" to 0xFFFFFF00L,
    "orange" to 0xFFFFA500L,
    "purple" to 0xFF800080L,
    "gray" to 0xFF808080L,
    "grey" to 0xFF808080L,
    "maroon" to 0xFF800000L,
    "navy" to 0xFF000080L,
    "teal" to 0xFF008080L,
    "aqua" to 0xFF00FFFFL,
    "cyan" to 0xFF00FFFFL,
    "fuchsia" to 0xFFFF00FFL,
    "magenta" to 0xFFFF00FFL,
    "silver" to 0xFFC0C0C0L,
    "olive" to 0xFF808000L,
    "brown" to 0xFFA52A2AL,
    "pink" to 0xFFFFC0CBL,
    "gold" to 0xFFFFD700L,
    "coral" to 0xFFFF7F50L,
    "crimson" to 0xFFDC143CL,
    "tomato" to 0xFFFF6347L,
    "orangered" to 0xFFFF4500L,
    "darkred" to 0xFF8B0000L,
    "darkgreen" to 0xFF006400L,
    "forestgreen" to 0xFF228B22L,
    "seagreen" to 0xFF2E8B57L,
    "lightgreen" to 0xFF90EE90L,
    "darkblue" to 0xFF00008BL,
    "royalblue" to 0xFF4169E1L,
    "dodgerblue" to 0xFF1E90FFL,
    "violet" to 0xFFEE82EEL,
    "indigo" to 0xFF4B0082L,
    "lightgray" to 0xFFD3D3D3L,
    "lightgrey" to 0xFFD3D3D3L,
    "darkgray" to 0xFFA9A9A9L,
    "darkgrey" to 0xFFA9A9A9L,
    "whitesmoke" to 0xFFF5F5F5L,
)
