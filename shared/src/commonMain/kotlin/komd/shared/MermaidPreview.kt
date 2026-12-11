// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Mermaid flowcharts in the preview: the scene is laid out with Compose's own text measurement (in dp)
 * and drawn on a Canvas, scaled down when wider than the preview column. A block that is not a
 * supported flowchart falls back to the ordinary code block.
 */

@Composable
internal fun MermaidBlock(code: String, base: Int, fallback: @Composable () -> Unit) {
    val colors = KomdTheme.colors
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val metrics = MermaidMetrics()
    val style = remember(density) { TextStyle(fontSize = metrics.fontSize.sp, lineHeight = metrics.lineHeight.sp) }
    val scene = remember(code, density) {
        mermaidScene(code, { line -> with(density) { measurer.measure(line, style, softWrap = false).size.width.toDp().value } }, metrics)
    }
    if (scene == null) {
        fallback()
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 18.dp)) {
        // Fit to the column, but not below 70%: wider diagrams scroll sideways instead of becoming unreadable.
        val scale = (maxWidth.value / scene.width).coerceIn(MIN_SCALE, 1f)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
          Box(Modifier.horizontalScroll(rememberScrollState())) {
            Canvas(
                Modifier.size((scene.width * scale).dp, (scene.height * scale).dp)
                    .semantics { contentDescription = code.lineSequence().firstOrNull().orEmpty() }
            ) {
                scale(scale * density.density, pivot = Offset.Zero) {
                    drawScene(scene, colors, measurer, style)
                }
            }
          }
        }
    }
}

private const val MIN_SCALE = 0.7f

private fun DrawScope.drawScene(scene: MermaidScene, colors: KomdColors, measurer: androidx.compose.ui.text.TextMeasurer, style: TextStyle) {
    fun color(c: SceneColor): Color = c.custom?.let { Color(it) } ?: when (c.role) {
        MermaidRole.NodeFill -> colors.accentSoft
        MermaidRole.NodeStroke -> colors.accent
        MermaidRole.Edge -> colors.secondary
        MermaidRole.Text -> colors.foreground
        MermaidRole.LabelBackground -> colors.background
        MermaidRole.ClusterFill -> colors.codeBackground
        MermaidRole.ClusterStroke -> colors.faint
        MermaidRole.ClusterText -> colors.secondary
    }
    // Units: scene px = dp, and the canvas is pre-scaled by density, so 1 unit here = 1 dp.
    scene.items.forEach { item ->
        when (item) {
            is ScenePath -> {
                val path = Path().apply {
                    item.commands.forEach { c ->
                        when (c) {
                            is PathCmd.MoveTo -> moveTo(c.x, c.y)
                            is PathCmd.LineTo -> lineTo(c.x, c.y)
                            is PathCmd.CubicTo -> cubicTo(c.x1, c.y1, c.x2, c.y2, c.x, c.y)
                            PathCmd.Close -> close()
                        }
                    }
                }
                item.fill?.let { drawPath(path, color(it)) }
                if (item.stroke != null && item.strokeWidth > 0f) {
                    val effect = when (item.dash) {
                        Dash.Dashed -> PathEffect.dashPathEffect(floatArrayOf(5f, 4f))
                        Dash.Dotted -> PathEffect.dashPathEffect(floatArrayOf(2f, 3f))
                        Dash.None -> null
                    }
                    drawPath(path, color(item.stroke), style = Stroke(item.strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = effect))
                }
            }
            is SceneText -> {
                val lh = scene.metrics.lineHeight
                val top = item.cy - item.lines.size * lh / 2
                val textStyle = style.copy(color = color(item.color), fontWeight = if (item.bold) FontWeight.SemiBold else null)
                item.lines.forEachIndexed { i, line ->
                    // Measured in px at the real density; the canvas is scaled by density, so divide back.
                    val layout = measurer.measure(line, textStyle, softWrap = false)
                    val w = layout.size.width / density
                    val h = layout.size.height / density
                    scale(1f / density, pivot = Offset.Zero) {
                        drawText(layout, topLeft = Offset((item.cx - w / 2) * density, (top + i * lh + (lh - h) / 2) * density))
                    }
                }
            }
        }
    }
}
