// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MermaidTest {

    private fun parse(source: String) = assertNotNull(parseMermaidFlowchart(source), source)

    @Test
    fun parsesChainsShapesAndDirection() {
        val graph = parse("flowchart LR\n  A[Start] --> B{Ok?} --> C((End))")
        assertEquals(MermaidDirection.LeftRight, graph.direction)
        assertEquals(listOf("A", "B", "C"), graph.nodes.map { it.id })
        assertEquals(listOf(MermaidShape.Rect, MermaidShape.Diamond, MermaidShape.Circle), graph.nodes.map { it.shape })
        assertEquals(listOf("Start", "Ok?", "End"), graph.nodes.map { it.label })
        assertEquals(listOf("A" to "B", "B" to "C"), graph.edges.map { it.from to it.to })
    }

    @Test
    fun parsesEdgeKindsAndLabels() {
        val graph = parse(
            """
            graph TD
              A -->|yes| B
              A -- no --> C
              B -.-> D
              C ==> D
              D --- E
              E --o F
              F --x G
              G <--> H
              H ~~~ I
              I ---> J
            """.trimIndent()
        )
        val e = graph.edges
        assertEquals("yes", e[0].label)
        assertEquals("no", e[1].label)
        assertEquals("C", e[1].to)
        assertEquals(MermaidLine.Dotted, e[2].line)
        assertEquals(MermaidLine.Thick, e[3].line)
        assertEquals(MermaidEnd.None, e[4].endEnd)
        assertEquals(MermaidEnd.Circle, e[5].endEnd)
        assertEquals(MermaidEnd.Cross, e[6].endEnd)
        assertEquals(MermaidEnd.Arrow, e[7].startEnd)
        assertEquals(MermaidLine.Invisible, e[8].line)
        assertEquals(2, e[9].length)
    }

    @Test
    fun ampersandFansOut() {
        val graph = parse("flowchart TD\n A & B --> C & D")
        assertEquals(4, graph.edges.size)
    }

    @Test
    fun stylesClassesAndSubgraphs() {
        val graph = parse(
            """
            flowchart TD
              classDef hot fill:#f96,stroke:#333
              subgraph S1 [Gruppo]
                A --> B:::hot
              end
              style A fill:#fff,color:#000
            """.trimIndent()
        )
        assertEquals(listOf(MermaidSubgraph("S1", "Gruppo", listOf("A", "B"))), graph.subgraphs)
        assertEquals(0xFFFF9966.toInt(), graph.nodes.first { it.id == "B" }.style.fill)
        assertEquals(0xFF000000.toInt(), graph.nodes.first { it.id == "A" }.style.color)
    }

    @Test
    fun labelsLoseQuotesAndBreakOnBr() {
        val graph = parse("flowchart TD\n A[\"Uno<br>due\"]")
        assertEquals("Uno\ndue", graph.nodes.single().label)
    }

    @Test
    fun otherDiagramTypesAreNotFlowcharts() {
        assertNull(parseMermaidFlowchart("sequenceDiagram\n Alice->>Bob: Hi"))
        assertNull(parseMermaidFlowchart(""))
        assertTrue(isMermaidLanguage("Mermaid"))
    }

    @Test
    fun layoutStacksRanksAndKeepsNodesApart() {
        val scene = mermaidScene("flowchart TD\n A --> B\n A --> C\n B --> D\n C --> D", estimatedMeasurer(MermaidMetrics()))!!
        val texts = scene.items.filterIsInstance<SceneText>().associateBy { it.lines.single() }
        assertTrue(texts.getValue("A").cy < texts.getValue("B").cy)
        assertEquals(texts.getValue("B").cy, texts.getValue("C").cy)
        assertTrue(texts.getValue("D").cy > texts.getValue("B").cy)
        assertTrue(kotlin.math.abs(texts.getValue("B").cx - texts.getValue("C").cx) > 40f)
        assertTrue(scene.items.all { item -> item !is SceneText || (item.cx in 0f..scene.width && item.cy in 0f..scene.height) })
    }

    @Test
    fun cyclesAndSelfLoopsDoNotBreakTheLayout() {
        assertNotNull(mermaidScene("flowchart LR\n A --> B --> C --> A\n C --> C", estimatedMeasurer(MermaidMetrics())))
    }

    @Test
    fun htmlExportEmbedsSvgAndKeepsUnsupportedAsCode() {
        val md = "```mermaid\nflowchart TD\n A --> B\n```\n\n```mermaid\npie\n \"a\": 1\n```"
        val web = buildHtmlExport(md, "Doc", null).html
        assertTrue("<figure class=\"mermaid\"><svg" in web)
        assertTrue("class=\"language-mermaid\"" in web)
        val print = buildHtmlExport(md, "Doc", null, ExportMedium.Print).html
        assertTrue("data-mermaid=\"flowchart TD&#10; A --&gt; B\"" in print)
    }
}
