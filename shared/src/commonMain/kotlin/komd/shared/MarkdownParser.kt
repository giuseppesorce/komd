// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.entities.Entities
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

/*
 * Markdown → preview model.
 *
 * Flow: source → org.jetbrains:markdown (CommonMark + GFM) AST → [MdBlock] / [MdInline].
 * The preview, the HTML export and the PDF export all render that model, so they always agree.
 *
 * What the mapping adds on top of the AST:
 *  - inline HTML: the AST only has loose tags (`<span …>`, `</span>`); they are paired here and turned
 *    into [MdInline.Styled] through [htmlInline] (colors, mark, kbd, sup/sub…). Unknown tags are dropped.
 *  - HTML blocks become a rule (`<hr>`), a block image (`<img>` with width/alignment) or a paragraph of
 *    the same interpreted inline HTML; the raw HTML is never passed through, so export = preview.
 *  - a paragraph made of a single image becomes [MdBlock.Image] (alignment, width).
 *  - list items keep their source line ([BulletItem.line]) for the clickable task checkboxes.
 *  - images keep the [ImageSpan] of their markup, so the preview can delete / resize them.
 */

private val flavour = GFMFlavourDescriptor()

/** [lineOffset] is added to every [BulletItem.line]. */
internal fun parseMarkdown(markdown: String, lineOffset: Int = 0): List<MdBlock> {
    val text = markdown.replace("\r\n", "\n").replace('\r', '\n')
    val root = MarkdownParser(flavour).buildMarkdownTreeFromString(text)
    return MarkdownMapper(text, root, lineOffset).blocks(root)
}

private class MarkdownMapper(private val text: String, root: ASTNode, private val lineOffset: Int) {
    private val links = LinkMap.buildLinkMap(root, text)
    private val lineStarts = buildList {
        add(0)
        text.forEachIndexed { index, char -> if (char == '\n') add(index + 1) }
    }

    private fun ASTNode.src(): String = text.substring(startOffset, endOffset)

    /** Source span of the node without surrounding whitespace (for preview edits, see ImageEdit.kt). */
    private fun ASTNode.trimmedSpan(): ImageSpan {
        val raw = src()
        return ImageSpan(startOffset + (raw.length - raw.trimStart().length), endOffset - (raw.length - raw.trimEnd().length))
    }

    private fun lineOf(offset: Int): Int {
        var low = 0
        var high = lineStarts.size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (lineStarts[mid] <= offset) low = mid else high = mid - 1
        }
        return low + lineOffset
    }

    // ---- blocks ------------------------------------------------------------------------------

    fun blocks(node: ASTNode): List<MdBlock> = node.children.flatMap { block(it) }

    private fun block(node: ASTNode): List<MdBlock> = when (val type = node.type) {
        MarkdownElementTypes.PARAGRAPH -> paragraph(node)
        in headingLevels -> {
            val content = node.children.firstOrNull {
                it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
            }
            listOf(MdBlock.Heading(headingLevels.getValue(type), content?.let { inlines(it.children) }.orEmpty()))
        }
        MarkdownElementTypes.BLOCK_QUOTE -> listOf(MdBlock.Quote(blocks(node)))
        GFMElementTypes.ALERT -> {
            // `> [!NOTE]`: a quote whose first line is the alert kind, shown in bold.
            val title = node.children.firstOrNull { it.type == GFMTokenTypes.ALERT_TITLE }?.src()
                ?.trim()?.removePrefix("[!")?.removeSuffix("]")?.lowercase()?.replaceFirstChar { it.uppercase() }
            val heading = title?.let { listOf(MdBlock.Paragraph(listOf(MdInline.Bold(listOf(MdInline.Text(it)))))) }.orEmpty()
            listOf(MdBlock.Quote(heading + blocks(node)))
        }
        MarkdownElementTypes.UNORDERED_LIST -> listOf(MdBlock.Bullets(listItems(node)))
        MarkdownElementTypes.ORDERED_LIST -> {
            val first = node.children.firstOrNull { it.type == MarkdownElementTypes.LIST_ITEM }
            val number = first?.children?.firstOrNull { it.type == MarkdownTokenTypes.LIST_NUMBER }
            val start = number?.src()?.trim()?.dropLast(1)?.toIntOrNull() ?: 1
            listOf(MdBlock.Numbers(start, listItems(node)))
        }
        MarkdownElementTypes.CODE_FENCE -> listOf(codeFence(node))
        MarkdownElementTypes.CODE_BLOCK -> listOf(indentedCode(node))
        MarkdownElementTypes.HTML_BLOCK -> htmlBlock(node)
        MarkdownTokenTypes.HORIZONTAL_RULE -> listOf(MdBlock.Rule)
        GFMElementTypes.TABLE -> listOf(table(node))
        GFMElementTypes.BLOCK_MATH -> listOf(MdBlock.Paragraph(listOf(MdInline.Text(node.src().trim()))))
        // Footnotes are not supported: `[^1]: text` stays visible instead of vanishing as a link definition.
        MarkdownElementTypes.LINK_DEFINITION ->
            if (node.src().trimStart().startsWith("[^")) listOf(MdBlock.Paragraph(listOf(MdInline.Text(decodeText(node.src().trim())))))
            else emptyList()
        else -> emptyList() // EOL, whitespace, link reference definitions, container markers
    }

    private fun paragraph(node: ASTNode): List<MdBlock> {
        val source = node.src().trim()
        if ('\n' !in source) parsePreviewImage(source)?.let { return listOf(MdBlock.Image(it, node.trimmedSpan())) }
        val inlines = inlines(node.children)
        return if (inlines.isEmpty()) emptyList() else listOf(MdBlock.Paragraph(inlines))
    }

    private fun listItems(list: ASTNode): List<BulletItem> =
        list.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }.map { item ->
            val box = item.children.firstOrNull { it.type == GFMTokenTypes.CHECK_BOX }?.src()
            val checked = box?.let { 'x' in it || 'X' in it }
            val content = blocks(item)
            val first = content.firstOrNull() as? MdBlock.Paragraph
            if (first != null) BulletItem(checked, first.inlines, lineOf(item.startOffset), content.drop(1))
            else BulletItem(checked, emptyList(), lineOf(item.startOffset), content)
        }

    private fun codeFence(node: ASTNode): MdBlock.Code {
        val indent = node.src().takeWhile { it == ' ' }.length
        val language = node.children.firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }
            ?.src()?.trim()?.substringBefore(' ')?.let(::decodeText)?.ifEmpty { null }
        val code = StringBuilder()
        var started = false
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.EOL -> if (started) code.append('\n') else started = true
                MarkdownTokenTypes.CODE_FENCE_CONTENT -> if (started) code.append(trimIndent(child.src(), indent))
                MarkdownTokenTypes.CODE_FENCE_END -> break
            }
        }
        return MdBlock.Code(code.toString().removeSuffix("\n"), language)
    }

    private fun indentedCode(node: ASTNode): MdBlock.Code {
        val code = StringBuilder()
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.CODE_LINE -> code.append(trimIndent(child.src(), 4))
                MarkdownTokenTypes.EOL -> code.append('\n')
            }
        }
        return MdBlock.Code(code.toString().trimEnd('\n'))
    }

    private fun htmlBlock(node: ASTNode): List<MdBlock> {
        val raw = node.src().trim()
        if (htmlRulePattern.matches(raw)) return listOf(MdBlock.Rule)
        parsePreviewImage(raw)?.let { return listOf(MdBlock.Image(it, node.trimmedSpan())) }
        val pieces = buildList {
            var last = 0
            htmlTagPattern.findAll(raw).forEach { match ->
                if (match.range.first > last) add(Piece.Inline(MdInline.Text(decodeText(raw.substring(last, match.range.first)))))
                add(Piece.Tag(match.value))
                last = match.range.last + 1
            }
            if (last < raw.length) add(Piece.Inline(MdInline.Text(decodeText(raw.substring(last)))))
        }
        val inlines = tidy(foldHtml(pieces.map { if (it is Piece.Inline) it.softLines() else it }))
        return if (inlines.isEmpty() || renderedText(inlines).isBlank() && lineBreakOnlyCount(inlines) == 0) emptyList()
        else listOf(MdBlock.Paragraph(inlines))
    }

    private fun table(node: ASTNode): MdBlock.Table {
        fun cells(row: ASTNode) = row.children.filter { it.type == GFMTokenTypes.CELL }.map { inlines(it.children) }
        val header = node.children.firstOrNull { it.type == GFMElementTypes.HEADER }?.let(::cells).orEmpty()
        val separator = node.children.firstOrNull { it.type == GFMTokenTypes.TABLE_SEPARATOR }?.src().orEmpty()
        val aligns = separator.trim().removePrefix("|").removeSuffix("|").split('|').map { raw ->
            val cell = raw.trim()
            when {
                cell.startsWith(":") && cell.endsWith(":") -> MdAlign.Center
                cell.endsWith(":") -> MdAlign.Right
                else -> MdAlign.Left
            }
        }
        val rows = node.children.filter { it.type == GFMElementTypes.ROW }.map(::cells)
        return MdBlock.Table(header, aligns, rows)
    }

    // ---- inlines -----------------------------------------------------------------------------

    /** Inline content of a block: AST children → pieces → HTML tags paired → whitespace tidied. */
    fun inlines(nodes: List<ASTNode>): List<MdInline> = tidy(foldHtml(pieces(nodes)))

    private fun pieces(nodes: List<ASTNode>): List<Piece> {
        val out = mutableListOf<Piece>()
        var index = 0
        while (index < nodes.size) {
            // `<a@b.it>` comes as `<`, email token, `>`: keep only the link.
            if (nodes[index].src() == "<" && nodes.getOrNull(index + 1)?.type == MarkdownTokenTypes.EMAIL_AUTOLINK &&
                nodes.getOrNull(index + 2)?.src() == ">"
            ) {
                out += piece(nodes[index + 1])
                index += 3
                continue
            }
            out += piece(nodes[index])
            index++
        }
        return out
    }

    private fun nested(nodes: List<ASTNode>): List<MdInline> = foldHtml(pieces(nodes))

    private fun piece(node: ASTNode): List<Piece> {
        val inline: MdInline? = when (node.type) {
            MarkdownTokenTypes.TEXT -> MdInline.Text(decodeInlineText(node.src()))
            MarkdownTokenTypes.WHITE_SPACE -> MdInline.Text(node.src())
            MarkdownTokenTypes.EOL -> MdInline.Text(SOFT_BREAK)
            MarkdownTokenTypes.HARD_LINE_BREAK -> MdInline.Text("\n")
            MarkdownTokenTypes.BLOCK_QUOTE -> return emptyList() // `>` of a continuation line
            MarkdownTokenTypes.HTML_TAG -> return listOf(Piece.Tag(node.src()))
            MarkdownElementTypes.CODE_SPAN -> MdInline.Code(codeSpan(node.src()))
            MarkdownElementTypes.EMPH -> MdInline.Italic(nested(node.children.drop(1).dropLast(1)))
            MarkdownElementTypes.STRONG -> MdInline.Bold(nested(node.children.drop(2).dropLast(2)))
            GFMElementTypes.STRIKETHROUGH -> {
                val marks = node.children.takeWhile { it.type == GFMTokenTypes.TILDE }.size
                MdInline.Strike(nested(node.children.drop(marks).dropLast(marks)))
            }
            GFMElementTypes.HIGHLIGHT -> {
                val marks = node.children.takeWhile { it.type == GFMTokenTypes.EQUALS }.size
                htmlInline("mark", emptyMap(), nested(node.children.drop(marks).dropLast(marks)))
            }
            MarkdownElementTypes.INLINE_LINK,
            MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK -> link(node)
            MarkdownElementTypes.IMAGE -> {
                val target = node.children.firstOrNull { it.type in linkTypes }
                val link = target?.let(::link) as? MdInline.Link
                if (link == null) fallbackText(node)
                else MdInline.Image(plainText(link.children), link.url, ImageSpan(node.startOffset, node.endOffset))
            }
            MarkdownElementTypes.AUTOLINK -> {
                val inner = node.children.firstOrNull {
                    it.type == MarkdownTokenTypes.AUTOLINK || it.type == MarkdownTokenTypes.EMAIL_AUTOLINK
                }
                val value = inner?.src() ?: node.src().removePrefix("<").removeSuffix(">")
                val url = if (inner?.type == MarkdownTokenTypes.EMAIL_AUTOLINK) "mailto:$value" else value
                MdInline.Link(listOf(MdInline.Text(value)), url)
            }
            GFMTokenTypes.GFM_AUTOLINK, MarkdownTokenTypes.EMAIL_AUTOLINK, MarkdownTokenTypes.AUTOLINK -> {
                val value = node.src()
                val url = when {
                    node.type == MarkdownTokenTypes.EMAIL_AUTOLINK -> "mailto:$value"
                    value.startsWith("www.", ignoreCase = true) -> "http://$value"
                    else -> value
                }
                MdInline.Link(listOf(MdInline.Text(value)), url)
            }
            GFMElementTypes.INLINE_MATH -> MdInline.Text(node.src())
            else -> if (node.children.isEmpty()) fallbackText(node) else return pieces(node.children)
        }
        return listOfNotNull(inline?.let { Piece.Inline(it) })
    }

    /** Source shown as plain text (unresolved links, unknown tokens): its newlines are soft breaks. */
    private fun fallbackText(node: ASTNode): MdInline = MdInline.Text(decodeInlineText(node.src()).replace("\n", SOFT_BREAK))

    private fun link(node: ASTNode): MdInline {
        val textNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
        val labelNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }
        val label = (textNode ?: labelNode)?.children?.drop(1)?.dropLast(1).orEmpty()
        val url = when (node.type) {
            MarkdownElementTypes.INLINE_LINK ->
                node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }?.src()?.let(::destination).orEmpty()
            else -> labelNode?.takeUnless { it.src().startsWith("[^") }
                ?.let { links.getLinkInfo(it.src())?.destination?.toString() }?.let(::destination)
                ?: return fallbackText(node)
        }
        return MdInline.Link(nested(label), url)
    }
}

// ---- inline HTML -----------------------------------------------------------------------------

private sealed interface Piece {
    data class Inline(val inline: MdInline) : Piece
    data class Tag(val raw: String) : Piece
}

/** Newlines inside an HTML block are soft breaks, like in a paragraph. */
private fun Piece.Inline.softLines(): Piece =
    (inline as? MdInline.Text)?.let { Piece.Inline(MdInline.Text(it.value.replace("\n", SOFT_BREAK))) } ?: this

private val htmlTagPattern = Regex("""<!--[\s\S]*?-->|<[A-Za-z/!?][^>]*>""")
private val tagPattern = Regex("""^<(/?)([A-Za-z][A-Za-z0-9-]*)([\s\S]*?)>$""")
private val htmlRulePattern = Regex("""^<hr\b[^>]*>$""", RegexOption.IGNORE_CASE)

/** Pairs open/close tags among siblings and wraps what is between with [htmlInline]. */
private fun foldHtml(pieces: List<Piece>): List<MdInline> {
    val out = mutableListOf<MdInline>()
    var index = 0
    while (index < pieces.size) {
        val piece = pieces[index]
        if (piece is Piece.Inline) {
            out += piece.inline
            index++
            continue
        }
        val match = tagPattern.matchEntire((piece as Piece.Tag).raw)
        index++
        if (match == null || match.groupValues[1] == "/") continue // comments, stray closing tags
        val name = match.groupValues[2].lowercase()
        val rawAttrs = match.groupValues[3]
        val attrs = parseHtmlAttributes(rawAttrs)
        when {
            name == "br" -> { out += MdInline.Text("\n"); continue }
            name == "img" -> { out += MdInline.Image(attrs["alt"].orEmpty(), attrs["src"].orEmpty()); continue }
            rawAttrs.trimEnd().endsWith('/') || name in voidTags -> continue
        }
        val close = closingIndex(pieces, index, name) ?: continue
        out += htmlInline(name, attrs, foldHtml(pieces.subList(index, close)))
        index = close + 1
    }
    return out
}

private val voidTags = setOf("area", "base", "col", "embed", "hr", "input", "link", "meta", "source", "track", "wbr")

private fun closingIndex(pieces: List<Piece>, from: Int, name: String): Int? {
    var depth = 1
    for (index in from until pieces.size) {
        val tag = (pieces[index] as? Piece.Tag)?.let { tagPattern.matchEntire(it.raw) } ?: continue
        if (!tag.groupValues[2].equals(name, ignoreCase = true)) continue
        if (tag.groupValues[1] == "/") {
            if (--depth == 0) return index
        } else if (!tag.groupValues[3].trimEnd().endsWith('/')) depth++
    }
    return null
}

// ---- text helpers ----------------------------------------------------------------------------

private const val SOFT_BREAK = "\u000B"

private val headingLevels: Map<IElementType, Int> = mapOf(
    MarkdownElementTypes.ATX_1 to 1, MarkdownElementTypes.ATX_2 to 2, MarkdownElementTypes.ATX_3 to 3,
    MarkdownElementTypes.ATX_4 to 4, MarkdownElementTypes.ATX_5 to 5, MarkdownElementTypes.ATX_6 to 6,
    MarkdownElementTypes.SETEXT_1 to 1, MarkdownElementTypes.SETEXT_2 to 2,
)

private val linkTypes = setOf(
    MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK,
)

/** Merges adjacent texts, turns soft breaks into spaces, drops spaces around line breaks and at the ends. */
private fun tidy(inlines: List<MdInline>, top: Boolean = true): List<MdInline> {
    val merged = mutableListOf<MdInline>()
    inlines.forEach { item ->
        val clean = when (item) {
            is MdInline.Bold -> item.copy(children = tidy(item.children, false))
            is MdInline.Italic -> item.copy(children = tidy(item.children, false))
            is MdInline.Strike -> item.copy(children = tidy(item.children, false))
            is MdInline.Link -> item.copy(children = tidy(item.children, false))
            is MdInline.Styled -> item.copy(children = tidy(item.children, false))
            else -> item
        }
        val last = merged.lastOrNull()
        if (clean is MdInline.Text && last is MdInline.Text) merged[merged.size - 1] = MdInline.Text(last.value + clean.value)
        else merged += clean
    }
    val spaced = merged.map { item ->
        if (item !is MdInline.Text) item
        else MdInline.Text(
            item.value
                .replace(Regex("""[ \t]*$SOFT_BREAK[ \t]*"""), " ")
                .replace(Regex("""[ \t]*\n[ \t]*"""), "\n")
        )
    }.toMutableList()
    if (top) {
        (spaced.firstOrNull() as? MdInline.Text)?.let { spaced[0] = MdInline.Text(it.value.trimStart(' ', '\t')) }
        (spaced.lastOrNull() as? MdInline.Text)?.let { spaced[spaced.size - 1] = MdInline.Text(it.value.trimEnd(' ', '\t')) }
    }
    return spaced.filterNot { it is MdInline.Text && it.value.isEmpty() }
        .map { if (it is MdInline.Text && ENTITY_TAB in it.value) MdInline.Text(it.value.replace(ENTITY_TAB, "\t")) else it }
}

/** Content of a code span: backtick runs removed, newlines as spaces, one padding space stripped. */
private fun codeSpan(raw: String): String {
    val ticks = raw.takeWhile { it == '`' }.length
    var value = raw.substring(ticks, raw.length - ticks).replace('\n', ' ')
    if (value.length >= 2 && value.startsWith(' ') && value.endsWith(' ') && value.isNotBlank()) {
        value = value.substring(1, value.length - 1)
    }
    return value
}

private fun destination(raw: String): String {
    val value = raw.trim()
    val bare = if (value.startsWith("<") && value.endsWith(">")) value.substring(1, value.length - 1) else value
    return decodeText(bare)
}

private fun trimIndent(line: String, columns: Int): String {
    var index = 0
    var width = 0
    while (index < line.length && width < columns) {
        when (line[index]) {
            ' ' -> width++
            '\t' -> width += 4 - width % 4
            else -> break
        }
        index++
    }
    return line.substring(index)
}

private val escapeOrEntity = Regex("""\\([!"#$%&'()*+,\-./:;<=>?@\[\\\]^_`{|}~])|&(?:([a-zA-Z][a-zA-Z0-9]*)|#([0-9]{1,7})|#[xX]([0-9a-fA-F]{1,6}));""")

/**
 * [decodeText] for paragraph text: a newline or tab written as an entity (`&#10;`, `&#9;`) is literal
 * whitespace, not a hard break and not trimmable indentation, so it gets a placeholder that [tidy] restores.
 */
private fun decodeInlineText(raw: String): String {
    if ('&' !in raw) return decodeText(raw)
    return decodeText(raw.replace(entityNewline, " ").replace(entityTab, ENTITY_TAB))
}

private val entityNewline = Regex("""&#(?:0*10|[xX]0*[aA]);""")
private val entityTab = Regex("""&#(?:0*9|[xX]0*9);|&Tab;""")
private const val ENTITY_TAB = "\u000E"

/** Backslash escapes and HTML entities (named, decimal, hex) → characters. */
internal fun decodeText(raw: String): String {
    if ('\\' !in raw && '&' !in raw) return raw
    return escapeOrEntity.replace(raw) { match ->
        val (escaped, named, decimal, hex) = match.destructured
        when {
            escaped.isNotEmpty() -> escaped
            named.isNotEmpty() -> Entities.map["&$named;"]?.let(::codePointString) ?: match.value
            decimal.isNotEmpty() -> codePointString(decimal.toInt())
            else -> codePointString(hex.toInt(16))
        }
    }
}

private fun codePointString(code: Int): String {
    val safe = if (code == 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) 0xFFFD else code
    return if (safe < 0x10000) safe.toChar().toString()
    else {
        val shifted = safe - 0x10000
        charArrayOf((0xD800 + (shifted shr 10)).toChar(), (0xDC00 + (shifted and 0x3FF)).toChar()).concatToString()
    }
}

internal fun plainText(inlines: List<MdInline>): String = buildString {
    inlines.forEach { item ->
        when (item) {
            is MdInline.Text -> append(item.value)
            is MdInline.Code -> append(item.value)
            is MdInline.Bold -> append(plainText(item.children))
            is MdInline.Italic -> append(plainText(item.children))
            is MdInline.Strike -> append(plainText(item.children))
            is MdInline.Link -> append(plainText(item.children))
            is MdInline.Image -> append(item.alt)
            is MdInline.Styled -> append(plainText(item.children))
        }
    }
}
