package com.coach.desktop.books

import org.junit.Assert.assertEquals
import org.junit.Test

class PaperNavigationTest {
    @Test fun aTitleBookmarkYieldsToPrintedSectionsButSurvivesWhenThereIsNoOtherEvidence() {
        val outline = listOf(BookOutlineItem("A short report", 1, 1, HeadingSource.PDF_OUTLINE))
        val body = "A complete paragraph about the measurements taken during the survey. ".repeat(8)
        val pages = listOf(
            BookPage(1, "Abstract\n$body\n1 Introduction\n$body"),
            BookPage(2, "2 Findings\n$body\n2.1 Follow-up\n$body"),
        )
        fun line(page: Int, text: String) = PageLineTypography(page, text, text, 12.0, true, 0.4)
        val typography = mapOf(1 to listOf(line(1, "1 Introduction")),
            2 to listOf(line(2, "2 Findings"), line(2, "2.1 Follow-up")))
        val nodes = BookStructurePlanner.plan("a", "A short report", "pdf", pages, outline, typography).tocNodes
        assertEquals(listOf("1 Introduction", "2 Findings", "2.1 Follow-up"), nodes.map { it.title })
        assertEquals(nodes[1].id, nodes[2].parentId)
        val unsectioned = listOf(BookPage(1, body), BookPage(2, body))
        val preserved = BookStructurePlanner.plan("a", "A short report", "pdf", unsectioned, outline).tocNodes
        assertEquals(outline.single().title, preserved.single().title)
    }

    @Test fun romanSectionNumbersExcludeNestedArabicStepsAndRetainTheAppendixInTheMap() {
        val headings = listOf("I. INTRODUCTION", "II. METHOD", "1. Prepare Samples", "III. FINDINGS", "APPENDIX")
        val body = "A paragraph describing the observations in enough detail to describe each stage. ".repeat(8)
        val pages = headings.mapIndexed { index, title ->
            BookPage(index + 1, (if (index == 0) "Abstract\n$body\n" else "") + "$title\n$body")
        }
        val lines = headings.mapIndexed { index, title ->
            index + 1 to listOf(PageLineTypography(index + 1, title, title, 10.0, false, 0.2))
        }.toMap()
        val structure = BookStructurePlanner.plan("b", "Report", "pdf", pages, typographyLines = lines)
        val book = Textbook("b", "Report", "pdf", pages, structure = structure)
        val expected = listOf(headings[0], headings[1], headings[3], headings[4])
        assertEquals(expected, structure.tocNodes.map { it.title })
        assertEquals(expected, BookMapSkeleton.chapters(book).map { it.title })
        assertEquals(TocNodeKind.APPENDIX, structure.tocNodes.last().kind)
    }
}
