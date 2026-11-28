package com.coach.desktop.books

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.coach.ui.CoachTheme
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.test.*

class BookNavigationTest {
    @Test
    fun navigationUsesTypedTocFragmentAndBodyLandmark() = withTempBook { epub, library ->
        writeEpub(epub, """
            <nav epub:type="page-list"><ol><li><a href="../body.xhtml#second">Page 2</a></li></ol></nav>
            <nav epub:type="toc"><ol>
                <li><a href="../body.xhtml#first">Chapter I</a></li>
                <li><a href="../body.xhtml#second">Chapter II</a></li>
            </ol></nav>
            <nav epub:type="landmarks"><ol>
                <li><a epub:type="bodymatter" href="../body.xhtml#first">Start</a></li>
            </ol></nav>
        """.trimIndent())
        val book = library.importBook(epub)
        val nodes = book.tocNodes
        assertEquals(listOf("Chapter I", "Chapter II"), nodes.map { it.title })
        assertEquals(listOf(2, 2), nodes.map { it.startPage })
        assertTrue(nodes[1].startOffset > nodes[0].startOffset)
        assertEquals(BookPageAnchor(2, nodes[0].startOffset), book.bodyStart)
        for (node in nodes) {
            val title = BookChapterResolver.chapterForPage(book, node.startPage, node.startOffset)?.title
            assertEquals(node.title, title)
        }
        library.saveBodyStart(book.id, 1)
        val reopened = TextbookLibrary(library.directory).book(book.id)
        assertEquals(1, reopened.correctedBodyPage)
        assertEquals(BookPageAnchor(1), reopened.bodyStart)
        assertEquals(nodes, reopened.tocNodes)
        library.saveBodyStart(book.id, null)
        assertEquals(book.bodyStart, library.book(book.id).bodyStart)
    }

    @Test
    fun ncxDestinationsUseMemberPathsAndGuide() = withTempBook { epub, library ->
        writeEpub(epub, nav = null)
        val book = library.importBook(epub)
        val node = book.tocNodes.single()
        assertEquals("NCX chapter", node.title)
        assertEquals(2, node.startPage)
        assertTrue(node.startOffset > 0)
        assertEquals(BookPageAnchor(2, node.startOffset), book.bodyStart)
    }

    @Test
    fun singlePdfBookmarkWinsOverPrintedAndInferredHeadings() {
        val pages = listOf(BookPage(1, "Copyright. All rights reserved.")) +
            (2..5).map { BookPage(it, "Chapter $it\n\n" + "A normal paragraph describing the subject. ".repeat(30)) }
        val outline = listOf(BookOutlineItem("Main text", 1, 2, HeadingSource.PDF_OUTLINE))
        val structure = BookStructurePlanner.plan("pdf", "Book", "pdf", pages, outline)
        val book = Textbook("pdf", "Book", "pdf", pages, structure = structure)
        assertEquals(HeadingSource.PDF_OUTLINE.name, structure.source)
        assertEquals(listOf("Main text"), book.tocNodes.map { it.title })
        assertEquals(2, book.bodyStart.importPage)
        assertNull(BookChapterResolver.chapterForPage(book, 1))
        assertEquals("第 3 / 5 页 · 本章还剩 2 页", BookBoundaries.pageStatus(3, 5, BookChapterResolver.chapterForPage(book, 3)))
        assertEquals("第 5 / 5 页 · 本章完", BookBoundaries.pageStatus(5, 5, BookChapterResolver.chapterForPage(book, 5)))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tocShowsOriginalChaptersAndOnlyDwellEvidenceLightsDot() = withTempBook { epub, library ->
        writeEpub(epub, """
            <nav epub:type="toc"><ol>
                <li><a href="../body.xhtml#first">Chapter I</a></li>
                <li><a href="../body.xhtml#second">Chapter II</a></li>
            </ol></nav>
        """.trimIndent())
        val book = library.importBook(epub)
        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(420f, 520f), density = Density(1f)) {
                setContent {
                    CoachTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                            ImmersiveTocDrawer(
                                visible = true, availableWidth = 420.dp, book = book,
                                currentPage = book.readingPage, currentAnchor = book.bodyStart,
                                currentChapterId = book.tocNodes[0].id, bodyStart = book.bodyStart,
                                bodyStartCorrected = false, bookmarks = emptyList(), busy = false,
                                onJumpPage = {}, onJumpToc = {}, onToggleBookmark = {},
                                onSaveBodyStart = {}, onReorganizeSections = null, onClose = {},
                                readChapterIds = setOf(book.tocNodes[1].id),
                            )
                        }
                    }
                }
                onNodeWithText("共 2 章，正文从第 2 页开始").assertExists()
                onNodeWithTag("toc-read-dot-0", useUnmergedTree = true)
                    .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "未读"))
                onNodeWithTag("toc-read-dot-1", useUnmergedTree = true)
                    .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已读"))
                onNodeWithText("标为已读").assertDoesNotExist()
                val directory = System.getenv("COACH_TON1821_EVIDENCE")?.let(Path::of)
                if (directory != null) {
                    Files.createDirectories(directory)
                    val theme = if (dark) "dark" else "light"
                    ImageIO.write(onNodeWithTag("immersive-toc-drawer").captureToImage().toAwtImage(), "png",
                        directory.resolve("toc-$theme.png").toFile())
                }
                onNodeWithTag("toc-edit-structure").performClick()
                onNodeWithTag("toc-body-start-field").assertExists()
            }
        }
    }

    @Test fun splitInsideOneEpubPagePersistsItsParagraphAnchor() = withTempBook { epub, library ->
        writeEpub(epub, """<nav epub:type="toc"><ol><li><a href="../body.xhtml#first">Chapter I</a></li></ol></nav>""")
        val book = library.importBook(epub)
        val chapter = book.tocNodes.single()
        val block = book.sourceBlocks().last { it.page == chapter.startPage && !it.heading }
        library.editStructure(book, StructureEdit.Split(chapter.id, block.page, "New chapter", block.start))
        val reopened = TextbookLibrary(library.directory).book(book.id)
        val added = reopened.tocNodes.last()
        assertEquals(block.start, added.startOffset)
        assertEquals(chapter.id, BookChapterResolver.chapterForPage(reopened, block.page, block.start - 1)?.tocNodeId)
        assertEquals(added.id, BookChapterResolver.chapterForPage(reopened, block.page, block.start)?.tocNodeId)
        assertEquals(block.id, reopened.lessons.last().blocks.first().id)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun editChapterInDrawer() = withTempBook { epub, library ->
        writeEpub(epub, """
            <nav epub:type="toc"><ol>
                <li><a href="../body.xhtml#first">Chapter I</a></li>
                <li><a href="../body.xhtml#second">Chapter II</a></li>
            </ol></nav>
        """.trimIndent())
        val imported = library.importBook(epub)
        val active = androidx.compose.runtime.mutableStateOf(imported)
        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(420f, 720f), density = Density(1f)) {
                setContent {
                    val book = active.value
                    CoachTheme(dark) {
                        ImmersiveTocDrawer(true, 420.dp, book = book, currentPage = 2,
                            currentAnchor = book.bodyStart, currentChapterId = book.tocNodes.last().id,
                            bodyStart = book.bodyStart, bodyStartCorrected = false, bookmarks = emptyList(),
                            busy = false, onJumpPage = {}, onJumpToc = {}, onToggleBookmark = {},
                            onSaveBodyStart = {}, onEditChapter = { active.value = library.editStructure(book, it) },
                            onReorganizeSections = null, onClose = {})
                    }
                }
                onNodeWithTag("toc-edit-structure").performClick()
                onNodeWithText("改章节").performClick()
                onNodeWithTag("toc-chapter-name").performTextReplacement(if (dark) "Evening" else "Morning")
                val directory = System.getenv("COACH_STRUCTURE_EVIDENCE")?.let(Path::of)
                if (directory != null) {
                    Files.createDirectories(directory)
                    val theme = if (dark) "dark" else "light"
                    ImageIO.write(onNodeWithTag("immersive-toc-drawer").captureToImage().toAwtImage(),
                        "png", directory.resolve("editor-$theme.png").toFile())
                }
                onNodeWithText("保存章名").performClick()
                waitForIdle()
                assertEquals(if (dark) "Evening" else "Morning", library.book(imported.id).tocNodes.last().title)
                if (dark) {
                    onNodeWithTag("toc-edit-structure").performClick()
                    onNodeWithText("改章节").performClick()
                    onNodeWithText("并入上一章").performClick()
                    waitForIdle()
                    assertEquals(1, library.book(imported.id).tocNodes.size)
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun tocHeaderCountsOnlyBodyChaptersWhenFrontMatterAndGlossaryPresent() {
        val pages = (1..12).map { p ->
            when (p) {
                1 -> BookPage(1, "Preface\nAbout OpenStax")
                2 -> BookPage(2, "4. Additional resources")
                3 -> BookPage(3, "5. About the authors")
                4 -> BookPage(4, "Chapter 1. Welcome\n1.1 Intro\n" + "Body prose one. ".repeat(12))
                5 -> BookPage(5, "Glossary\nTerm A definition. ".repeat(10))
                6 -> BookPage(6, "Chapter 2. Markets\n2.1 Supply\n" + "Body prose two. ".repeat(12))
                7 -> BookPage(7, "Glossary\nTerm B definition. ".repeat(10))
                8 -> BookPage(8, "Chapter 3. Growth\n3.1 Capital\n" + "Body prose three. ".repeat(12))
                9 -> BookPage(9, "Glossary\nTerm C definition. ".repeat(10))
                10 -> BookPage(10, "Solutions\nChapter 1\nAnswer 1.")
                12 -> BookPage(12, "Index\nTerm A, 4")
                else -> BookPage(p, "Body prose page $p. ".repeat(12))
            }
        }
        val outline = listOf(
            BookOutlineItem("Preface", 1, 1, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("4. Additional resources", 2, 2, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("5. About the authors", 2, 3, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Chapter 1. Welcome", 1, 4, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("1.1 Intro*", 2, 4, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Glossary", 2, 5, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Chapter 2. Markets", 1, 6, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("2.1 Supply*", 2, 6, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Glossary", 2, 7, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Chapter 3. Growth", 1, 8, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("3.1 Capital*", 2, 8, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Glossary", 2, 9, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Solutions", 1, 10, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Chapter 1", 2, 10, HeadingSource.PDF_OUTLINE),
            BookOutlineItem("Index", 1, 12, HeadingSource.PDF_OUTLINE),
        )
        val structure = BookStructurePlanner.plan("openstax-ui-test", "OpenStax Sample", "pdf", pages, outline)
        val book = Textbook("openstax-ui-test", "OpenStax Sample", "pdf", pages, readingPage = 4, structure = structure)

        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(420f, 640f), density = Density(1f)) {
                setContent {
                    CoachTheme(dark) {
                        Box(Modifier.fillMaxSize()) {
                            ImmersiveTocDrawer(
                                visible = true, availableWidth = 420.dp, book = book,
                                currentPage = 4, currentAnchor = book.bodyStart,
                                currentChapterId = book.tocNodes.first { it.kind == TocNodeKind.CHAPTER }.id,
                                bodyStart = book.bodyStart, bodyStartCorrected = false, bookmarks = emptyList(),
                                busy = false, onJumpPage = {}, onJumpToc = {}, onToggleBookmark = {},
                                onSaveBodyStart = {}, onReorganizeSections = null, onClose = {},
                            )
                        }
                    }
                }
                onNodeWithTag("toc-structure-summary").assertTextEquals("共 3 章，正文从第 4 页开始")
                onNodeWithText("共 1 章", substring = true).assertDoesNotExist()
            }
        }
    }

    private fun withTempBook(block: (Path, TextbookLibrary) -> Unit) {
        val root = Files.createTempDirectory("coach-native-navigation-")
        try {
            block(root.resolve("test.epub"), TextbookLibrary(root.resolve("library")))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun writeEpub(path: Path, nav: String?) {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            fun add(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            add("META-INF/container.xml", "<container><rootfiles><rootfile full-path='OPS/book.opf'/></rootfiles></container>")
            val navItem = if (nav == null) "" else "<item id='nav' href='nav/toc.xhtml' properties='nav'/>"
            val guide = if (nav == null) "<guide><reference type='text' href='body.xhtml#second'/></guide>" else ""
            add("OPS/book.opf", """
                <package>
                  <metadata><title>A synthetic book</title></metadata>
                  <manifest>
                    <item id="cover" href="cover.xhtml"/>
                    <item id="body" href="body.xhtml"/>
                    <item id="ncx" href="nav/toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $navItem
                  </manifest>
                  <spine toc="ncx"><itemref idref="cover"/><itemref idref="body"/></spine>
                  $guide
                </package>
            """.trimIndent())
            add("OPS/cover.xhtml", "<html><body><p>Copyright. All rights reserved.</p></body></html>")
            add("OPS/body.xhtml", """
                <html><body>
                  <p>A brief separate prelude.</p>
                  <h2 id="first">Repeated heading</h2>
                  <p>First text with sufficient content to have a source span.</p>
                  <h2 id="second">Repeated heading</h2>
                  <p>Second text with sufficient content to have a source span.</p>
                </body></html>
            """.trimIndent())
            val ncx = """
                <ncx><navMap><navPoint><navLabel><text>NCX chapter</text></navLabel>
                  <content src="../body.xhtml#second"/>
                </navPoint></navMap></ncx>
            """.trimIndent()
            add("OPS/nav/toc.ncx", ncx)
            if (nav != null) add("OPS/nav/toc.xhtml", """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>$nav</body></html>""")
        }
    }
}
