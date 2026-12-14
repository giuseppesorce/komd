// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Mermaid flowcharts, part 2 of 3: graph → scene (layered "Sugiyama" layout, like dagre which Mermaid uses).
 *
 *  1. sizes      every label is measured with the renderer's own [MermaidTextMeasurer], so text fits
 *                in the preview (Compose fonts), the HTML export (estimated widths) and the PDF (AWT fonts);
 *  2. ranks      cycles are broken by reversing DFS back edges, then longest-path ranking with the
 *                edge length as minimum span; when edges carry labels every span is doubled so the
 *                label gets a rank of its own (it becomes a node of the layered graph);
 *  3. dummies    edges spanning more than one rank are split with dummy nodes (bends of the edge);
 *  4. order      DFS initial order, then 24 barycenter sweeps (down/up) keeping the order with the
 *                fewest crossings; nodes of the same subgraph are kept contiguous in every rank;
 *  5. position   ranks are stacked on the main axis; on the cross axis every sweep moves nodes towards
 *                the mean of their neighbours and an isotonic regression (pool-adjacent-violators)
 *                restores the order and the minimum gaps with the least total movement;
 *  6. routing    the layout runs top-down; the result is rotated/flipped for BT, LR, RL, then edges
 *                become cubic curves through their dummy points, clipped to the node outlines, with
 *                markers (arrow, circle, cross) computed here so renderers only fill and stroke paths.
 *
 * The output [MermaidScene] is just paths and texts in pixels with semantic colors: every renderer
 * (Compose, SVG, Java2D) is a few lines that draws it as it is.
 */

internal fun interface MermaidTextMeasurer {
    /** Width in px of one line of label text at [MermaidMetrics.fontSize]. */
    fun width(line: String): Float
}

internal data class MermaidMetrics(val fontSize: Float = 14f, val lineHeight: Float = 19f)

/** Width estimate for renderers that cannot measure (HTML export): average glyph widths of a sans font. */
internal fun estimatedMeasurer(metrics: MermaidMetrics) = MermaidTextMeasurer { line ->
    line.sumOf { c ->
        when {
            c in "iljtfrI.,;:!|'()[] " -> 0.32
            c in "mwMW@%" -> 0.86
            c.isUpperCase() || c.isDigit() -> 0.66
            c.code > 0x2E7F -> 1.0 // CJK and wide symbols
            else -> 0.55
        }
    }.toFloat() * metrics.fontSize
}

// ---- Scene -----------------------------------------------------------------------------------

internal sealed interface PathCmd {
    data class MoveTo(val x: Float, val y: Float) : PathCmd
    data class LineTo(val x: Float, val y: Float) : PathCmd
    data class CubicTo(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val x: Float, val y: Float) : PathCmd
    data object Close : PathCmd
}

/** Theme roles: each renderer maps them to its palette (light/dark). */
internal enum class MermaidRole { NodeFill, NodeStroke, Edge, Text, LabelBackground, ClusterFill, ClusterStroke, ClusterText }

/** A theme [role], or an explicit ARGB color from a Mermaid `style` / `classDef`. */
internal data class SceneColor(val role: MermaidRole, val custom: Int? = null)

internal enum class Dash { None, Dashed, Dotted }

internal sealed interface SceneItem

internal data class ScenePath(
    val commands: List<PathCmd>,
    val fill: SceneColor? = null,
    val stroke: SceneColor? = null,
    val strokeWidth: Float = 1.5f,
    val dash: Dash = Dash.None,
) : SceneItem

/** Lines centered on ([cx], [cy]), one every [MermaidMetrics.lineHeight]. */
internal data class SceneText(val lines: List<String>, val cx: Float, val cy: Float, val color: SceneColor, val bold: Boolean = false) : SceneItem

internal data class MermaidScene(val width: Float, val height: Float, val items: List<SceneItem>, val metrics: MermaidMetrics)

// ---- Layout ----------------------------------------------------------------------------------

private const val MARGIN = 8f
private const val PAD_X = 16f
private const val PAD_Y = 10f
private const val NODE_SEP = 44f
private const val EDGE_SEP = 16f
private const val RANK_SEP = 52f
private const val ARROW = 9f

internal fun layoutMermaid(graph: MermaidGraph, measurer: MermaidTextMeasurer, metrics: MermaidMetrics = MermaidMetrics()): MermaidScene =
    FlowLayout(graph, measurer, metrics).run()

private class Vertex(
    val index: Int,
    /** Size on the cross axis (w) and on the main axis (h) — swapped for LR/RL. */
    var w: Float,
    var h: Float,
    val node: MermaidNode? = null,
    /** Index in [FlowLayout.edges] for dummies. */
    val edge: Int = -1,
    val labelOf: Int = -1,
) {
    var rank = 0
    var order = 0
    var x = 0f
    var y = 0f
    var group: String? = null
    val up = mutableListOf<Int>()
    val down = mutableListOf<Int>()
    val isDummy get() = node == null
}

private class FlowLayout(val graph: MermaidGraph, val measurer: MermaidTextMeasurer, val metrics: MermaidMetrics) {
    private val horizontal = graph.direction.horizontal
    private val vertices = mutableListOf<Vertex>()
    private val byId = HashMap<String, Vertex>()
    private val edges = graph.edges
    private val hasLabels = edges.any { it.label != null && it.from != it.to }
    /** Per edge: vertex chain from original source to original target (dummies included). */
    private val chains = HashMap<Int, List<Vertex>>()
    private val labelVertex = HashMap<Int, Vertex>()

    fun run(): MermaidScene {
        createVertices()
        rank()
        insertDummies()
        order()
        position()
        return buildScene()
    }

    // 1. sizes ------------------------------------------------------------------------------

    private fun textSize(text: String): Pair<Float, Float> {
        val lines = text.split('\n')
        val width = lines.maxOf { measurer.width(it) }
        return width to lines.size * metrics.lineHeight
    }

    private fun nodeSize(node: MermaidNode): Pair<Float, Float> {
        val (tw, th) = textSize(node.label)
        val h = th + 2 * PAD_Y
        return when (node.shape) {
            MermaidShape.Rect, MermaidShape.Round -> tw + 2 * PAD_X to h
            MermaidShape.Stadium -> tw + h to h
            MermaidShape.Subroutine -> tw + 2 * PAD_X + 16 to h
            MermaidShape.Cylinder -> tw + 2 * PAD_X to h + 14
            MermaidShape.Circle -> (max(tw, th) + 2 * PAD_Y).let { it to it }
            MermaidShape.DoubleCircle -> (max(tw, th) + 2 * PAD_Y + 10).let { it to it }
            MermaidShape.Asymmetric -> tw + 2 * PAD_X + h / 2 to h
            MermaidShape.Diamond -> (tw / 2 / 0.6f + PAD_Y) * 2 to (th / 2 / 0.4f + PAD_Y) * 2
            MermaidShape.Hexagon -> tw + 2 * PAD_X + h / 2 to h
            MermaidShape.Parallelogram, MermaidShape.ParallelogramAlt,
            MermaidShape.Trapezoid, MermaidShape.TrapezoidAlt -> tw + 2 * PAD_X + h * 0.7f to h
        }
    }

    private fun createVertices() {
        val groupOf = HashMap<String, String>()
        // Outermost subgraph wins: inner ones are listed first, so later entries overwrite.
        graph.subgraphs.forEach { sub -> sub.nodes.forEach { groupOf[it] = sub.id } }
        graph.nodes.forEach { node ->
            val (w, h) = nodeSize(node)
            val v = if (horizontal) Vertex(vertices.size, h, w, node) else Vertex(vertices.size, w, h, node)
            v.group = groupOf[node.id]
            vertices += v
            byId[node.id] = v
        }
    }

    // 2. ranks ------------------------------------------------------------------------------

    /** Edges as (from, to, minLength) after reversing back edges; reversed[i] tells which ones. */
    private val reversed = BooleanArray(edges.size)

    private fun rank() {
        val out = HashMap<Int, MutableList<Int>>()
        edges.forEachIndexed { i, e -> if (e.from != e.to) out.getOrPut(byId.getValue(e.from).index) { mutableListOf() } += i }
        val state = IntArray(vertices.size) // 0 new, 1 on stack, 2 done
        fun dfs(v: Int) {
            state[v] = 1
            out[v]?.forEach { i ->
                val t = byId.getValue(edges[i].to).index
                when (state[t]) {
                    0 -> dfs(t)
                    1 -> reversed[i] = true
                }
            }
            state[v] = 2
        }
        vertices.indices.forEach { if (state[it] == 0) dfs(it) }

        val factor = if (hasLabels) 2 else 1
        val incoming = Array(vertices.size) { mutableListOf<Pair<Int, Int>>() }
        val outgoing = Array(vertices.size) { mutableListOf<Int>() }
        edges.forEachIndexed { i, e ->
            if (e.from == e.to) return@forEachIndexed
            val (a, b) = oriented(i)
            incoming[b.index] += a.index to e.length * factor
            outgoing[a.index] += b.index
        }
        // Kahn's topological order, longest path from the sources.
        val pending = IntArray(vertices.size) { incoming[it].size }
        val queue = ArrayDeque(vertices.indices.filter { pending[it] == 0 })
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            vertices[v].rank = incoming[v].maxOfOrNull { (u, len) -> vertices[u].rank + len } ?: 0
            outgoing[v].forEach { t -> if (--pending[t] == 0) queue += t }
        }
        // Pull sources down next to their first successor (avoids long edges from rank 0).
        vertices.filter { incoming[it.index].isEmpty() && outgoing[it.index].isNotEmpty() }.forEach { v ->
            val minChild = edges.indices.filter { edges[it].from != edges[it].to && oriented(it).first === v }
                .minOf { oriented(it).second.rank - edges[it].length * factor }
            if (minChild > v.rank) v.rank = minChild
        }
    }

    /** (tail, head) of edge [i] as used by the layered graph (back edges reversed). */
    private fun oriented(i: Int): Pair<Vertex, Vertex> {
        val a = byId.getValue(edges[i].from)
        val b = byId.getValue(edges[i].to)
        return if (reversed[i]) b to a else a to b
    }

    // 3. dummies ----------------------------------------------------------------------------

    private fun insertDummies() {
        edges.forEachIndexed { i, e ->
            if (e.from == e.to) return@forEachIndexed
            val (a, b) = oriented(i)
            val chain = mutableListOf(a)
            val sameGroup = a.group != null && a.group == b.group
            val labelRank = if (e.label != null && b.rank - a.rank >= 2) a.rank + (b.rank - a.rank) / 2 else -1
            for (r in a.rank + 1 until b.rank) {
                val dummy = if (r == labelRank) {
                    val (tw, th) = textSize(e.label!!)
                    val (lw, lh) = tw + 8 to th + 4
                    if (horizontal) Vertex(vertices.size, lh, lw, edge = i, labelOf = i) else Vertex(vertices.size, lw, lh, edge = i, labelOf = i)
                } else Vertex(vertices.size, 0f, 0f, edge = i)
                dummy.rank = r
                if (sameGroup) dummy.group = a.group
                vertices += dummy
                if (dummy.labelOf >= 0) labelVertex[i] = dummy
                chain += dummy
            }
            chain += b
            chain.zipWithNext { u, v -> u.down += v.index; v.up += u.index }
            chains[i] = if (reversed[i]) chain.reversed() else chain
        }
    }

    // 4. order ------------------------------------------------------------------------------

    private lateinit var layers: List<MutableList<Vertex>>

    private fun order() {
        val maxRank = vertices.maxOf { it.rank }
        val built = List(maxRank + 1) { mutableListOf<Vertex>() }
        val seen = BooleanArray(vertices.size)
        fun visit(v: Vertex) {
            if (seen[v.index]) return
            seen[v.index] = true
            built[v.rank] += v
            v.down.forEach { visit(vertices[it]) }
        }
        vertices.filter { !it.isDummy && it.up.isEmpty() }.forEach(::visit)
        vertices.forEach(::visit)
        layers = built
        renumber()

        var best = layers.map { it.toList() }
        var bestCrossings = crossings()
        repeat(24) { iteration ->
            val downward = iteration % 2 == 0
            val range = if (downward) 1..maxRank else (maxRank - 1) downTo 0
            for (r in range) sortLayer(layers[r], if (downward) { v -> v.up } else { v -> v.down })
            val count = crossings()
            if (count < bestCrossings) {
                bestCrossings = count
                best = layers.map { it.toList() }
            }
        }
        best.forEachIndexed { r, layer -> layers[r].clear(); layers[r].addAll(layer) }
        renumber()
    }

    private fun renumber() = layers.forEach { layer -> layer.forEachIndexed { i, v -> v.order = i } }

    private fun sortLayer(layer: MutableList<Vertex>, neighbours: (Vertex) -> List<Int>) {
        val bary = HashMap<Int, Float>()
        layer.forEach { v ->
            val n = neighbours(v)
            bary[v.index] = if (n.isEmpty()) v.order.toFloat() else n.map { vertices[it].order.toFloat() }.average().toFloat()
        }
        val groupKey = layer.filter { it.group != null }.groupBy { it.group }.mapValues { (_, vs) -> vs.map { bary.getValue(it.index) }.average().toFloat() }
        val sorted = layer.sortedWith(compareBy<Vertex>({ v -> v.group?.let { groupKey.getValue(it) } ?: bary.getValue(v.index) }, { it.group ?: "" }, { bary.getValue(it.index) }))
        layer.clear()
        layer.addAll(sorted)
        layer.forEachIndexed { i, v -> v.order = i }
    }

    private fun crossings(): Int {
        var total = 0
        for (r in 0 until layers.size - 1) {
            val links = layers[r].flatMap { u -> u.down.map { u.order to vertices[it].order } }
            for (i in links.indices) for (j in i + 1 until links.size) {
                val (a1, b1) = links[i]
                val (a2, b2) = links[j]
                if ((a1 < a2 && b1 > b2) || (a1 > a2 && b1 < b2)) total++
            }
        }
        return total
    }

    // 5. position ---------------------------------------------------------------------------

    private fun gap(a: Vertex, b: Vertex): Float {
        val base = if (a.isDummy || b.isDummy) EDGE_SEP else NODE_SEP
        // Different subgraphs side by side need room for the two borders.
        val clusters = if (a.group != b.group && (a.group != null || b.group != null)) 24f else 0f
        return (a.w + b.w) / 2 + base + clusters
    }

    private fun position() {
        layers.forEach { layer ->
            var x = 0f
            layer.forEachIndexed { i, v -> if (i > 0) x += gap(layer[i - 1], v); v.x = x }
        }
        repeat(12) { iteration ->
            val mode = iteration % 3 // down, up, both
            val range = if (mode == 1) layers.indices.reversed() else layers.indices
            for (r in range) {
                val layer = layers[r]
                val desired = layer.map { v ->
                    val n = when (mode) { 0 -> v.up; 1 -> v.down; else -> v.up + v.down }
                    if (n.isEmpty()) v.x else n.map { vertices[it].x }.average().toFloat()
                }
                place(layer, desired)
            }
        }
        val minX = vertices.minOf { it.x - it.w / 2 }
        vertices.forEach { it.x -= minX }

        val gapMain = when {
            hasLabels -> RANK_SEP / 2
            graph.subgraphs.isNotEmpty() -> RANK_SEP + 16
            else -> RANK_SEP
        }
        var y = 0f
        layers.forEach { layer ->
            val h = layer.maxOfOrNull { it.h } ?: 0f
            layer.forEach { it.y = y + h / 2 }
            y += h + gapMain
        }
    }

    /** Positions closest to [desired] keeping order and gaps: weighted pool-adjacent-violators. */
    private fun place(layer: List<Vertex>, desired: List<Float>) {
        if (layer.isEmpty()) return
        val offsets = FloatArray(layer.size)
        for (i in 1 until layer.size) offsets[i] = offsets[i - 1] + gap(layer[i - 1], layer[i])
        // Long edges (dummies) weigh more, so they stay straight.
        val weights = layer.map { if (it.isDummy) 3f else 1f }
        val blockValue = mutableListOf<Float>()
        val blockWeight = mutableListOf<Float>()
        val blockSize = mutableListOf<Int>()
        layer.indices.forEach { i ->
            blockValue += desired[i] - offsets[i]
            blockWeight += weights[i]
            blockSize += 1
            while (blockValue.size > 1 && blockValue[blockValue.size - 2] > blockValue.last()) {
                val w = blockWeight.removeAt(blockWeight.lastIndex) + blockWeight.last()
                val v = (blockValue.removeAt(blockValue.lastIndex) * (w - blockWeight.last()) + blockValue.last() * blockWeight.last()) / w
                val s = blockSize.removeAt(blockSize.lastIndex) + blockSize.last()
                blockValue[blockValue.size - 1] = v
                blockWeight[blockWeight.size - 1] = w
                blockSize[blockSize.size - 1] = s
            }
        }
        var i = 0
        blockValue.indices.forEach { b -> repeat(blockSize[b]) { layer[i].x = blockValue[b] + offsets[i]; i++ } }
    }

    // 6. scene ------------------------------------------------------------------------------

    private class Box(val cx: Float, val cy: Float, val w: Float, val h: Float)

    private var width = 0f
    private var height = 0f

    /** Layout coordinates (top-down) → final coordinates for the graph direction. */
    private fun map(x: Float, y: Float): Pair<Float, Float> = when (graph.direction) {
        MermaidDirection.TopDown -> x to y
        MermaidDirection.BottomUp -> x to height - y
        MermaidDirection.LeftRight -> y to x
        MermaidDirection.RightLeft -> width - y to x
    }

    private fun boxOf(v: Vertex): Box {
        val (x, y) = map(v.x, v.y)
        return if (horizontal) Box(x, y, v.h, v.w) else Box(x, y, v.w, v.h)
    }

    private fun buildScene(): MermaidScene {
        val extentX = vertices.maxOf { it.x + it.w / 2 }
        val extentY = vertices.maxOf { it.y + it.h / 2 }
        // Extents of the final drawing before margins (needed by the BT / RL flips).
        width = if (horizontal) extentY else extentX
        height = if (horizontal) extentX else extentY
        val boxes = vertices.associate { it.index to boxOf(it) }

        val clusterItems = mutableListOf<SceneItem>()
        val clusterBoxes = HashMap<String, FloatArray>()
        graph.subgraphs.forEach { sub ->
            val rects = sub.nodes.mapNotNull { id -> byId[id]?.let { boxes.getValue(it.index) } }
                .map { floatArrayOf(it.cx - it.w / 2, it.cy - it.h / 2, it.cx + it.w / 2, it.cy + it.h / 2) } +
                graph.subgraphs.filter { inner -> inner !== sub && inner.nodes.isNotEmpty() && sub.nodes.containsAll(inner.nodes) }
                    .mapNotNull { clusterBoxes[it.id] }
            if (rects.isEmpty()) return@forEach
            val titleH = if (sub.title.isNotBlank()) textSize(sub.title).second + 6 else 0f
            val pad = 12f
            val box = floatArrayOf(rects.minOf { it[0] } - pad, rects.minOf { it[1] } - pad - titleH, rects.maxOf { it[2] } + pad, rects.maxOf { it[3] } + pad)
            val titleW = if (sub.title.isNotBlank()) textSize(sub.title).first + 2 * pad else 0f
            if (box[2] - box[0] < titleW) { val grow = (titleW - (box[2] - box[0])) / 2; box[0] -= grow; box[2] += grow }
            clusterBoxes[sub.id] = box
        }
        // Clusters can stick out of the node extents: shift everything so nothing is cut.
        val minX = min(0f, clusterBoxes.values.minOfOrNull { it[0] } ?: 0f)
        val minY = min(0f, clusterBoxes.values.minOfOrNull { it[1] } ?: 0f)
        val maxX = max(width, clusterBoxes.values.maxOfOrNull { it[2] } ?: 0f)
        val maxY = max(height, clusterBoxes.values.maxOfOrNull { it[3] } ?: 0f)
        val dx = MARGIN - minX
        val dy = MARGIN - minY
        fun Box.moved() = Box(cx + dx, cy + dy, w, h)
        val placed = boxes.mapValues { it.value.moved() }

        // Outer clusters first so inner ones are drawn on top.
        graph.subgraphs.reversed().forEach { sub ->
            val b = clusterBoxes[sub.id] ?: return@forEach
            val x0 = b[0] + dx; val y0 = b[1] + dy; val x1 = b[2] + dx; val y1 = b[3] + dy
            clusterItems += ScenePath(rectPath(x0, y0, x1, y1, 6f), SceneColor(MermaidRole.ClusterFill), SceneColor(MermaidRole.ClusterStroke), 1f)
            if (sub.title.isNotBlank()) {
                val (_, th) = textSize(sub.title)
                clusterItems += SceneText(sub.title.split('\n'), (x0 + x1) / 2, y0 + 6 + th / 2, SceneColor(MermaidRole.ClusterText), bold = true)
            }
        }

        val edgeItems = mutableListOf<SceneItem>()
        val labelItems = mutableListOf<SceneItem>()
        edges.forEachIndexed { i, e ->
            if (e.line == MermaidLine.Invisible) return@forEachIndexed
            val color = SceneColor(MermaidRole.Edge)
            val strokeWidth = if (e.line == MermaidLine.Thick) 3.2f else 1.6f
            val dash = if (e.line == MermaidLine.Dotted) Dash.Dashed else Dash.None
            if (e.from == e.to) {
                val box = placed.getValue(byId.getValue(e.from).index)
                selfLoop(box, e, color, strokeWidth, dash, edgeItems, labelItems)
                return@forEachIndexed
            }
            val chain = chains.getValue(i)
            val source = chain.first()
            val target = chain.last()
            val points = straighten(chain.map { v -> placed.getValue(v.index).let { floatArrayOf(it.cx, it.cy) } }, chain.map { it.labelOf >= 0 })
            val sourceBox = placed.getValue(source.index)
            val targetBox = placed.getValue(target.index)
            points[0] = clip(source.node!!.shape, sourceBox, points[1])
            points[points.size - 1] = clip(target.node!!.shape, targetBox, points[points.size - 2])
            edgeItems += edgePath(points, e, color, strokeWidth, dash)
            e.label?.let { label ->
                val at = labelVertex[i]?.let { placed.getValue(it.index) }?.let { floatArrayOf(it.cx, it.cy) }
                    ?: midpoint(points)
                labelItems += labelBox(label, at[0], at[1])
            }
        }

        val nodeItems = mutableListOf<SceneItem>()
        vertices.filter { !it.isDummy }.forEach { v ->
            val node = v.node!!
            val box = placed.getValue(v.index)
            val style = node.style
            val fill = SceneColor(MermaidRole.NodeFill, style.fill)
            val stroke = SceneColor(MermaidRole.NodeStroke, style.stroke)
            val strokeWidth = style.strokeWidth ?: 1.4f
            val dash = if (style.dashed) Dash.Dashed else Dash.None
            shapePaths(node.shape, box).forEachIndexed { index, commands ->
                // The first path is the outline (filled); the others are inner decorations.
                nodeItems += ScenePath(commands, if (index == 0) fill else null, stroke, strokeWidth, dash)
            }
            // A custom fill without a text color gets dark or light text by contrast (theme text could vanish on it).
            val textColor = style.color ?: style.fill?.takeIf { (it ushr 24) > 0x40 }?.let { if (luminance(it) > 0.5f) 0xFF1F2328.toInt() else 0xFFFFFFFF.toInt() }
            nodeItems += SceneText(node.label.split('\n'), box.cx, box.cy + shapeTextShift(node.shape, box), SceneColor(MermaidRole.Text, textColor))
        }

        return MermaidScene(
            maxX - minX + 2 * MARGIN,
            maxY - minY + 2 * MARGIN,
            clusterItems + edgeItems + nodeItems + labelItems,
            metrics,
        )
    }

    /**
     * Drops bend points (dummies) that lie almost on the line between their neighbours: a bend of a
     * few px would turn into a visible S-wiggle once the path is smoothed. Label points are kept.
     */
    private fun straighten(points: List<FloatArray>, keep: List<Boolean>): MutableList<FloatArray> {
        val result = points.toMutableList()
        val pinned = keep.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            for (i in 1 until result.size - 1) {
                if (pinned[i]) continue
                val a = result[i - 1]; val p = result[i]; val b = result[i + 1]
                val dx = b[0] - a[0]; val dy = b[1] - a[1]
                val len = sqrt(dx * dx + dy * dy).takeIf { it > 0f } ?: continue
                val distance = abs((p[0] - a[0]) * dy - (p[1] - a[1]) * dx) / len
                if (distance < 14f) {
                    result.removeAt(i); pinned.removeAt(i); changed = true
                    break
                }
            }
        }
        return result
    }

    private fun midpoint(points: List<FloatArray>): FloatArray {
        val a = points[(points.size - 1) / 2]
        val b = points[points.size / 2]
        return floatArrayOf((a[0] + b[0]) / 2, (a[1] + b[1]) / 2)
    }

    private fun labelBox(label: String, cx: Float, cy: Float): List<SceneItem> {
        val (tw, th) = textSize(label)
        val w = tw + 8
        val h = th + 2
        return listOf(
            ScenePath(rectPath(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, 3f), SceneColor(MermaidRole.LabelBackground), null, 0f),
            SceneText(label.split('\n'), cx, cy, SceneColor(MermaidRole.Text)),
        )
    }

    /** Cubic curve through the points, tangents along the main axis; markers at the ends. */
    private fun edgePath(points: MutableList<FloatArray>, e: MermaidEdge, color: SceneColor, strokeWidth: Float, dash: Dash): List<SceneItem> {
        val items = mutableListOf<SceneItem>()
        val n = points.size
        fun control(i: Int, j: Int): Pair<FloatArray, FloatArray> {
            val a = points[i]; val b = points[j]
            return if (horizontal) {
                val d = (b[0] - a[0]) / 2
                floatArrayOf(a[0] + d, a[1]) to floatArrayOf(b[0] - d, b[1])
            } else {
                val d = (b[1] - a[1]) / 2
                floatArrayOf(a[0], a[1] + d) to floatArrayOf(b[0], b[1] - d)
            }
        }
        val segments = (0 until n - 1).map { control(it, it + 1) }.toMutableList()
        // The end segments leave/enter the node straight towards the next point (no sideways hook).
        fun straighten(from: FloatArray, to: FloatArray): Pair<FloatArray, FloatArray> {
            val c1 = floatArrayOf(from[0] + (to[0] - from[0]) / 3, from[1] + (to[1] - from[1]) / 3)
            val c2 = floatArrayOf(from[0] + (to[0] - from[0]) * 2 / 3, from[1] + (to[1] - from[1]) * 2 / 3)
            return c1 to c2
        }
        if (n == 2) segments[0] = straighten(points[0], points[1])

        // Markers: shorten the path so the stroke does not run through them.
        val endTip = points[n - 1]
        val endDir = unit(segments.last().second, endTip, points[n - 2])
        val endBack = marker(e.endEnd, endTip, endDir, color, items)
        points[n - 1] = floatArrayOf(endTip[0] - endDir[0] * endBack, endTip[1] - endDir[1] * endBack)
        val startTip = points[0]
        val startDir = unit(segments.first().first, startTip, points[1])
        val startBack = marker(e.startEnd, startTip, startDir, color, items)
        points[0] = floatArrayOf(startTip[0] - startDir[0] * startBack, startTip[1] - startDir[1] * startBack)
        if (n == 2) segments[0] = straighten(points[0], points[1])
        else {
            segments[0] = control(0, 1).let { (c1, _) -> c1 to segments[0].second }
            segments[n - 2] = control(n - 2, n - 1).let { (_, c2) -> segments[n - 2].first to c2 }
        }

        val commands = mutableListOf<PathCmd>(PathCmd.MoveTo(points[0][0], points[0][1]))
        segments.forEachIndexed { i, (c1, c2) ->
            val p = points[i + 1]
            commands += PathCmd.CubicTo(c1[0], c1[1], c2[0], c2[1], p[0], p[1])
        }
        items.add(0, ScenePath(commands, null, color, strokeWidth, dash))
        return items
    }

    /** Unit vector pointing into [tip] from [control] (falls back to [other] when they coincide). */
    private fun unit(control: FloatArray, tip: FloatArray, other: FloatArray): FloatArray {
        var dx = tip[0] - control[0]
        var dy = tip[1] - control[1]
        if (abs(dx) + abs(dy) < 0.5f) { dx = tip[0] - other[0]; dy = tip[1] - other[1] }
        val len = sqrt(dx * dx + dy * dy).takeIf { it > 0f } ?: return floatArrayOf(0f, 1f)
        return floatArrayOf(dx / len, dy / len)
    }

    /** Adds the marker at [tip] facing [dir]; returns how much the line must be shortened. */
    private fun marker(end: MermaidEnd, tip: FloatArray, dir: FloatArray, color: SceneColor, items: MutableList<SceneItem>): Float {
        val (ux, uy) = dir[0] to dir[1]
        val (nx, ny) = -uy to ux
        return when (end) {
            MermaidEnd.None -> 0f
            MermaidEnd.Arrow -> {
                val bx = tip[0] - ux * ARROW
                val by = tip[1] - uy * ARROW
                val half = ARROW * 0.5f
                items += ScenePath(
                    listOf(PathCmd.MoveTo(tip[0], tip[1]), PathCmd.LineTo(bx + nx * half, by + ny * half), PathCmd.LineTo(bx - nx * half, by - ny * half), PathCmd.Close),
                    color, color, 1f,
                )
                ARROW - 1f
            }
            MermaidEnd.Circle -> {
                val r = 4f
                items += ScenePath(ellipsePath(tip[0] - ux * r, tip[1] - uy * r, r, r), color, color, 1f)
                2 * r
            }
            MermaidEnd.Cross -> {
                val s = 4f
                val cx = tip[0] - ux * s
                val cy = tip[1] - uy * s
                items += ScenePath(
                    listOf(
                        PathCmd.MoveTo(cx - (ux + nx) * s, cy - (uy + ny) * s), PathCmd.LineTo(cx + (ux + nx) * s, cy + (uy + ny) * s),
                        PathCmd.MoveTo(cx - (ux - nx) * s, cy - (uy - ny) * s), PathCmd.LineTo(cx + (ux - nx) * s, cy + (uy - ny) * s),
                    ),
                    null, color, 1.8f,
                )
                s
            }
        }
    }

    private fun selfLoop(box: Box, e: MermaidEdge, color: SceneColor, strokeWidth: Float, dash: Dash, edges: MutableList<SceneItem>, labels: MutableList<SceneItem>) {
        val right = box.cx + box.w / 2
        val top = box.cy - box.h / 4
        val bottom = box.cy + box.h / 4
        val reach = 32f
        val start = floatArrayOf(right, top)
        val end = floatArrayOf(right, bottom)
        val items = mutableListOf<SceneItem>()
        val back = marker(e.endEnd, end, floatArrayOf(-1f, 0f), color, items)
        edges += ScenePath(
            listOf(PathCmd.MoveTo(start[0], start[1]), PathCmd.CubicTo(right + reach, top - 14, right + reach, bottom + 14, end[0] + back, end[1])),
            null, color, strokeWidth, dash,
        )
        edges += items
        e.label?.let { labels += labelBox(it, right + reach + textSize(it).first / 2 + 6, box.cy) }
    }

    /** Point where the segment from the node center towards [toward] leaves the outline. */
    private fun clip(shape: MermaidShape, box: Box, toward: FloatArray): FloatArray {
        val outline = outline(shape, box)
        val ox = box.cx; val oy = box.cy
        val dx = toward[0] - ox; val dy = toward[1] - oy
        var best = Float.MAX_VALUE
        for (i in outline.indices) {
            val a = outline[i]; val b = outline[(i + 1) % outline.size]
            val ex = b[0] - a[0]; val ey = b[1] - a[1]
            val den = dx * ey - dy * ex
            if (abs(den) < 1e-6f) continue
            val t = ((a[0] - ox) * ey - (a[1] - oy) * ex) / den
            val s = ((a[0] - ox) * dy - (a[1] - oy) * dx) / den
            if (t > 0f && s in 0f..1f && t < best) best = t
        }
        if (best == Float.MAX_VALUE) return floatArrayOf(ox, oy)
        return floatArrayOf(ox + dx * best, oy + dy * best)
    }

    /** Polygon approximation of a shape, for clipping edges. */
    private fun outline(shape: MermaidShape, b: Box): List<FloatArray> {
        val l = b.cx - b.w / 2; val r = b.cx + b.w / 2; val t = b.cy - b.h / 2; val bo = b.cy + b.h / 2
        val slant = b.h * 0.35f
        return when (shape) {
            MermaidShape.Circle, MermaidShape.DoubleCircle -> (0 until 32).map { i ->
                val a = 2 * PI * i / 32
                floatArrayOf(b.cx + (b.w / 2 * cos(a)).toFloat(), b.cy + (b.h / 2 * sin(a)).toFloat())
            }
            MermaidShape.Diamond -> listOf(floatArrayOf(b.cx, t), floatArrayOf(r, b.cy), floatArrayOf(b.cx, bo), floatArrayOf(l, b.cy))
            MermaidShape.Hexagon -> {
                val k = b.h / 4
                listOf(floatArrayOf(l + k, t), floatArrayOf(r - k, t), floatArrayOf(r, b.cy), floatArrayOf(r - k, bo), floatArrayOf(l + k, bo), floatArrayOf(l, b.cy))
            }
            MermaidShape.Parallelogram -> listOf(floatArrayOf(l + slant, t), floatArrayOf(r, t), floatArrayOf(r - slant, bo), floatArrayOf(l, bo))
            MermaidShape.ParallelogramAlt -> listOf(floatArrayOf(l, t), floatArrayOf(r - slant, t), floatArrayOf(r, bo), floatArrayOf(l + slant, bo))
            MermaidShape.Trapezoid -> listOf(floatArrayOf(l + slant, t), floatArrayOf(r - slant, t), floatArrayOf(r, bo), floatArrayOf(l, bo))
            MermaidShape.TrapezoidAlt -> listOf(floatArrayOf(l, t), floatArrayOf(r, t), floatArrayOf(r - slant, bo), floatArrayOf(l + slant, bo))
            MermaidShape.Asymmetric -> listOf(floatArrayOf(l, t), floatArrayOf(r, t), floatArrayOf(r, bo), floatArrayOf(l, bo), floatArrayOf(l + b.h / 4, b.cy))
            else -> listOf(floatArrayOf(l, t), floatArrayOf(r, t), floatArrayOf(r, bo), floatArrayOf(l, bo))
        }
    }

    private fun shapeTextShift(shape: MermaidShape, box: Box): Float = if (shape == MermaidShape.Cylinder) 4f else 0f

    /** Drawing paths: first the filled outline, then inner strokes (subroutine bars, cylinder rim, inner circle). */
    private fun shapePaths(shape: MermaidShape, b: Box): List<List<PathCmd>> {
        val l = b.cx - b.w / 2; val r = b.cx + b.w / 2; val t = b.cy - b.h / 2; val bo = b.cy + b.h / 2
        fun polygon(points: List<FloatArray>) = listOf(PathCmd.MoveTo(points[0][0], points[0][1])) +
            points.drop(1).map { PathCmd.LineTo(it[0], it[1]) } + PathCmd.Close
        return when (shape) {
            MermaidShape.Rect -> listOf(rectPath(l, t, r, bo, 2f))
            MermaidShape.Round -> listOf(rectPath(l, t, r, bo, 8f))
            MermaidShape.Stadium -> listOf(rectPath(l, t, r, bo, b.h / 2))
            MermaidShape.Subroutine -> listOf(
                rectPath(l, t, r, bo, 0f),
                listOf(PathCmd.MoveTo(l + 8, t), PathCmd.LineTo(l + 8, bo), PathCmd.MoveTo(r - 8, t), PathCmd.LineTo(r - 8, bo)),
            )
            MermaidShape.Cylinder -> {
                val ry = 7f
                val rx = b.w / 2
                val k = 0.5523f
                val body = listOf(
                    PathCmd.MoveTo(l, t + ry),
                    PathCmd.CubicTo(l, t + ry - ry * k, b.cx - rx * k, t, b.cx, t),
                    PathCmd.CubicTo(b.cx + rx * k, t, r, t + ry - ry * k, r, t + ry),
                    PathCmd.LineTo(r, bo - ry),
                    PathCmd.CubicTo(r, bo - ry + ry * k, b.cx + rx * k, bo, b.cx, bo),
                    PathCmd.CubicTo(b.cx - rx * k, bo, l, bo - ry + ry * k, l, bo - ry),
                    PathCmd.Close,
                )
                val rim = listOf(
                    PathCmd.MoveTo(l, t + ry),
                    PathCmd.CubicTo(l, t + ry + ry * k, b.cx - rx * k, t + 2 * ry, b.cx, t + 2 * ry),
                    PathCmd.CubicTo(b.cx + rx * k, t + 2 * ry, r, t + ry + ry * k, r, t + ry),
                )
                listOf(body, rim)
            }
            MermaidShape.Circle -> listOf(ellipsePath(b.cx, b.cy, b.w / 2, b.h / 2))
            MermaidShape.DoubleCircle -> listOf(ellipsePath(b.cx, b.cy, b.w / 2, b.h / 2), ellipsePath(b.cx, b.cy, b.w / 2 - 5, b.h / 2 - 5))
            else -> listOf(polygon(outline(shape, b)))
        }
    }
}

internal fun rectPath(x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): List<PathCmd> {
    val r = min(radius, min((x1 - x0) / 2, (y1 - y0) / 2))
    if (r <= 0f) return listOf(PathCmd.MoveTo(x0, y0), PathCmd.LineTo(x1, y0), PathCmd.LineTo(x1, y1), PathCmd.LineTo(x0, y1), PathCmd.Close)
    val k = r * 0.5523f
    return listOf(
        PathCmd.MoveTo(x0 + r, y0),
        PathCmd.LineTo(x1 - r, y0), PathCmd.CubicTo(x1 - r + k, y0, x1, y0 + r - k, x1, y0 + r),
        PathCmd.LineTo(x1, y1 - r), PathCmd.CubicTo(x1, y1 - r + k, x1 - r + k, y1, x1 - r, y1),
        PathCmd.LineTo(x0 + r, y1), PathCmd.CubicTo(x0 + r - k, y1, x0, y1 - r + k, x0, y1 - r),
        PathCmd.LineTo(x0, y0 + r), PathCmd.CubicTo(x0, y0 + r - k, x0 + r - k, y0, x0 + r, y0),
        PathCmd.Close,
    )
}

internal fun ellipsePath(cx: Float, cy: Float, rx: Float, ry: Float): List<PathCmd> {
    val kx = rx * 0.5523f
    val ky = ry * 0.5523f
    return listOf(
        PathCmd.MoveTo(cx + rx, cy),
        PathCmd.CubicTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry),
        PathCmd.CubicTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy),
        PathCmd.CubicTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry),
        PathCmd.CubicTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy),
        PathCmd.Close,
    )
}

/** Parse + layout in one call; null when the block is not a supported flowchart. */
internal fun mermaidScene(source: String, measurer: MermaidTextMeasurer, metrics: MermaidMetrics = MermaidMetrics()): MermaidScene? =
    parseMermaidFlowchart(source)?.let { layoutMermaid(it, measurer, metrics) }

/** Relative luminance (0 dark … 1 light) of an ARGB color, approximate sRGB weights. */
private fun luminance(argb: Int): Float {
    val r = (argb shr 16 and 0xFF) / 255f
    val g = (argb shr 8 and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    return 0.299f * r + 0.587f * g + 0.114f * b
}
