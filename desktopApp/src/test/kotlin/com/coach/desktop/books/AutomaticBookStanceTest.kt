package com.coach.desktop.books

import com.coach.protocol.BookStance
import com.coach.protocol.BookStanceGuard
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class AutomaticBookStanceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun cachedPagePreservesLayersAndOnlyMatchesTheSameStanceAndFictionBoundary() {
        val root = folder.root.toPath()
        val library = TextbookLibrary(root.resolve("library"))
        val book = library.importBook(Files.writeString(root.resolve("story.md"), "# Opening\n\nThe room was quiet."))
        val request = ExplainStanceRequest(BookStance.ORIGINAL, setOf(BookStanceGuard.FICTION), 1, 3)
        val key = pageStanceCacheKey("page-explain:1", request)
        val answer = StanceAnswer(BookStance.ORIGINAL, emptyList(), noBookNotice = "这一页没有提到。")
        library.saveSectionGuide(book.id, key, CachedSectionGuide(emptyList(), "", emptyList(), "", stanceAnswer = answer))
        val saved = requireNotNull(library.sectionGuide(book.id, key))
        assertEquals(answer, SectionGuide.fromCached(saved).explanation.stanceAnswer)
        assertNotEquals(key, pageStanceCacheKey("page-explain:1", request.copy(stance = BookStance.LIFE)))
        assertNotEquals(key, pageStanceCacheKey("page-explain:1", request.copy(readThroughPage = 2)))
        assertNotEquals(key, pageStanceCacheKey("page-explain:1", request.copy(guards = emptySet())))
        assertEquals("page-explain:1", pageStanceCacheKey("page-explain:1", null))
    }

    @Test
    fun readerChoiceSurvivesRestartDraftWritesAndAnotherEditionButNotAnUnrelatedNamesake() {
        val root = folder.root.toPath()
        val directory = root.resolve("library")
        val library = TextbookLibrary(directory)
        val source = root.resolve("orchard.txt")
        val body = (1..180).joinToString("\n") { "Tree $it grows in plot ${it * 3} beside plot ${it * 7}." }
        val book = library.importBook(Files.writeString(source, body))
        fun resolve(lib: TextbookLibrary, book: Textbook) = BookStanceSources.forLibrary(lib).resolve(book) as BookStanceResolution.Determined
        assertEquals(BookStance.ORIGINAL, resolve(library, book).defaultStance)
        assertEquals("auto", resolve(library, book).source)
        Files.writeString(directory.resolve(ForcedFileBookStanceSource.FILE_NAME),
            """{"${book.id}":{"defaultStance":"original","guards":["fiction"]}}""")
        assertEquals("forced", resolve(library, book).source)
        BookStanceLocks.write(library, book, BookStance.KNOWLEDGE)
        val chapter = book.chapterSpans.firstOrNull()?.tocNodeId ?: book.lessons.first().id
        library.saveChapterPracticeDraft(book.id, chapter, 1, ChapterPracticeDraft(openAnswerDraft = "continued"))
        val reopened = TextbookLibrary(directory)
        val locked = resolve(reopened, reopened.book(book.id))
        assertEquals("locked", locked.source)
        assertEquals(BookStance.KNOWLEDGE, locked.defaultStance)
        assertEquals(setOf(BookStanceGuard.FICTION), locked.guards)
        assertEquals("continued", reopened.loadChapterPracticeDraft(book.id, chapter)?.openAnswerDraft)
        val edition = reopened.importBook(Files.writeString(source, "Revised edition\n\n" + body))
        assertNotEquals(book.id, edition.id)
        assertEquals(BookStance.KNOWLEDGE, resolve(reopened, edition).defaultStance)
        val other = reopened.importBook(Files.writeString(source, "Unrelated proceedings from a municipal election."))
        assertEquals("auto", resolve(reopened, other).source)
        BookStanceLocks.write(reopened, edition, null)
        assertEquals("forced", resolve(reopened, book).source)
        assertEquals("auto", resolve(reopened, edition).source)
    }

    @Test
    fun sparseEditionNeedsBothTheTitleAndMatchingChapterHeadings() {
        val root = folder.root.toPath()
        val lib = TextbookLibrary(root.resolve("library"))
        val headers = listOf("Rotating reference frames", "Light and interference", "Momentum in fluids",
            "Stress in elastic solids", "Entropy of gases", "Atomic configurations")
        val outline = BookStructure(pageRoles = emptyMap(), sections = emptyList(), source = HeadingSource.PDF_OUTLINE.name,
            tocNodes = headers.mapIndexed { i, title ->
                BookTocNode("node-$i", null, i, 1, TocNodeKind.CHAPTER, null, title, i + 1, i + 1,
                    source = HeadingSource.PDF_OUTLINE)
            })
        val first = lib.importBook(Files.writeString(root.resolve("one.txt"), "First cover")).copy(
            title = "Mechanics 2e", structure = outline)
        BookStanceLocks.write(lib, first, BookStance.LIFE)
        val second = first.copy(id = "other", title = "Mechanics 3e", pages = listOf(BookPage(1, "Revised cover")))
        assertEquals(BookStance.LIFE, BookStanceLocks.read(lib, second))
        assertEquals(null, BookStanceLocks.read(lib, second.copy(title = "Another work")))
        assertEquals(null, BookStanceLocks.read(lib, second.copy(structure = null)))
    }

    @Test
    fun changingTheDefaultRetainsTheAutomaticGuards() {
        val dir = folder.root.toPath()
        val lib = TextbookLibrary(dir.resolve("library"))
        val book = lib.importBook(Files.writeString(dir.resolve("卦爻.txt"), "初九。九五。六二。"))
        BookStanceLocks.write(lib, book, BookStance.CLASSIC)
        val answer = BookStanceSources.forLibrary(lib).resolve(book) as BookStanceResolution.Determined
        assertEquals(BookStance.CLASSIC, answer.defaultStance)
        assertEquals(setOf(BookStanceGuard.ESOTERIC), answer.guards)
    }
}
