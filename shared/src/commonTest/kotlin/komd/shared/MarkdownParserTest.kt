// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class MarkdownParserTest {
    private fun body(markdown: String): String =
        buildHtmlExport(markdown, "t", null).html.substringAfter("<main>").substringBefore("</main>").trim()

    @Test
    fun twoTrailingSpacesMakeAHardLineBreak() {
        assertEquals("<p>uno<br>\ndue</p>", body("uno  \ndue"))
        assertEquals("<p>uno<br>\ndue</p>", body("uno     \n   due"))
    }

    @Test
    fun hardLineBreakInsideListItem() {
        assertEquals("<ul>\n<li>uno<br>\ndue</li>\n</ul>", body("- uno  \n  due"))
    }

    @Test
    fun singleTrailingSpaceIsASoftBreak() {
        assertEquals("<p>uno due</p>", body("uno \ndue"))
    }

    @Test
    fun linkTitleIsNotPartOfTheUrl() {
        assertEquals("<p><a href=\"https://a.it/x\">t</a></p>", body("[t](https://a.it/x \"titolo\")"))
        assertEquals("<p><a href=\"/x\">t</a></p>", body("[t](/x 'titolo')"))
        assertEquals("<p><a href=\"/x\">t</a></p>", body("[t](/x (titolo))"))
        assertEquals("<p><a href=\"/my%20uri\">t</a></p>", body("[t](</my uri> \"titolo\")"))
    }

    @Test
    fun imageTitleIsNotPartOfTheSource() {
        assertEquals("https://a.it/i.png", parsePreviewImage("![alt](https://a.it/i.png \"titolo\")")?.source)
        assertEquals(
            "<p>x <img src=\"https://a.it/i.png\" alt=\"alt\"></p>",
            body("x ![alt](https://a.it/i.png \"titolo\")"),
        )
    }

    @Test
    fun nestedListsAndMultiBlockItems() {
        assertEquals(
            "<ul>\n<li>a\n<ul>\n<li>b\n<ol>\n<li>c</li>\n</ol>\n</li>\n</ul>\n</li>\n<li>d</li>\n</ul>",
            body("- a\n  - b\n    1. c\n- d"),
        )
        assertEquals(
            "<ul>\n<li>a\n<p>secondo</p>\n<pre><code class=\"language-kotlin\">val x = 1</code></pre>\n</li>\n</ul>",
            body("- a\n\n  secondo\n\n  ```kotlin\n  val x = 1\n  ```"),
        )
    }

    @Test
    fun nestedTaskItemsKeepTheirSourceLine() {
        val list = parseMarkdown("intro\n\n- [ ] a\n  - [x] b\n1. [ ] c").filterIsInstance<MdBlock.Bullets>().single()
        assertEquals(2, list.items.single().line)
        val nested = list.items.single().blocks.single() as MdBlock.Bullets
        assertEquals(3, nested.items.single().line)
        assertEquals(true, nested.items.single().checked)
        assertEquals("intro\n\n- [ ] a\n  - [x] b\n1. [x] c", toggleTaskAt("intro\n\n- [ ] a\n  - [x] b\n1. [ ] c", 4))
    }

    @Test
    fun commonMarkBlocks() {
        assertEquals("<h1>Titolo</h1>\n<h2>Sotto</h2>", body("Titolo\n===\n\nSotto\n---"))
        assertEquals("<pre><code>codice\n  rientrato</code></pre>", body("    codice\n      rientrato"))
        assertEquals("<pre><code>```\ndentro\n```</code></pre>", body("````\n```\ndentro\n```\n````"))
        assertEquals("<ol start=\"2\">\n<li>a</li>\n<li>b</li>\n</ol>", body("2) a\n3) b"))
        assertEquals("<blockquote>\n<p>uno pigro</p>\n</blockquote>", body("> uno\npigro"))
    }

    @Test
    fun referencesAndAutolinks() {
        assertEquals("<p><a href=\"https://a.it\">r</a> e <a href=\"https://a.it\">id</a></p>", body("[r][id] e [id]\n\n[id]: https://a.it \"T\""))
        assertEquals("<p><img src=\"https://a.it/i.png\" alt=\"x\"> y</p>", body("![x][i] y\n\n[i]: https://a.it/i.png"))
        assertEquals(
            "<p><a href=\"https://a.it\">https://a.it</a> <a href=\"mailto:a@b.it\">a@b.it</a> <a href=\"http://www.c.it\">www.c.it</a></p>",
            body("<https://a.it> <a@b.it> www.c.it"),
        )
    }

    @Test
    fun entitiesEscapesAndCodeSpans() {
        assertEquals("<p>© € © * #</p>", body("&copy; &euro; &#xA9; \\* \\#"))
        assertEquals("<p><code>a ` b</code></p>", body("`` a ` b ``"))
        assertEquals("<p><em><strong>tutto</strong></em></p>", body("***tutto***"))
    }

    @Test
    fun inlineHtmlStaysInterpreted() {
        assertEquals("<p><span style=\"color:#ff0000\">rosso</span> x</p>", body("<span style=\"color:red\">rosso</span> <foo>x</foo>"))
        assertEquals("<p>testo</p>", body("<!-- nota -->\ntesto"))
        assertEquals("<p><strong>centrato</strong></p>", body("<div align=\"center\">\n\n**centrato**\n\n</div>"))
    }

    @Test
    fun footnotesStayLiteral() {
        assertEquals("<p>Testo[^1]</p>\n<p>[^1]: nota</p>", body("Testo[^1]\n\n[^1]: nota"))
    }

    @Test
    fun dollarAmountsAreNotMath() {
        assertEquals("<p>Costa $5 e poi $10</p>", body("Costa $5 e poi $10"))
    }

    @Test
    fun exportPercentEncodesUrls() {
        assertEquals("<p><a href=\"/my%20uri\">t</a></p>", body("[t](</my uri>)"))
        assertEquals("<p><a href=\"foo%20b%C3%A4\">t</a></p>", body("[t](foo%20b&auml;)"))
        assertEquals("<p><a href=\"foo%5Cbar\">t</a></p>", body("[t](foo\\bar)"))
        assertEquals("<p><a href=\"https://a.it/?q=1&amp;b=%C3%A8#x\">t</a></p>", body("[t](https://a.it/?q=1&b=è#x)"))
        assertEquals("https://a.it/x%20y", encodeUrl("https://a.it/x%20y"))
        assertEquals("https://a.it/100%25", encodeUrl("https://a.it/100%"))
    }

    @Test
    fun entityWhitespaceIsLiteral() {
        assertEquals("<p>foo bar</p>", body("foo&#10;bar"))
        assertEquals("<p>\tfoo</p>", body("&#9;foo"))
    }

    @Test
    fun newlinesInUnresolvedLinkTextAreSoftBreaks() {
        assertEquals("<p>[ ]</p>\n<p>[ ]: /uri</p>", body("[\n ]\n\n[\n ]: /uri"))
    }
}
