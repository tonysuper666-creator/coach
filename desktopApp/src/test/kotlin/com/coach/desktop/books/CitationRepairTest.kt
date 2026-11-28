package com.coach.desktop.books

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class CitationRepairTest {
    @Test fun canonicalQuoteUsesRawPagePunctuationAndOffsets() {
        val raw = "前句。𠮷記：連夜，渡河；天明。末句。"
        val hit = SentenceCitationGate.verifyOrSnapAnchor("連夜,渡河;天明", raw)
        assertTrue(hit.verified)
        assertEquals("連夜，渡河；天明", hit.canonicalAnchor)
        assertEquals(hit.canonicalAnchor, raw.substring(hit.startUtf16, hit.endUtf16))
    }

    @Test fun namedVolumesKeepLateEvidenceAndRespectTheReadWindow() {
        val chapters = listOf(
            BookChapterSpan("a", "合傳 東紀", 1, 2, emptyList()),
            BookChapterSpan("b", "合傳 西紀", 2, 3, emptyList(), 12),
            BookChapterSpan("c", "合傳 南紀", 4, 4, emptyList()),
        )
        val pages = mapOf(1 to "別句。".repeat(2200) + "渡河交書。", 2 to "甲".repeat(12) + "渡河歸來。")
        val hits = CollectionQaRetriever.namedChapterExcerpts(chapters, "東紀與西紀如何記述渡河？", listOf("渡河")) { pages[it] }
        assertEquals(listOf(1, 2), hits.map { it.page })
        for (hit in hits) {
            assertTrue("渡河" in hit.text)
            assertTrue(hit.start > 0)
            assertTrue(pages.getValue(hit.page).startsWith(hit.text, hit.start))
        }
    }

    @Test fun flatExplanationClickResolvesOnlyTheVerifiedSentence() {
        val target = "The lantern glows."
        val raw = "Other evidence. ".repeat(150) + target
        val block = SourceBlock("book:p25:80", 25, 80, 80 + raw.length, false, raw)
        val body = Json.parseToJsonElement("""{"text":"解释【S1】","sources":[{"anchor":"S1","docId":"book:p25:80","pdfPage":25,"quote":"The lantern glows."}]}""").jsonObject
        val result = assertIs<ExplainResult.Done>(ExplainWire.parse(body, listOf(block)))
        val span = assertNotNull(result.explanation.citations.single().sourceIn(listOf(block)))
        assertEquals(target, span.text)
        assertEquals(block.start + raw.indexOf(target), span.start)
        assertEquals(block.end, span.end)
        assertNull(result.explanation.citations.single().sourceIn(listOf(block.copy(text = "changed"))))
    }
}
