// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

/*
 * Mermaid flowcharts, part 3 of 3 (HTML export): scene → inline SVG.
 *
 * Colors are CSS custom properties (`--m-node`, `--m-edge`…) defined by the export stylesheet, so the
 * diagram follows the page's light/dark scheme; explicit Mermaid styles are written as literal colors.
 */

internal fun mermaidSvg(scene: MermaidScene, source: String): String = buildString {
    val w = fmt(scene.width)
    val h = fmt(scene.height)
    append("<svg class=\"mermaid\" xmlns=\"http://www.w3.org/2000/svg\" width=\"$w\" height=\"$h\" viewBox=\"0 0 $w $h\" role=\"img\"")
    append(" aria-label=\"").append(svgEscape(source.lineSequence().firstOrNull().orEmpty())).append("\">\n")
    scene.items.forEach { item ->
        when (item) {
            is ScenePath -> {
                append("<path d=\"").append(pathData(item.commands)).append('"')
                append(" fill=\"").append(item.fill?.let(::svgColor) ?: "none").append('"')
                if (item.stroke != null && item.strokeWidth > 0f) {
                    append(" stroke=\"").append(svgColor(item.stroke)).append("\" stroke-width=\"").append(fmt(item.strokeWidth)).append('"')
                    when (item.dash) {
                        Dash.Dashed -> append(" stroke-dasharray=\"5 4\"")
                        Dash.Dotted -> append(" stroke-dasharray=\"2 3\"")
                        Dash.None -> Unit
                    }
                    append(" stroke-linejoin=\"round\"")
                }
                append("/>\n")
            }
            is SceneText -> {
                val lh = scene.metrics.lineHeight
                val top = item.cy - item.lines.size * lh / 2
                append("<text text-anchor=\"middle\" dominant-baseline=\"central\" font-size=\"").append(fmt(scene.metrics.fontSize)).append('"')
                if (item.bold) append(" font-weight=\"600\"")
                append(" fill=\"").append(svgColor(item.color)).append("\">")
                item.lines.forEachIndexed { i, line ->
                    append("<tspan x=\"").append(fmt(item.cx)).append("\" y=\"").append(fmt(top + (i + 0.5f) * lh)).append("\">")
                        .append(svgEscape(line)).append("</tspan>")
                }
                append("</text>\n")
            }
        }
    }
    append("</svg>")
}

private fun svgColor(color: SceneColor): String = color.custom?.let(::argbToCss) ?: when (color.role) {
    MermaidRole.NodeFill -> "var(--m-node)"
    MermaidRole.NodeStroke -> "var(--m-node-stroke)"
    MermaidRole.Edge -> "var(--m-edge)"
    MermaidRole.Text -> "var(--m-text)"
    MermaidRole.LabelBackground -> "var(--m-label)"
    MermaidRole.ClusterFill -> "var(--m-cluster)"
    MermaidRole.ClusterStroke -> "var(--m-cluster-stroke)"
    MermaidRole.ClusterText -> "var(--m-text)"
}

internal fun argbToCss(argb: Int): String {
    val alpha = (argb ushr 24) and 0xFF
    val rgb = (argb and 0xFFFFFF).toString(16).padStart(6, '0')
    return if (alpha == 0xFF) "#$rgb" else if (alpha == 0) "none" else "#$rgb" + alpha.toString(16).padStart(2, '0')
}

private fun pathData(commands: List<PathCmd>): String = commands.joinToString(" ") { c ->
    when (c) {
        is PathCmd.MoveTo -> "M${fmt(c.x)} ${fmt(c.y)}"
        is PathCmd.LineTo -> "L${fmt(c.x)} ${fmt(c.y)}"
        is PathCmd.CubicTo -> "C${fmt(c.x1)} ${fmt(c.y1)} ${fmt(c.x2)} ${fmt(c.y2)} ${fmt(c.x)} ${fmt(c.y)}"
        PathCmd.Close -> "Z"
    }
}

/** One decimal, no trailing ".0": keeps the SVG compact and stable across platforms. */
private fun fmt(value: Float): String {
    val tenths = kotlin.math.round(value * 10).toLong()
    val sign = if (tenths < 0) "-" else ""
    val abs = kotlin.math.abs(tenths)
    return if (abs % 10 == 0L) "$sign${abs / 10}" else "$sign${abs / 10}.${abs % 10}"
}

private fun svgEscape(value: String): String =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
