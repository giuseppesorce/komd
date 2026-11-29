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
        assertEquals("<p><a href=\"/my uri\">t</a></p>", body("[t](</my uri> \"titolo\")"))
    }

    @Test
    fun imageTitleIsNotPartOfTheSource() {
        assertEquals("https://a.it/i.png", parsePreviewImage("![alt](https://a.it/i.png \"titolo\")")?.source)
        assertEquals(
            "<p>x <img src=\"https://a.it/i.png\" alt=\"alt\"></p>",
            body("x ![alt](https://a.it/i.png \"titolo\")"),
        )
    }
}
