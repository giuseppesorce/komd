// SPDX-FileCopyrightText: 2026 Giuseppe Sorce
// SPDX-License-Identifier: GPL-3.0-only

package komd.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ImageEditTest {
    private fun blockSpan(markdown: String): ImageSpan =
        parseMarkdown(markdown).filterIsInstance<MdBlock.Image>().single().span!!

    private fun inlineSpan(markdown: String): ImageSpan =
        (parseMarkdown(markdown).single() as MdBlock.Paragraph).inlines.filterIsInstance<MdInline.Image>().single().span!!

    @Test
    fun parserStoresSpanOfBlockImage() {
        val md = "# T\n\n  ![alt](a.png)  \n\ntext"
        val span = blockSpan(md)
        assertEquals("![alt](a.png)", md.substring(span.start, span.end))
    }

    @Test
    fun removeBlockImageCollapsesBlankLines() {
        val md = "Intro\n\n![alt](a.png)\n\nOutro\n"
        assertEquals("Intro\n\nOutro\n", removeImageAt(md, blockSpan(md)))
    }

    @Test
    fun removeHtmlImageAtStartAndEnd() {
        val first = "<img src=\"a.png\" alt=\"a\" style=\"display:block;max-width:100%;margin-left:0;margin-right:auto;\" />\n\nText"
        assertEquals("Text", removeImageAt(first, blockSpan(first)))
        val last = "Text\n\n![a](a.png)\n"
        assertEquals("Text\n", removeImageAt(last, blockSpan(last)))
    }

    @Test
    fun removeInlineImageKeepsSurroundingText() {
        val md = "before ![i](x.png) after"
        assertEquals("before  after", removeImageAt(md, inlineSpan(md)))
    }

    @Test
    fun removeKeepsCrLfLineEndings() {
        val md = "A\r\n\r\n![a](a.png)\r\n\r\nB\r\n"
        assertEquals("A\r\n\r\nB\r\n", removeImageAt(md, blockSpan(md)))
    }

    @Test
    fun staleSpanIsRejected() {
        val md = "Intro\n\n![alt](a.png)\n"
        val span = blockSpan(md)
        assertNull(removeImageAt("Something else entirely here", span))
        assertNull(resizeImageAt("Something else entirely here", span, 50))
    }

    @Test
    fun resizeMarkdownImageBecomesHtmlWithPercent() {
        val md = "Intro\n\n![alt](a.png)\n"
        val resized = resizeImageAt(md, blockSpan(md), 50)!!
        val image = parseMarkdown(resized).filterIsInstance<MdBlock.Image>().single().image
        assertEquals(PreviewImage("alt", "a.png", ImageAlignment.Left, null, 50), image)
    }

    @Test
    fun resizeKeepsAlignmentAndCanReturnToNaturalSize() {
        val md = alignedImageHtml("logo", "img/logo.png", ImageAlignment.Center)
        val zoomed = resizeImageAt(md, blockSpan(md), 75)!!
        assertEquals(PreviewImage("logo", "img/logo.png", ImageAlignment.Center, null, 75), parsePreviewImage(zoomed))
        val natural = resizeImageAt(zoomed, blockSpan(zoomed), null)!!
        assertEquals(PreviewImage("logo", "img/logo.png", ImageAlignment.Center), parsePreviewImage(natural))
    }

    @Test
    fun naturalSizeLeavesPlainMarkdownUntouched() {
        val md = "![a](a.png)"
        assertEquals(md, resizeImageAt(md, blockSpan(md), null))
    }

    @Test
    fun maxWidthIsNotReadAsPercentWidth() {
        assertNull(parsePreviewImage(alignedImageHtml("a", "a.png", ImageAlignment.Left))!!.widthPercent)
    }

    @Test
    fun htmlExportWritesPercentWidth() {
        val html = buildHtmlExport(imageHtml("a", "https://x.test/a.png", ImageAlignment.Left, 25), "Doc", null).html
        kotlin.test.assertTrue("style=\"width:25%\"" in html, html)
    }
}
