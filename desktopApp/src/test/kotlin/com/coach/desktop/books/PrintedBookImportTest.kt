package com.coach.desktop.books

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintedBookImportTest {
    @Test fun numberedChildrenInPrefaceAndAnswerKeyStayOutsideTheChapterList() {
        val outline = listOf("Preface" to 1, "1. Authors" to 2, "Chapter 1. Weather" to 1,
            "1.1 Clouds" to 2, "Chapter 2. Water" to 1, "Solutions" to 1, "Chapter 1" to 2)
            .mapIndexed { i, (title, level) -> BookOutlineItem(title, level, i + 1, HeadingSource.PDF_OUTLINE) }
        val nodes = BookTocWaterfall.buildTier0Structure("id", "Earth", 7, outline).tocNodes
        assertEquals(listOf(3, 5), nodes.filter { it.kind == TocNodeKind.CHAPTER }.map { it.startPage })
        assertEquals(TocNodeKind.FRONT_MATTER, nodes[1].kind)
        assertEquals(TocNodeKind.BACK_MATTER, nodes.last().kind)
        assertEquals(nodes[2].id, nodes[3].parentId)
    }

    @Test fun printedChapterLabelsMustBeOnBodyPages() {
        val pages = listOf(
            BookPage(1, "iv     Contents.\nCHAPTER I.\nHarbour\nCHAPTER II.\nRivers", ocr = true),
            BookPage(2, "CHAPTER I.\nHarbour\nShips arrived in winter.\nTrade continued.", ocr = true),
            BookPage(3, "Third sort\nFishing fleets sailed.\nSeveral boats remained.\nLater that spring.", ocr = true),
            BookPage(4, "CHAPTER II.\nRivers\nMany towns had ferries.\nThe boats were small.", ocr = true),
        )
        val structure = BookStructurePlanner.plan("id", "Ports", "pdf", pages)
        assertEquals(listOf(2, 4), structure.tocNodes.map { it.startPage })
        assertEquals(BookPageRole.TOC, structure.pageRoles[1])
    }

    @Test fun contentsListingMinorHeadingsCannotOverridePhysicalChapterOpenings() {
        val titles = listOf("CHAPTER I.", "Northern ports", "Eastern ports", "Inland ports", "Harbour dues", "CHAPTER II.")
        val contents = titles.mapIndexed { i, title -> "$title .... " + (i + 1) }.joinToString("\n")
        val prose = "The main channel is deep enough for a laden vessel to enter safely. ".repeat(4)
        val pages = listOf(BookPage(1, "Contents\n$contents", ocr = true)) + titles.mapIndexed { i, title ->
            BookPage(i + 2, "$title\nShips and trade\n$prose\n$prose", ocr = true)
        }
        val nodes = BookStructurePlanner.plan("id", "Ports", "pdf", pages).tocNodes
        assertEquals(listOf(2, 7), nodes.filter { it.kind == TocNodeKind.CHAPTER }.map { it.startPage })
    }

    @Test fun recurringOpeningLayoutRecoversAnIllegibleLabelBetweenChapters() {
        val labels = listOf("Printer", "Chapter I.", "Illegible", "Chapter III.", "Index")
        val pages = labels.indices.map { BookPage(it + 1, "Some text on this page.") }
        val rows = labels.mapIndexed { i, label ->
            val lines = listOf("Page header", label, "TITLE " + ('A' + i), "A paragraph begins here.")
            val heights = listOf(0.1, 0.20, 0.24, 0.27)
            i + 1 to lines.mapIndexed { j, text -> PageLineTypography(i + 1, text, text, 10.0, false, heights[j]) }
        }.toMap()
        assertEquals(listOf(2, 3, 4), PrintedChapterOpenings.detect(pages, rows).map { it.page })
    }

    @Test fun fullScanBuildsBookAndChapterBoundariesForStudy() {
        val prose = "Ships followed the coast because the inland roads were closed for the winter. ".repeat(12)
        val pages = listOf(
            "Contents.  vii\nBOOK I.\nTRADE ROUTES\nCHAPTER I.\nCOASTAL PORTS\nCHAPTER II.\nISLANDS",
            prose,
            "BOOK I.\nTRADE ROUTES\nCHAPTER I.\nCOASTAL PORTS\n$prose",
            "$prose\nCHAPTER IL.\nISLANDS\n$prose",
            "BOOK II.\nINLAND ROUTES",
            "CHAPTER I.\nRIVER PORTS\n$prose",
        ).mapIndexed { index, text -> BookPage(index + 1, text, ocr = true) }
        val structure = BookStructurePlanner.plan("id", "Routes", "pdf", pages)
        val book = Textbook("id", "Routes", "pdf", pages, structure = structure)
        val parts = book.tocNodes.filter { it.kind == TocNodeKind.PART }
        val chapters = book.tocNodes.filter { it.kind == TocNodeKind.CHAPTER }
        assertEquals(listOf(3, 5), parts.map { it.startPage })
        assertEquals(listOf(3, 4, 6), chapters.map { it.startPage })
        assertEquals(listOf("I", "II", "I"), chapters.map { it.numberLabel })
        assertEquals(listOf(parts[0].id, parts[0].id, parts[1].id), chapters.map { it.parentId })
        assertEquals(BookPageRole.FRONT_MATTER, structure.pageRole(2))
        assertEquals(chapters.map { it.id }, BookMapSkeleton.chapters(book).map { it.tocNodeId })
        assertTrue(book.lessons.isNotEmpty())
        assertTrue(book.lessons.all { it.firstPage >= 3 })
        assertTrue(chapters.all { chapter -> book.chapterSpans.any { it.tocNodeId == chapter.id && it.sectionIndices.isNotEmpty() } })
    }

    @Test fun epubBookNumbersDefineTheBodyAndNestedClausesStaySections() {
        val outline = listOf("The Voyage" to 1, "Translated by A Reader" to 1,
            "Introduction and Analysis." to 1, "The Voyage." to 1, "Persons of the Dialogue." to 1,
            "Book I." to 1, "2. Maritime Boundaries" to 2, "Book II." to 1)
            .mapIndexed { i, (title, level) -> BookOutlineItem(title, level, i + 1, HeadingSource.EPUB_TOC) }
        val pages = (1..8).map { BookPage(it, "The travellers describe the route and the factors behind each decision. ".repeat(18)) }
        val structure = BookStructurePlanner.plan("id", "The Voyage", "epub", pages, outline)
        val book = Textbook("id", "The Voyage", "epub", pages, structure = structure)
        assertEquals(listOf("Introduction and Analysis.", "Book I.", "2. Maritime Boundaries", "Book II."),
            book.tocNodes.map { it.title })
        assertEquals(listOf(TocNodeKind.FRONT_MATTER, TocNodeKind.CHAPTER, TocNodeKind.SECTION, TocNodeKind.CHAPTER),
            book.tocNodes.map { it.kind })
        assertEquals(book.tocNodes[1].id, book.tocNodes[2].parentId)
        assertEquals(6, book.bodyStart.importPage)
        assertEquals(listOf(6, 8), BookMapSkeleton.chapters(book).map { it.firstPage })
    }

    @Test fun mixedCaseScanTitleIsCleanedUsingRepeatedBookText() {
        val prose = "The distribution spread from coast to coast. ".repeat(12)
        val pages = listOf(BookPage(1, prose), BookPage(2, prose, ocr = true), BookPage(3, prose))
        val rows = (2..3).associateWith { p ->
            listOf("Running header", "CHAPTER ${if (p == 2) "I" else "II"}.",
                if (p == 2) "PATTERNS OF DistTRIBUTION" else "COASTAL ROUTES", "A paragraph begins here.")
                .zip(listOf(0.05, 0.25, 0.31, 0.36))
                .map { (line, y) -> PageLineTypography(p, line, line, 10.0, false, y) }
        }
        assertEquals(listOf("PATTERNS OF DISTRIBUTION", "COASTAL ROUTES"),
            PrintedChapterOpenings.detect(pages, rows).map { it.title })
    }

    @Test fun marginalWordsMoveTogetherWithoutChangingBodyWords() {
        val raw = List(12) { i -> "One two three four five" + when (i) {
            3 -> " Margin"
            4 -> " note"
            else -> ""
        } }
        val hocr = raw.joinToString("") { line ->
            "<span class='ocr_line'>" + line.split(" ").mapIndexed { i, word ->
                val left = 100 + i * 140
                val right = left + 120
                "<span class='ocrx_word' title='bbox $left 0 $right 20'>$word</span>"
            }.joinToString("") + "</span>"
        }
        val expected = List(12) { "One two three four five" }.joinToString("\n") + "\n\nMargin note"
        assertEquals(expected, OcrMarginalNotes.separate(raw.joinToString("\n"), hocr, 1000))
    }
}
