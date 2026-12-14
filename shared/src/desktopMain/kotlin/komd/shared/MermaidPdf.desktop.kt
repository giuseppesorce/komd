// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import com.openhtmltopdf.css.sheet.FontFaceRule
import com.openhtmltopdf.css.style.CssContext
import com.openhtmltopdf.extend.OutputDevice
import com.openhtmltopdf.extend.SVGDrawer
import com.openhtmltopdf.layout.SharedContext
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder
import com.openhtmltopdf.render.Box
import com.openhtmltopdf.render.RenderingContext
import org.w3c.dom.Element
import java.awt.BasicStroke
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.GeneralPath
import java.awt.image.BufferedImage
import java.io.File

/*
 * Mermaid diagrams in the PDF. OpenHTMLtoPDF hands every <svg> to an [SVGDrawer]; without one it
 * draws nothing (the stock drawer needs Batik, several MB). This drawer only understands the SVGs
 * written by the export for ```mermaid blocks: it reads the source back from `data-mermaid`, lays it
 * out again with AWT font metrics (the same TrueType font as the PDF body text) and draws the scene
 * through the engine's Graphics2D bridge, so the diagram is vector in the PDF. Other <svg> elements
 * are skipped, as before.
 */
internal class MermaidSvgDrawer(private val fontFile: File?) : SVGDrawer {

    private val metrics = MermaidMetrics(fontSize = 13f, lineHeight = 18f)

    private val font: Font by lazy {
        val base = fontFile?.let { runCatching { Font.createFont(Font.TRUETYPE_FONT, it) }.getOrNull() } ?: Font(Font.SANS_SERIF, Font.PLAIN, 1)
        base.deriveFont(metrics.fontSize)
    }

    private val fontMetrics by lazy {
        BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics().run {
            setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            getFontMetrics(font).also { dispose() }
        }
    }

    override fun buildSVGImage(svgElement: Element, box: Box, css: CssContext, cssWidth: Double, cssHeight: Double, dotsPerPixel: Double): SVGDrawer.SVGImage? {
        val source = svgElement.getAttribute("data-mermaid").takeIf { it.isNotEmpty() } ?: return EmptyImage
        val scene = mermaidScene(source, { line -> fontMetrics.stringWidth(line).toFloat() }, metrics) ?: return EmptyImage
        return MermaidImage(scene, dotsPerPixel)
    }

    override fun importFontFaceRules(fontFaceRules: MutableList<FontFaceRule>?, shared: SharedContext?) = Unit
    override fun addFontFile(fontFile: File?, family: String?, weight: Int?, style: BaseRendererBuilder.FontStyle?) = Unit
    override fun close() = Unit

    private object EmptyImage : SVGDrawer.SVGImage {
        override fun getIntrinsicWidth() = 0
        override fun getIntrinsicHeight() = 0
        override fun drawSVG(outputDevice: OutputDevice, ctx: RenderingContext, x: Double, y: Double) = Unit
    }

    /** Page content width in CSS px (A4 minus the 18 mm side margins of the print stylesheet). */
    private val maxWidth = (210 - 2 * 18) / 25.4 * 96

    private inner class MermaidImage(val scene: MermaidScene, val dotsPerPixel: Double) : SVGDrawer.SVGImage {
        val fit = (maxWidth / scene.width).coerceAtMost(1.0)

        override fun getIntrinsicWidth() = (scene.width * fit * dotsPerPixel).toInt()
        override fun getIntrinsicHeight() = (scene.height * fit * dotsPerPixel).toInt()

        override fun drawSVG(outputDevice: OutputDevice, ctx: RenderingContext, x: Double, y: Double) {
            val w = (scene.width * fit).toFloat()
            val h = (scene.height * fit).toFloat()
            outputDevice.drawWithGraphics(x.toFloat(), y.toFloat(), (w * dotsPerPixel).toFloat(), (h * dotsPerPixel).toFloat()) { g ->
                g.scale(fit, fit)
                drawScene(g, scene)
            }
        }
    }

    private fun drawScene(g: Graphics2D, scene: MermaidScene) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.font = font
        scene.items.forEach { item ->
            when (item) {
                is ScenePath -> {
                    val path = GeneralPath()
                    item.commands.forEach { c ->
                        when (c) {
                            is PathCmd.MoveTo -> path.moveTo(c.x, c.y)
                            is PathCmd.LineTo -> path.lineTo(c.x, c.y)
                            is PathCmd.CubicTo -> path.curveTo(c.x1, c.y1, c.x2, c.y2, c.x, c.y)
                            PathCmd.Close -> path.closePath()
                        }
                    }
                    item.fill?.let { fill -> printColor(fill)?.let { g.color = it; g.fill(path) } }
                    if (item.stroke != null && item.strokeWidth > 0f) {
                        val dash = when (item.dash) {
                            Dash.Dashed -> floatArrayOf(5f, 4f)
                            Dash.Dotted -> floatArrayOf(2f, 3f)
                            Dash.None -> null
                        }
                        printColor(item.stroke)?.let { g.color = it }
                        g.stroke = BasicStroke(item.strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, dash, 0f)
                        g.draw(path)
                    }
                }
                is SceneText -> {
                    printColor(item.color)?.let { g.color = it }
                    // Subgraph titles stay regular: a derived bold of a loaded TTF falls back to a serif face.
                    val fm = g.getFontMetrics(g.font)
                    val lh = scene.metrics.lineHeight
                    val top = item.cy - item.lines.size * lh / 2
                    item.lines.forEachIndexed { i, line ->
                        val baseline = top + i * lh + lh / 2 + (fm.ascent - fm.descent) / 2f
                        g.drawString(line, item.cx - fm.stringWidth(line) / 2f, baseline)
                    }
                }
            }
        }
    }

    /** Light print palette, same hues as the HTML export; null = transparent. */
    private fun printColor(color: SceneColor): java.awt.Color? {
        val argb = color.custom ?: when (color.role) {
            MermaidRole.NodeFill -> 0xFFE2F1FA.toInt()
            MermaidRole.NodeStroke -> 0xFF0A84C2.toInt()
            MermaidRole.Edge -> 0xFF5B6478.toInt()
            MermaidRole.Text -> 0xFF1F2328.toInt()
            MermaidRole.LabelBackground -> 0xFFFFFFFF.toInt()
            MermaidRole.ClusterFill -> 0xFFF6F8FA.toInt()
            MermaidRole.ClusterStroke -> 0xFFA3AABB.toInt()
            MermaidRole.ClusterText -> 0xFF59636E.toInt()
        }
        if ((argb ushr 24) == 0) return null
        return java.awt.Color(argb, true)
    }
}
