package com.coach.desktop.books

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.coach.ui.CoachTheme
import com.coach.ui.v7.Desk
import com.coach.desktop.WindowsTextbookHost
import com.coach.domain.reader.ReaderTextRange
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.nio.file.Files
import kotlin.test.*

/** Source anchors survive both component reflow and Desk's opt-in width. */
@OptIn(ExperimentalTestApi::class)
class BookPageViewTest {
    @Test fun guideArrivalFitsOnlyTheSheetContainingTheHardPoint() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val book = spotBook()
        val state = BookPagingState(BookPageAnchor(1))
        var points by mutableStateOf(emptyList<Pair<SectionHardPoint, SourceBlock>>())
        var opened: SourceBlock? = null
        runSkikoComposeUiTest(size = Size(1344f, 712f), density = Density(1f)) {
            setContent { CoachTheme {
                BookPageView(book, state, emptyMap(), onTurn = { state.move(it) }, immersive = true,
                    hardPointGutter = true, hardPoints = points, onHardPointClick = { _, block -> opened = block })
            } }
            waitForIdle()
            fun bounds(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            val left = bounds("reader-text")
            val right = bounds("reader-text-right")
            assertTrue(left.width > bounds("book-sheet-0").width - 10f)
            val pagination = state.pages
            val anchor = state.anchor
            // Both columns come from the same import page. Only the right column contains this offset.
            val source = pagination[1].runs.first().sources.first()
            val block = SourceBlock("right", source.importPage, source.startUtf16, source.endUtf16, false,
                book.pages.single().text.substring(source.startUtf16, source.endUtf16))
            val point = SectionHardPoint(block.id, "anchor", block.page, "label", "explanation")
            runOnIdle { points = listOf(point to block) }
            waitForIdle()
            assertSame(pagination, state.pages)
            assertEquals(anchor, state.anchor)
            assertEquals(left, bounds("reader-text"))
            val marked = bounds("reader-text-right")
            val marker = bounds("hard-point-marker-right")
            assertTrue(marker.width > 0 && marked.left > right.left && marker.right <= marked.left)
            onNodeWithTag("hard-point-marker-right").performMouseInput { click() }
            runOnIdle { assertEquals(block, opened); points = emptyList() }
            waitForIdle()
            assertEquals(right, bounds("reader-text-right"))
            onNodeWithTag("hard-point-marker-right").assertDoesNotExist()
        }
    }

    @Test fun reviewedTableRepeatsHeaderPixelsAndKeepsEachRowAndItsSourceOnOneSheet() {
        val root = Files.createTempDirectory("coach-table-rows-")
        try {
            val image = java.awt.image.BufferedImage(210, 1080, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val headerColor = java.awt.Color.RED
            val rowColors = listOf(java.awt.Color.BLUE, java.awt.Color.GREEN)
            val g = image.createGraphics()
            try {
                g.color = headerColor
                g.fillRect(0, 0, image.width, 30)
                repeat(7) { row ->
                    g.color = rowColors[row % 2]
                    g.fillRect(0, 30 + 150 * row, image.width, 150)
                }
            } finally { g.dispose() }
            val bytes = java.io.ByteArrayOutputStream().use {
                javax.imageio.ImageIO.write(image, "png", it)
                it.toByteArray()
            }
            val raw = "表头\n" + (1..7).joinToString("") { "第${it}行𠮷\n" }
            val newlineOffsets = raw.indices.filter { raw[it] == '\n' }
            val table = ImportedTable(newlineOffsets.mapIndexed { i, end ->
                ImportedTableRow(30 + i * 150, ReaderTextRange(if (i == 0) 0 else newlineOffsets[i - 1] + 1, end))
            }, 18f, 15f)
            val item = BookIllustration(41, 0, BookIllustrationAssets.sha256(bytes), "png", image.width, image.height,
                kind = PageVisualKind.TABLE, sourceStart = 0, sourceEnd = raw.length, table = table,
                sourceRegion = com.coach.domain.reader.ReaderRect(.1, .1, .9, .9))
            val book = Textbook("a".repeat(64), "校验表", "pdf", listOf(BookPage(41, raw, illustrations = listOf(item))))
            val file = BookIllustrationAssets.imageFile(root, book.id, item)
            Files.createDirectories(file.parent)
            Files.write(file, bytes)
            val ends = raw.indices.filter { raw[it] == '\n' }.drop(1)
            val rows = BookTableRows(30, ends.mapIndexed { i, end -> BookTableRow(30 + (i + 1) * 150, end + 1) }, 18f, 15f)
            var directory by mutableStateOf(root)
            var geometry by mutableStateOf(rows)
            var mode by mutableStateOf(BookReadMode.Paged)
            var opened by mutableStateOf<BookPassage?>(null)
            val state = BookPagingState(BookPageAnchor(41))
            runSkikoComposeUiTest(size = Size(900f, 510f), density = Density(1f)) {
                setContent { CoachTheme {
                    BookPageView(book, state, mapOf(41 to listOf(ends[4]..ends[4])), onTurn = { state.move(it) },
                        libraryDirectory = directory, tableRows = mapOf(item to geometry),
                        readMode = mode, onOpenTableRow = { opened = it })
                } }
                waitForIdle()
                assertEquals(4, state.pages.size)
                var nextRow = 0
                state.pages.forEachIndexed { i, page ->
                    val block = page.visuals.single()
                    val band = assertNotNull(block.band)
                    assertEquals(30 + 150 * nextRow, band.startY)
                    assertEquals(0, (band.endY - band.startY) % 150)
                    val slice = assertNotNull(block.replacement)
                    assertEquals(i, state.pages.pageContaining(BookPageAnchor(41, slice.endUtf16 - 1)))
                    assertEquals(i, state.pages.pageContaining(page.anchor))
                    assertEquals(ends[4] in slice.startUtf16 until slice.endUtf16, block.highlighted)
                    runOnIdle { state.anchor = page.anchor }
                    waitUntil(timeoutMillis = 10_000) { onAllNodesWithContentDescription("第 41 页表格", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
                    waitForIdle()
                    val pixels = onNodeWithTag("book-block-41-0").captureToImage().toPixelMap()
                    assertEquals(headerColor.rgb, pixels[pixels.width / 2, 12].toArgb())
                    assertEquals(rowColors[nextRow % 2].rgb, pixels[pixels.width / 2, 50].toArgb())
                    val blockNode = onNodeWithTag("book-block-41-0")
                    fun clickRow(y: Int, row: Int) {
                        blockNode.performMouseInput { click(Offset(center.x, y.toFloat())) }
                        val text = if (row == 0) "表头" else "第${row}行𠮷"
                        val start = raw.indexOf(text)
                        assertEquals(BookPassage(book.id, 41, start, start + text.length, text), opened)
                    }
                    // Last pixel of the repeated header, then the first pixel of each visible data row.
                    val headerHeight = pixels.height * 30 / band.sourceHeight
                    val rowCount = (band.endY - band.startY) / 150
                    clickRow(headerHeight - 1, 0)
                    repeat(rowCount) { j ->
                        clickRow(headerHeight + j * (pixels.height - headerHeight) / rowCount, nextRow + j + 1)
                    }
                    nextRow += rowCount
                }
                assertEquals(7, nextRow)
                assertEquals(raw, state.pages.flatMap { it.sources }.joinToString("") { raw.substring(it.startUtf16, it.endUtf16) })
                runOnIdle { mode = BookReadMode.Scroll; opened = null }
                val lastRow = onNodeWithContentDescription("查看原页第 7 行数据")
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithContentDescription("查看原页第 7 行数据").fetchSemanticsNodes().isNotEmpty() }
                lastRow.performMouseInput { click() }
                val lastText = "第7行𠮷"
                assertEquals(BookPassage(book.id, 41, raw.indexOf(lastText), raw.length - 1, lastText), opened)
                runOnIdle { mode = BookReadMode.Paged }
                runOnIdle { geometry = rows.copy(rows = rows.rows.reversed()) }
                waitForIdle()
                assertNull(state.pages.single().visuals.single().band)
                onNodeWithContentDescription("查看原页表头").assertDoesNotExist()
                runOnIdle { directory = root.resolve("missing") }
                waitUntil(timeoutMillis = 10_000) { state.pages.isNotEmpty() && state.pages.all { it.visuals.isEmpty() } }
                assertEquals(raw, state.pages.flatMap { it.runs }.joinToString("") { originalBookSelection(it.text) })
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun pendingBookmarkAllowsContinuousTurnsAndLateAcknowledgementsKeepTheVisibleText() {
        val root = Files.createTempDirectory("coach-page-bookmark-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val book = library.importBook(root.resolve("Reading.md").also {
                Files.writeString(it, "# Reading\n\n" + "Reading evidence is preserved through every page turn. ".repeat(180))
            })
            assertEquals(3, book.pages.size)
            var ui by mutableStateOf(LibraryUi(book = book, screen = BookScreen.READER, busy = true))
            val writes = mutableListOf<Int>()
            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f)) {
                val focus = FocusRequester()
                setContent { CoachTheme {
                    TextbookReader(ui, library, UnconnectedBookLearningSupport, null, focus,
                        onNoteSession = {}, onPage = { writes += it }, onBack = {}, onLearn = {})
                } }
                waitForIdle()
                revealReaderHud()
                onNodeWithTag("immersive-top-hud").assertExists()
                waitForIdle()
                fun sources() = onNodeWithTag("reader-text").fetchSemanticsNode().config[BookPageSources]
                val first = sources()
                while (sources().first().importPage < 3) {
                    onNodeWithTag("next-page").assertIsEnabled().performClick()
                    waitForIdle()
                }
                assertEquals(listOf(2, 3), writes)
                val latest = sources()
                runOnIdle { ui = ui.copy(page = 2) }
                waitForIdle()
                assertEquals(latest, sources(), "an older bookmark acknowledgement cannot rewind the current sheet")
                runOnIdle { ui = ui.copy(page = 3) }
                waitForIdle()
                assertEquals(latest, sources())
                while (isEnabled().matches(onNodeWithTag("previous-page").fetchSemanticsNode())) {
                    onNodeWithTag("previous-page").performClick()
                    waitForIdle()
                }
                assertEquals(first, sources(), "pending saves cannot stop a continuous reverse traversal")
                assertEquals(listOf(2, 3, 2, 1), writes)
                onNodeWithTag("previous-page").assertIsNotEnabled()
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun deskKeepsItsDefaultWidthAndAllowsAnExplicitSpread() = runSkikoComposeUiTest(
        size = Size(1900f, 1000f), density = Density(1f),
    ) {
        val book = Textbook("desk-spread", "阅读", "md", listOf(BookPage(1, "阅读证据。".repeat(1000))))
        val state = BookPagingState(BookPageAnchor(1))
        var wide by mutableStateOf(false)
        setContent { CoachTheme {
            Desk(crumb = "阅读", hasMargin = false, paperMaxWidth = if (wide) Dp.Infinity else Dp.Unspecified) {
                BookPageView(book, state, emptyMap(), onTurn = { state.move(it) })
            }
        } }
        waitForIdle()
        assertEquals(1046f, onNodeWithTag("book-page-layout").fetchSemanticsNode().size.width.toFloat(), 1f)
        onNodeWithTag("book-sheet-1").assertDoesNotExist()
        val anchor = state.pages[2].anchor
        runOnIdle { state.anchor = anchor; wide = true }
        waitForIdle()
        assertTrue(onNodeWithTag("book-page-layout").fetchSemanticsNode().size.width >= 1460)
        onNodeWithTag("book-sheet-1").assertExists()
        assertEquals(anchor, state.anchor)
        runOnIdle { wide = false }
        waitForIdle()
        onNodeWithTag("book-sheet-1").assertDoesNotExist()
        assertEquals(anchor, state.anchor)
    }

    @Test fun originalViewRoundTripKeepsPositionWithinOneImportPage() {
        val root = Files.createTempDirectory("coach-page-view-anchor-")
        try {
            val file = root.resolve("Reading.pdf")
            PDDocument().use { pdf ->
                val page = PDPage().also(pdf::addPage)
                PDPageContentStream(pdf, page).use { out ->
                    out.beginText()
                    out.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 8f)
                    out.newLineAtOffset(36f, 755f)
                    out.showText("Chapter 1 Reading")
                    repeat(60) { index ->
                        out.newLineAtOffset(0f, -11f)
                        out.showText("Paragraph $index: Readers return to the source and check the evidence before drawing conclusions.")
                    }
                    out.endText()
                }
                pdf.save(file.toFile())
            }
            val library = TextbookLibrary(root.resolve("library"))
            val book = library.importBook(file)
            assertEquals(1, book.pages.size)
            library.save(book.copy(promptSeen = true))
            val controller = TextbookController(library)
            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f)) {
                setContent { WindowsTextbookHost(controller) { null } }
                waitUntil(timeoutMillis = 20_000) { controller.state.value.book != null && !controller.state.value.busy }
                onNodeWithTag("home-read").performClick()
                waitUntil(timeoutMillis = 20_000) {
                    controller.state.value.screen == BookScreen.READER && !controller.state.value.busy
                }
                waitForIdle()
                revealReaderHud()
                onNodeWithTag("immersive-top-hud").assertExists()
                waitForIdle()
                onNodeWithTag("immersive-more-menu").performClick()
                onNodeWithTag("view-mode-text").performClick()
                waitForIdle()
                fun displayed() = onNodeWithTag("reader-text").fetchSemanticsNode()
                    .config[SemanticsProperties.Text].single().text
                val opening = displayed()
                onNodeWithTag("next-page").performClick()
                waitForIdle()
                val continuation = displayed()
                assertNotEquals(opening, continuation)
                assertEquals(1, controller.state.value.page)
                onNodeWithTag("immersive-more-menu").performClick()
                onNodeWithTag("view-mode-original").performClick()
                waitForIdle()
                onNodeWithTag("immersive-more-menu").performClick()
                onNodeWithTag("view-mode-text").performClick()
                waitForIdle()
                assertEquals(continuation, displayed())
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun spreadKeepsBothInnerFootersAndSourceAnchorOnNarrowing() = runSkikoComposeUiTest(
        size = Size(1800f, 1000f), density = Density(1f),
    ) {
        val book = Textbook("isolated-spread", "阅读与证据", "md", listOf(BookPage(41,
            "# 第三章 阅读与证据\n\n" + "读者回到原文检查证据，再把结论接回已有经验。😀𠮷".repeat(300))))
        val state = BookPagingState(BookPageAnchor(41))
        var width by mutableStateOf(1600.dp)
        var mode by mutableStateOf(BookPageMode.Auto)
        setContent { CoachTheme {
            Box(Modifier.width(width).height(900.dp)) {
                BookPageView(book, state, emptyMap(), onTurn = { state.move(it) }, mode = mode)
            }
        } }
        waitForIdle()
        onNodeWithTag("book-sheet-0").assertExists()
        onNodeWithTag("book-sheet-1").assertExists()
        onAllNodes(SemanticsMatcher("remaining chapter pages") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { Regex("本章还剩 \\d+ 页").matches(it.text) } == true
        }).assertCountEquals(2)
        assertTrue(state.pages.size > 3)
        val anchor = state.pages[2].anchor.let { it.copy(offsetUtf16 = it.offsetUtf16 + 10) }
        runOnIdle { state.anchor = anchor }
        waitForIdle()
        runOnIdle { width = 1100.dp }
        waitForIdle()
        onNodeWithTag("book-sheet-1").assertDoesNotExist()
        assertFalse(state.spread)
        assertEquals(anchor, state.anchor)
        assertTrue(state.pages[state.index].sources.any {
            it.importPage == anchor.importPage && anchor.offsetUtf16 in it.startUtf16 until it.endUtf16
        })
        runOnIdle { mode = BookPageMode.Spread; width = 1290.dp }
        waitForIdle()
        onNodeWithTag("book-sheet-0").assertWidthIsEqualTo(621.dp)
        onNodeWithTag("book-sheet-1").assertWidthIsEqualTo(621.dp)
        runOnIdle { width = 1100.dp }
        waitForIdle()
        onNodeWithTag("book-sheet-1").assertDoesNotExist()
        runOnIdle { mode = BookPageMode.Single; width = 1600.dp }
        waitForIdle()
        onNodeWithTag("book-sheet-1").assertDoesNotExist()
        assertEquals(anchor, state.anchor)
    }

    private val spotSentence = "The multiplication of two whole numbers is the repeated addition of one of them, and the order of the factors does not alter the product. "
    private fun spotBook(): Textbook {
        val raw = "CHAPTER 1\n\n" + (1..90).joinToString("\n\n") { n -> "Paragraph $n. " + spotSentence.repeat(2) }
        return Textbook("spot-roundtrip", "Elements of arithmetic", "epub", listOf(BookPage(1, raw)))
    }

    @Test fun reflowRoundTripKeepsAnchorAndWritesNothing() = runSkikoComposeUiTest(
        size = Size(900f, 1000f), density = Density(1f),
    ) {
        val book = spotBook()
        val state = BookPagingState(BookPageAnchor(1, book.pages.single().text.indexOf("Paragraph 70.")))
        var scale by mutableStateOf<androidx.compose.runtime.MutableState<Float>?>(null)
        var width by mutableStateOf(800)
        val writes = mutableListOf<BookPageAnchor>()
        setContent { CoachTheme {
            scale = com.coach.ui.LocalV7TextScale.current
            Box(Modifier.width(width.dp).height(900.dp)) {
                BookPageView(book, state, emptyMap(), onTurn = { state.move(it) }, onSpot = { writes += it })
            }
        } }
        waitUntil(timeoutMillis = 30_000) { state.pages.isNotEmpty() }
        runOnIdle { state.anchor = state.pages[state.index].anchor }
        mainClock.advanceTimeBy(1_500); waitForIdle()
        waitUntil(timeoutMillis = 10_000) { writes.isNotEmpty() }
        val k = state.index
        val head = state.anchor
        val startUtf16 = state.pages[k].sources.first().startUtf16
        writes.clear()
        for (step in listOf<() -> Unit>({ scale!!.value = 1.15f }, { scale!!.value = 1f }, { width = 560 }, { width = 800 })) {
            runOnIdle { step() }
            waitForIdle(); mainClock.advanceTimeBy(1_500); waitForIdle()
            waitUntil(timeoutMillis = 30_000) { state.pages.isNotEmpty() }
        }
        assertEquals(head, state.anchor, "reflow round trip must keep anchor")
        assertEquals(k, state.index)
        assertEquals(startUtf16, state.pages[state.index].sources.first().startUtf16)
        assertEquals(0, writes.size, "reflow must not overwrite saved spot: $writes")
    }

    @Test fun coldStartRoundTripReturnsToTheSamePage() {
        val book = spotBook()
        var savedPage: BookPageAnchor? = null
        var k = -1
        fun open(anchor: BookPageAnchor, textScale: Float, onShown: (BookPagingState) -> Unit) =
            runSkikoComposeUiTest(size = Size(900f, 1000f), density = Density(1f)) {
                val state = BookPagingState(anchor)
                setContent { CoachTheme(initialTextScale = textScale) {
                    Box(Modifier.width(800.dp).height(900.dp)) { BookPageView(book, state, emptyMap(), onTurn = { state.move(it) }) }
                } }
                waitUntil(timeoutMillis = 30_000) { state.pages.isNotEmpty() }
                waitForIdle(); mainClock.advanceTimeBy(1_500); waitForIdle()
                onShown(state)
            }
        val start = BookPageAnchor(1, book.pages.single().text.indexOf("Paragraph 70."))
        open(start, 1f) { s -> savedPage = s.pages[s.index].anchor; k = s.index }
        open(savedPage!!, 1.15f) { s -> assertEquals(savedPage, s.anchor, "large cold start keeps anchor") }
        open(savedPage!!, 1f) { s -> assertEquals(k, s.index, "medium cold start returns to exact same page") }
    }

    @Test fun turningThePageByTouchAndButtonSavesTheNewSpotWithoutCorruption() = runSkikoComposeUiTest(
        size = Size(600f, 900f), density = Density(1f),
    ) {
        val book = spotBook()
        val state = BookPagingState(BookPageAnchor(1))
        val writes = mutableListOf<BookPageAnchor>()
        setContent { CoachTheme { Box(Modifier.width(560.dp).height(860.dp)) {
            BookPageView(book, state, emptyMap(), onTurn = { state.move(it) },
                turnStyle = com.coach.ui.pageturn.PageTurnStyle.Flip, onSpot = { writes += it })
        } } }
        waitUntil(timeoutMillis = 30_000) { state.pages.size >= 4 }
        val expected1 = state.pages[1].anchor
        // Swipe left from center on touch: advances to page 1 without readingSpot corrupting anchor back to page 0.
        onNodeWithTag("book-page-turn").performTouchInput {
            down(Offset(width * 0.55f, height * 0.5f))
            moveTo(Offset(width * 0.35f, height * 0.5f))
            moveTo(Offset(width * 0.10f, height * 0.5f))
            up()
        }
        mainClock.advanceTimeBy(1_500); waitForIdle()
        waitUntil(timeoutMillis = 10_000) { writes.lastOrNull() == expected1 }
        assertEquals(expected1, state.anchor, "touch swipe must land on page 1 anchor")

        // Tap right edge: advances to page 2 without readingSpot corrupting anchor back to page 1.
        val expected2 = state.pages[2].anchor
        onNodeWithTag("book-page-turn").performTouchInput {
            down(Offset(width * 0.88f, height * 0.5f))
            up()
        }
        mainClock.advanceTimeBy(1_500); waitForIdle()
        waitUntil(timeoutMillis = 10_000) { writes.lastOrNull() == expected2 }
        assertEquals(expected2, state.anchor, "right edge tap must land on page 2 anchor")
    }

    @Test fun farCitationJumpsShowTheHighlightedSentence() {
        val pages = (1..175).map { n ->
            BookPage(n, "第${n}章\n\n" + "开头的一段文字。".repeat(45) + "\n\n校验句$n。")
        }
        val book = Textbook("c".repeat(64), "分页校验", "epub", pages)
        checkCitationJumps(book, listOf(93, 172).map { page ->
            val raw = pages[page - 1].text
            BookPassage(book.id, page, raw.indexOf("校验句"), raw.length, "校验句$page。")
        })
    }

    @Test fun shijiMapJumpsDisplayBothRecordedRanges() {
        val epub = System.getenv("COACH_SHIJI_EPUB")?.let(java.nio.file.Path::of)
        org.junit.Assume.assumeTrue("Requires the local public Shiji EPUB", epub != null && Files.isRegularFile(epub))
        val root = Files.createTempDirectory("coach-shiji-map-")
        try {
            val book = TextbookLibrary(root).importBook(requireNotNull(epub))
            // The two primary map citations recorded on the public corpus in TON-1953.
            val passages = listOf(Triple(93, 3804, 12), Triple(172, 2613, 34)).map { (page, start, length) ->
                val text = requireNotNull(book.page(page)).text
                BookPassage(book.id, page, start, start + length, text.substring(start, start + length))
            }
            checkCitationJumps(book, passages)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun checkCitationJumps(book: Textbook, passages: List<BookPassage>) = runSkikoComposeUiTest(
        size = Size(900f, 700f), density = Density(1f),
    ) {
        val state = BookPagingState(BookPageAnchor(1))
        var highlights by mutableStateOf(emptyMap<Int, List<IntRange>>())
        setContent { CoachTheme {
            BookPageView(book, state, highlights, onTurn = { state.move(it) }, readMode = BookReadMode.Scroll)
        } }
        for (passage in passages) {
            runOnIdle {
                state.anchor = BookPageAnchor(passage.page, passage.start)
                highlights = mapOf(passage.page to listOf(passage.start until passage.end))
            }
            val prefix = passage.text.take(5)
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithText(prefix, substring = true, useUnmergedTree = true).fetchSemanticsNodes().any { node ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                    layouts.any { layout ->
                        val run = layout.layoutInput.text
                        run.spanStyles.any { span ->
                            val offset = run.text.indexOf(prefix, span.start)
                            span.item.background != Color.Unspecified && offset >= span.start &&
                                offset + prefix.length <= span.end && node.boundsInRoot.contains(
                                    layout.getBoundingBox(offset).center + node.positionInRoot,
                                )
                        }
                    }
                }
            }
        }
    }

    @Test fun scrollModeReflowKeepsTheReadingLine() = runSkikoComposeUiTest(
        size = Size(900f, 1000f), density = Density(1f),
    ) {
        val book = spotBook()
        val line = BookPageAnchor(1, book.pages.single().text.indexOf("Paragraph 70."))
        val state = BookPagingState(line)
        var scale by mutableStateOf<androidx.compose.runtime.MutableState<Float>?>(null)
        val writes = mutableListOf<BookPageAnchor>()
        setContent { CoachTheme {
            scale = com.coach.ui.LocalV7TextScale.current
            Box(Modifier.width(800.dp).height(900.dp)) {
                BookPageView(book, state, emptyMap(), onTurn = { state.move(it) }, readMode = BookReadMode.Scroll, onSpot = { writes += it })
            }
        } }
        waitUntil(timeoutMillis = 30_000) { state.pages.isNotEmpty() }
        waitForIdle(); mainClock.advanceTimeBy(1_500); waitForIdle()
        for (v in listOf(1.15f, 1f)) {
            runOnIdle { scale!!.value = v }
            waitForIdle(); mainClock.advanceTimeBy(1_500); waitForIdle()
        }
        assertEquals(line, state.anchor)
        assertEquals(0, writes.size, "$writes")
    }
}
