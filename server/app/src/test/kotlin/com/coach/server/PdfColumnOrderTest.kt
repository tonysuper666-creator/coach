package com.coach.server

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PdfColumnOrderTest {
    private fun twoColumnPage(doc: PDDocument, wideTitle: Boolean) {
        val page = PDPage().also(doc::addPage)
        val font = PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN)
        PDPageContentStream(doc, page).use { out ->
            fun line(x: Float, y: Float, text: String) {
                out.beginText(); out.setFont(font, 10f); out.newLineAtOffset(x, y); out.showText(text); out.endText()
            }
            var top = 740f
            if (wideTitle) {
                line(60f, top, "A wide heading that runs across the whole width of this synthetic test page body text")
                top -= 30f
            }
            for (i in 1..14) {
                line(60f, top - i * 14f, "Left column sentence number $i about tidal measurement")
                line(330f, top - i * 14f, "Right column sentence number $i about harbour records")
            }
        }
    }

    private fun text(doc: PDDocument, pageNo: Int): String = ColumnOrderStripper().apply {
        sortByPosition = true; startPage = pageNo; endPage = pageNo
    }.getText(doc)

    @Test fun leftColumnIsReadThroughBeforeTheRightColumn() {
        PDDocument().use { doc ->
            twoColumnPage(doc, wideTitle = false)
            val t = text(doc, 1)
            assertTrue(t.indexOf("Left column sentence number 14") in 0 until t.indexOf("Right column sentence number 1 "), t)
        }
    }

    @Test fun aWideHeadingStaysAboveBothColumns() {
        PDDocument().use { doc ->
            twoColumnPage(doc, wideTitle = true)
            val t = text(doc, 1)
            assertTrue(t.indexOf("A wide heading") < t.indexOf("Left column sentence number 1 "))
            assertTrue(t.indexOf("Left column sentence number 14") < t.indexOf("Right column sentence number 1 "), t)
        }
    }

    @Test fun aSingleColumnPageIsUntouched() {
        PDDocument().use { doc ->
            val page = PDPage().also(doc::addPage)
            val font = PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN)
            PDPageContentStream(doc, page).use { out ->
                for (i in 1..30) {
                    out.beginText(); out.setFont(font, 10f); out.newLineAtOffset(60f, 760f - i * 14f)
                    out.showText("Plain paragraph line $i that spans the full measure of the page text block"); out.endText()
                }
            }
            val plain = org.apache.pdfbox.text.PDFTextStripper().apply { sortByPosition = true }.getText(doc)
            assertEquals(plain, text(doc, 1))
        }
    }
}
