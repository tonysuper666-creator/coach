package com.coach.server

import com.coach.store.SourcePage
import kotlin.test.Test
import kotlin.test.assertEquals

class Ton2015ReadingFixesTest {
    private fun chapter(first: Int, last: Int) = BookMapV2ChapterInput("c", 1, "t", first, last, emptyList())

    @Test fun mapPointsFollowThePagesAChapterCovers() {
        
        assertEquals(1, bookMapChapterPointCap(chapter(3, 3), false))
        assertEquals(3, bookMapChapterPointCap(chapter(5, 7), false))
        assertEquals(7, bookMapChapterPointCap(chapter(5, 15), false))
        assertEquals(10, bookMapChapterPointCap(chapter(1, 1), true))
    }

    @Test fun thePageHoldingTheSelectionIsListedFirst() {
        val pages = listOf(
            SourcePage("d", 11, "Tides were logged hourly along the northern pier.", 0.9),
            SourcePage("d", 12, "Harbour clerks copied each reading into a ledger.", 0.5),
            SourcePage("d", 13, "A storm closed the harbour for two days.", 0.7),
        )
        val ordered = SourcePack(pages).selectionFirst("copied each reading into a ledger")
        assertEquals(listOf(12, 11, 13), ordered.pages.map { it.pdfPage })
        assertEquals(pages.map { it.pdfPage }, SourcePack(pages).selectionFirst("absent phrase").pages.map { it.pdfPage })
    }
}
