package com.coach.desktop.books

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContentsMatterCorpusTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun indentingMatterKeepsIndependentRangesAndAppendix() {
        val outline = listOf("Preface" to 1, "Chapter 1" to 3, "Chapter 2" to 8, "Afterword" to 10,
            "References" to 12, "Appendix" to 14).map { (title, page) ->
            BookOutlineItem(title, 1, page, HeadingSource.PDF_OUTLINE)
        }
        val nodes = BookTocWaterfall.buildTier0Structure("book", "Field Notes", 15, outline).tocNodes
        assertEquals(listOf(2, 1, 1, 2, 1, 1), nodes.map { it.level })
        assertEquals(listOf(2, 7, 9, 11, 13, 15), nodes.map { it.endPage })
        assertEquals(TocNodeKind.APPENDIX, nodes.last().kind)
    }

    @Test fun spelledOutVolumesKeepTheirExistingChapterIds() {
        val outline = listOf("Field Notes", "Introduction", "The First Book", "The Second Book")
            .mapIndexed { index, title -> BookOutlineItem(title, 1, index + 1, HeadingSource.EPUB_TOC) }
        val nodes = BookTocWaterfall.buildTier0Structure("book", "Field Notes", 4, outline).tocNodes
        assertEquals(listOf(TocNodeKind.FRONT_MATTER, TocNodeKind.FRONT_MATTER, TocNodeKind.CHAPTER, TocNodeKind.CHAPTER),
            nodes.map { it.kind })
        assertEquals(listOf(2, 2, 1, 1), nodes.map { it.level })
        assertEquals(listOf("book:toc:2", "book:toc:3"), nodes.filter { it.kind == TocNodeKind.CHAPTER }.map { it.id })
    }

    @Test fun doubleSpacedPaperKeepsItsFiveBodySections() = verify(
        "double-spaced-shoulder-wfs", 5, listOf(3, 4, 10, 12, 13),
        "Conflict of Interest Statement", "Acknowledgements",
    )

    @Test fun plosKeepsBodyHeadingsAndReferences() = verify(
        "heavy-header-footer-plos", 11, listOf(2, 3, 3, 3, 3, 5, 5, 5, 15, 16),
        "Supporting information", "Acknowledgments", "Author Contributions",
    )

    @Test fun endnotesEditionKeepsAllTwelveBooks() = verify(
        "endnotes-epub-meditations-long", 12, listOf(3, 8, 12, 17, 24, 31, 38, 45, 52, 59, 66, 72),
        "Endnotes", "Colophon", "Uncopyright",
    )

    @Test fun twoColumnPaperKeepsBodyHeadingsAndReferences() = verify(
        "two-column-frontiers", 7, listOf(2, 2, 3, 6, 8, 9),
        "Data availability statement", "Ethics statement", "Author contributions",
        "Generative AI statement", "Publisher's note",
    )

    @Test fun numberedMeditationsKeepsAllTwelveBooksAndItsAppendix() = verify(
        "meditations", 13, listOf(10, 17, 21, 27, 36, 45, 54, 64, 74, 83, 93, 100),
        "INTRODUCTION", "NOTES", "GLOSSARY", "Paragraphs with First Lines",
    )

    private fun verify(slug: String, expectedRoots: Int, chapterPages: List<Int>, vararg matterTitles: String) {
        val root = System.getenv("COACH_MAP_PUBLIC_CORPUS")
        assumeNotNull(root)
        val file = File(root).walkTopDown().maxDepth(3).single {
            it.parentFile.name == slug && it.extension in setOf("pdf", "epub")
        }
        val library = TextbookLibrary(temp.newFolder().toPath(), streamPdfExtras = true, lazyPdfExtras = true)
        val staged = library.stageBookImportTier0(file.toPath()).book
        library.indexBookTier1(staged.id)
        val book = library.book(staged.id)
        assertContents(book, expectedRoots, chapterPages, matterTitles)
        library.reorganizeSections(staged.id)
        val reopened = TextbookLibrary(library.directory).book(staged.id)
        assertContents(reopened, expectedRoots, chapterPages, matterTitles)
        assertEquals(book.tocNodes.map { it.id }, reopened.tocNodes.map { it.id })
        println("CONTENTS $slug roots=$expectedRoots bodyChapters=${chapterPages.size}")
    }

    private fun assertContents(book: Textbook, expectedRoots: Int, chapterPages: List<Int>, matterTitles: Array<out String>) {
        val primary = book.tocNodes.filter { it.level == 1 }
        assertEquals(expectedRoots, primary.size)
        assertEquals(chapterPages, book.chapterSpans.map { it.firstPage })
        for (title in matterTitles) {
            val node = book.tocNodes.single { it.title.equals(title, ignoreCase = true) }
            assertEquals(title, 2, node.level)
            assertTrue(title, node.kind == TocNodeKind.FRONT_MATTER || node.kind == TocNodeKind.BACK_MATTER)
        }
        if (book.format == "epub") {
            assertTrue(primary.none { it.kind == TocNodeKind.FRONT_MATTER || it.kind == TocNodeKind.BACK_MATTER })
        }
        if (expectedRoots == chapterPages.size + 1) {
            assertEquals(listOf(if (book.format == "epub") "appendix" else "references"),
                primary.filter { it.kind != TocNodeKind.CHAPTER }.map { it.title.lowercase() })
        }
    }
}
