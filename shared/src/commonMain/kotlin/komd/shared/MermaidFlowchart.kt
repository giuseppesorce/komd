// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import androidx.compose.ui.graphics.toArgb

/*
 * Mermaid flowcharts, part 1 of 3: source → graph model.
 *
 * Flow of a ```mermaid block:
 *   parseMermaidFlowchart (this file)  →  MermaidGraph
 *   layoutMermaid (MermaidLayout.kt)   →  MermaidScene: plain paths + texts in pixels
 *   renderers                          →  Compose Canvas (preview), SVG (HTML export), Java2D (PDF)
 *
 * Only the `flowchart` / `graph` diagram type is supported. Any other type, or a source this parser
 * cannot read, returns null and the block is shown as ordinary code (nothing is lost).
 *
 * Supported: directions TB/TD/BT/LR/RL; node shapes [ ] ( ) ([ ]) [[ ]] [( )] (( )) ((( ))) > ] { } {{ }}
 * [/ /] [\ \] [/ \] [\ /]; quoted and markdown-string labels, <br> line breaks; edges --> --- -.-> -.-
 * ==> === --o --x <--> ~~~ with extra dashes for length; labels |text| and `-- text -->`; chains
 * `A --> B --> C` and `A & B --> C`; subgraph … end; style, classDef, class and `:::class` (fill,
 * stroke, color, stroke-width, stroke-dasharray). Ignored without error: linkStyle, click, %% comments,
 * accTitle/accDescr, `A@{ … }` metadata.
 */

internal enum class MermaidDirection { TopDown, BottomUp, LeftRight, RightLeft;
    val horizontal: Boolean get() = this == LeftRight || this == RightLeft
}

internal enum class MermaidShape {
    Rect, Round, Stadium, Subroutine, Cylinder, Circle, DoubleCircle, Asymmetric, Diamond, Hexagon,
    Parallelogram, ParallelogramAlt, Trapezoid, TrapezoidAlt,
}

internal enum class MermaidLine { Solid, Dotted, Thick, Invisible }

internal enum class MermaidEnd { None, Arrow, Circle, Cross }

/** Colors are ARGB ints; null = theme default. */
internal data class MermaidStyle(
    val fill: Int? = null,
    val stroke: Int? = null,
    val color: Int? = null,
    val strokeWidth: Float? = null,
    val dashed: Boolean = false,
) {
    fun over(base: MermaidStyle): MermaidStyle = MermaidStyle(
        fill ?: base.fill, stroke ?: base.stroke, color ?: base.color, strokeWidth ?: base.strokeWidth, dashed || base.dashed,
    )
}

internal data class MermaidNode(val id: String, val label: String, val shape: MermaidShape, val style: MermaidStyle = MermaidStyle())

internal data class MermaidEdge(
    val from: String,
    val to: String,
    val label: String? = null,
    val line: MermaidLine = MermaidLine.Solid,
    val startEnd: MermaidEnd = MermaidEnd.None,
    val endEnd: MermaidEnd = MermaidEnd.Arrow,
    /** Minimum number of ranks spanned (1 = adjacent); extra dashes make it longer. */
    val length: Int = 1,
)

internal data class MermaidSubgraph(val id: String, val title: String, val nodes: List<String>)

internal data class MermaidGraph(
    val direction: MermaidDirection,
    val nodes: List<MermaidNode>,
    val edges: List<MermaidEdge>,
    val subgraphs: List<MermaidSubgraph> = emptyList(),
)

/** True when a fenced block's info string asks for mermaid (` ```mermaid `, case-insensitive). */
internal fun isMermaidLanguage(language: String?): Boolean =
    language?.trim()?.substringBefore(' ')?.equals("mermaid", ignoreCase = true) == true

/** Parses a flowchart; null when the source is not a flowchart or cannot be read. */
internal fun parseMermaidFlowchart(source: String): MermaidGraph? =
    try {
        FlowchartParser(source).parse()
    } catch (_: MermaidSyntaxException) {
        null
    }

private class MermaidSyntaxException(message: String) : Exception(message)

private class FlowchartParser(private val source: String) {
    private val nodes = LinkedHashMap<String, MermaidNode>()
    private val edges = mutableListOf<MermaidEdge>()
    private val classes = HashMap<String, MermaidStyle>()
    private val nodeClasses = HashMap<String, MutableList<String>>()
    private val nodeStyles = HashMap<String, MermaidStyle>()
    private val subgraphs = mutableListOf<MermaidSubgraph>()
    private val openSubgraphs = ArrayDeque<Pair<Pair<String, String>, MutableList<String>>>()
    private var subgraphCounter = 0

    fun parse(): MermaidGraph {
        val statements = statements()
        if (statements.isEmpty()) fail("empty")
        val header = statements.first().trim().split(Regex("\\s+"))
        val keyword = header[0].lowercase()
        if (keyword != "flowchart" && keyword != "graph") fail("not a flowchart")
        val direction = when (header.getOrNull(1)?.uppercase()) {
            null, "TB", "TD" -> MermaidDirection.TopDown
            "BT" -> MermaidDirection.BottomUp
            "LR" -> MermaidDirection.LeftRight
            "RL" -> MermaidDirection.RightLeft
            else -> fail("direction")
        }
        statements.drop(1).forEach(::statement)
        while (openSubgraphs.isNotEmpty()) closeSubgraph()
        val styled = nodes.values.map { node ->
            var style = MermaidStyle()
            nodeClasses[node.id]?.forEach { name -> classes[name]?.let { style = it.over(style) } }
            nodeStyles[node.id]?.let { style = it.over(style) }
            node.copy(style = style)
        }
        if (styled.isEmpty()) fail("no nodes")
        return MermaidGraph(direction, styled, edges, subgraphs)
    }

    /** Lines without comments, split on `;` outside quotes and brackets. */
    private fun statements(): List<String> = buildList {
        source.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("%%")) return@forEach
            var depth = 0
            var quoted = false
            val current = StringBuilder()
            line.forEach { char ->
                when {
                    char == '"' -> { quoted = !quoted; current.append(char) }
                    quoted -> current.append(char)
                    char in "[({" -> { depth++; current.append(char) }
                    char in "])}" -> { depth = (depth - 1).coerceAtLeast(0); current.append(char) }
                    char == ';' && depth == 0 -> { current.toString().trim().takeIf { it.isNotEmpty() }?.let(::add); current.clear() }
                    else -> current.append(char)
                }
            }
            current.toString().trim().takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    private fun statement(text: String) {
        val word = text.substringBefore(' ').lowercase()
        when {
            word == "subgraph" -> openSubgraph(text.removeRange(0, "subgraph".length).trim())
            text.equals("end", ignoreCase = true) -> closeSubgraph()
            word == "direction" -> Unit // per-subgraph direction: not supported, ignored
            word == "classdef" -> classDef(text.substring(8).trim())
            word == "class" -> classAssign(text.substring(5).trim())
            word == "style" -> styleStatement(text.substring(5).trim())
            word == "linkstyle" || word == "click" || word.startsWith("acctitle") || word.startsWith("accdescr") -> Unit
            else -> chain(text)
        }
    }

    private fun openSubgraph(rest: String) {
        val (id, title) = when {
            rest.isEmpty() -> "subgraph${subgraphCounter++}" to ""
            rest.startsWith('"') -> "subgraph${subgraphCounter++}" to unquote(rest)
            '[' in rest -> rest.substringBefore('[').trim() to unquote(rest.substringAfter('[').substringBeforeLast(']').trim())
            else -> rest to rest
        }
        openSubgraphs.addLast((id to title) to mutableListOf())
    }

    private fun closeSubgraph() {
        val (header, members) = openSubgraphs.removeLastOrNull() ?: return
        // A subgraph's id can be used as an edge endpoint in Mermaid; here it stays a plain group.
        nodes.remove(header.first)
        subgraphs += MermaidSubgraph(header.first, header.second, members.distinct().filter { it != header.first })
        openSubgraphs.lastOrNull()?.second?.addAll(members)
    }

    private fun classDef(rest: String) {
        val names = rest.substringBefore(' ')
        val style = parseStyle(rest.substringAfter(' ', ""))
        names.split(',').forEach { classes[it.trim()] = style }
    }

    private fun classAssign(rest: String) {
        val ids = rest.substringBeforeLast(' ').trim()
        val name = rest.substringAfterLast(' ').trim()
        ids.split(',').forEach { nodeClasses.getOrPut(it.trim()) { mutableListOf() } += name }
    }

    private fun styleStatement(rest: String) {
        val id = rest.substringBefore(' ').trim()
        val style = parseStyle(rest.substringAfter(' ', ""))
        nodeStyles[id] = style.over(nodeStyles[id] ?: MermaidStyle())
    }

    /** `A --> B -- text --> C & D`: groups of nodes joined by links. */
    private fun chain(text: String) {
        val scanner = Scanner(text)
        var left = nodeGroup(scanner)
        while (true) {
            scanner.skipSpaces()
            if (scanner.atEnd()) break
            val link = scanner.link() ?: fail("link expected at ${scanner.pos}")
            val right = nodeGroup(scanner)
            left.forEach { from ->
                right.forEach { to ->
                    edges += MermaidEdge(from, to, link.label, link.line, link.start, link.end, link.length)
                }
            }
            left = right
        }
    }

    private fun nodeGroup(scanner: Scanner): List<String> {
        val ids = mutableListOf<String>()
        while (true) {
            scanner.skipSpaces()
            ids += nodeRef(scanner)
            scanner.skipSpaces()
            if (!scanner.consume("&")) break
        }
        return ids
    }

    private fun nodeRef(scanner: Scanner): String {
        val id = scanner.identifier() ?: fail("node id expected at ${scanner.pos}")
        val shape = scanner.shape()
        if (scanner.consume("@{")) scanner.skipPast('}') // new-style metadata: ignored
        val className = if (scanner.consume(":::")) scanner.identifier() else null
        val existing = nodes[id]
        nodes[id] = when {
            shape != null -> MermaidNode(id, shape.second, shape.first)
            existing != null -> existing
            else -> MermaidNode(id, id, MermaidShape.Rect)
        }
        className?.let { nodeClasses.getOrPut(id) { mutableListOf() } += it }
        openSubgraphs.lastOrNull()?.second?.add(id)
        return id
    }

    private fun fail(message: String): Nothing = throw MermaidSyntaxException(message)

    private class Link(val line: MermaidLine, val start: MermaidEnd, val end: MermaidEnd, val length: Int, val label: String?)

    private inner class Scanner(val text: String) {
        var pos = 0

        fun atEnd() = pos >= text.length
        fun skipSpaces() { while (pos < text.length && text[pos].isWhitespace()) pos++ }
        fun consume(token: String): Boolean = text.startsWith(token, pos).also { if (it) pos += token.length }
        fun skipPast(char: Char) { val at = text.indexOf(char, pos); pos = if (at < 0) text.length else at + 1 }

        fun identifier(): String? {
            val start = pos
            while (pos < text.length) {
                val c = text[pos]
                val ok = c.isLetterOrDigit() || c == '_' || c == '.' || c == '/' || c == '$' ||
                    // `-` inside an id (`node-1`), but not the start of a link (`--`, `-.`)
                    (c == '-' && pos > start && pos + 1 < text.length && text[pos + 1] != '-' && text[pos + 1] != '.' && text[pos + 1] != '>')
                if (!ok) break
                pos++
            }
            return if (pos > start) text.substring(start, pos) else null
        }

        /** Shape delimiters right after an id; returns shape + cleaned label. */
        fun shape(): Pair<MermaidShape, String>? {
            val shapes = listOf(
                Triple("(((", ")))", MermaidShape.DoubleCircle),
                Triple("([", "])", MermaidShape.Stadium),
                Triple("[[", "]]", MermaidShape.Subroutine),
                Triple("[(", ")]", MermaidShape.Cylinder),
                Triple("((", "))", MermaidShape.Circle),
                Triple("{{", "}}", MermaidShape.Hexagon),
                Triple("[/", "/]", MermaidShape.Parallelogram),
                Triple("[\\", "\\]", MermaidShape.ParallelogramAlt),
                Triple("[/", "\\]", MermaidShape.Trapezoid),
                Triple("[\\", "/]", MermaidShape.TrapezoidAlt),
                Triple("[", "]", MermaidShape.Rect),
                Triple("(", ")", MermaidShape.Round),
                Triple("{", "}", MermaidShape.Diamond),
                Triple(">", "]", MermaidShape.Asymmetric),
            )
            for ((open, close, shape) in shapes) {
                if (!text.startsWith(open, pos)) continue
                val bodyStart = pos + open.length
                val end = closingIndex(bodyStart, close) ?: continue
                val body = text.substring(bodyStart, end)
                pos = end + close.length
                return shape to cleanLabel(body)
            }
            return null
        }

        /** Index of [close] after [from], skipping quoted text; null if missing. */
        private fun closingIndex(from: Int, close: String): Int? {
            var i = from
            var quoted = false
            while (i < text.length) {
                if (text[i] == '"') quoted = !quoted
                else if (!quoted && text.startsWith(close, i)) return i
                i++
            }
            return null
        }

        fun link(): Link? {
            val start = pos
            var startEnd = MermaidEnd.None
            when {
                text.startsWith("<", pos) -> { startEnd = MermaidEnd.Arrow; pos++ }
                text.startsWith("o", pos) && text.startsWith("o--", pos) -> { startEnd = MermaidEnd.Circle; pos++ }
                text.startsWith("x", pos) && text.startsWith("x--", pos) -> { startEnd = MermaidEnd.Cross; pos++ }
            }
            val body = Regex("""~~~+|-{2,}|-\.+-?|={2,}""").matchAt(text, pos)
            if (body == null) { pos = start; return null }
            pos = body.range.last + 1
            val token = body.value
            val line = when {
                token.startsWith("~") -> MermaidLine.Invisible
                token.startsWith("=") -> MermaidLine.Thick
                '.' in token -> MermaidLine.Dotted
                else -> MermaidLine.Solid
            }
            var label: String? = null
            var endEnd = arrowEnd()
            var length = when (line) {
                MermaidLine.Dotted -> token.count { it == '.' }
                MermaidLine.Invisible -> token.length - 2
                else -> token.length - (if (endEnd == MermaidEnd.None) 2 else 1)
            }.coerceAtLeast(1)
            if (endEnd == MermaidEnd.None && (token == "--" || token == "==" || token == "-.")) {
                // `-- text -->` / `-. text .->` / `== text ==>`: the opening token is followed by a label.
                val closing = when (line) {
                    MermaidLine.Dotted -> Regex("""\.+-[>ox]?""")
                    MermaidLine.Thick -> Regex("""={2,}[>ox]?""")
                    else -> Regex("""-{2,}[>ox]?""")
                }
                val save = pos
                val rest = text.substring(pos)
                val match = closing.find(rest)
                val textLabel = match?.let { rest.substring(0, it.range.first).trim() }
                if (match != null && textLabel != null && textLabel.isNotEmpty() && !textLabel.startsWith("|")) {
                    label = cleanLabel(textLabel)
                    pos += match.range.last + 1
                    val closeToken = match.value
                    endEnd = when (closeToken.last()) {
                        '>' -> MermaidEnd.Arrow
                        'o' -> MermaidEnd.Circle
                        'x' -> MermaidEnd.Cross
                        else -> MermaidEnd.None
                    }
                    val bars = closeToken.trimEnd('>', 'o', 'x')
                    length = when (line) {
                        MermaidLine.Dotted -> bars.count { it == '.' }
                        else -> bars.length - (if (endEnd == MermaidEnd.None) 2 else 1)
                    }.coerceAtLeast(1)
                } else pos = save
            }
            skipSpaces()
            if (text.startsWith("|", pos)) {
                val close = text.indexOf('|', pos + 1)
                if (close < 0) fail("unterminated |label|")
                label = cleanLabel(text.substring(pos + 1, close))
                pos = close + 1
            }
            if (startEnd != MermaidEnd.None && endEnd == MermaidEnd.None) endEnd = startEnd.also { startEnd = MermaidEnd.None }
            return Link(line, startEnd, endEnd, length, label?.takeIf { it.isNotEmpty() })
        }

        private fun arrowEnd(): MermaidEnd = when {
            // `o`/`x` only count as ends when not the start of the next node id (`A --o B` vs `A --> oven`)
            consume(">") -> MermaidEnd.Arrow
            text.startsWith("o", pos) && (pos + 1 >= text.length || !text[pos + 1].isLetterOrDigit()) -> { pos++; MermaidEnd.Circle }
            text.startsWith("x", pos) && (pos + 1 >= text.length || !text[pos + 1].isLetterOrDigit()) -> { pos++; MermaidEnd.Cross }
            else -> MermaidEnd.None
        }
    }
}

/** Removes quotes and markdown-string backticks, turns `<br>` into line breaks, decodes a few entities. */
internal fun cleanLabel(raw: String): String {
    var label = raw.trim()
    if (label.length >= 2 && label.startsWith('"') && label.endsWith('"')) label = label.substring(1, label.length - 1)
    if (label.length >= 2 && label.startsWith('`') && label.endsWith('`')) label = label.substring(1, label.length - 1)
    return label
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace("\\n", "\n")
        .replace(Regex("</?(b|i|strong|em|u|small|span)[^>]*>", RegexOption.IGNORE_CASE), "")
        .replace("&quot;", "\"").replace("#quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        .lines().joinToString("\n") { it.trim() }
}

private fun unquote(value: String): String = cleanLabel(value)

/** `fill:#f9f,stroke:#333,stroke-width:2px,color:#fff,stroke-dasharray: 5 5` */
internal fun parseStyle(css: String): MermaidStyle {
    var style = MermaidStyle()
    css.split(',', ';').forEach { part ->
        val key = part.substringBefore(':').trim().lowercase()
        val value = part.substringAfter(':', "").trim()
        style = when (key) {
            "fill", "background" -> style.copy(fill = styleColor(value) ?: style.fill)
            "stroke" -> style.copy(stroke = styleColor(value) ?: style.stroke)
            "color" -> style.copy(color = styleColor(value) ?: style.color)
            "stroke-width" -> style.copy(strokeWidth = value.removeSuffix("px").trim().toFloatOrNull() ?: style.strokeWidth)
            "stroke-dasharray" -> style.copy(dashed = value.isNotEmpty())
            else -> style
        }
    }
    return style
}

/** CSS color → ARGB, reusing the preview's parser (hex, rgb(), named colors); `none` = transparent. */
private fun styleColor(value: String): Int? {
    val v = value.trim().lowercase()
    if (v == "none" || v == "transparent") return 0
    return parseCssColor(v)?.toArgb()
}
