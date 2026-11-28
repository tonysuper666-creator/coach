package com.coach.desktop.books

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import com.coach.ui.CoachTheme
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LiteratureScaffoldNoiseTest {
    @Test fun candidatePoolDropsContentsTablesPublicationErrataAndCaptions() {
        val body = "Researchers compare local conditions to explain the gap in benefit use."
        val mentionsFigure = "The graph in Figure 12.5 shows a tradeoff between output and protection for each society."
        val tableCaption = "Table 1.1 Benefit use by region in 2005 researchers still need a full sentence here."
        val figureCaption = "Figure 12.5 The tradeoff between output and environmental protection is drawn as a frontier."
        val physicsCaption = "Figure 11.29 With the valve closed, two balloons of different sizes share one tube."
        val contents = """
            Table of Contents
            1 An Introduction to the Field .  .  .  .  .  .  .  .  .  .  .
            Social Patterns and Daily Life .  .  .  .  .  .  .  .  .  .  .
            Why the Method Matters .  .  .  .  .  .  .  .  .  .  .  .  .  .
            How Groups Hold Together .  .  .  .  .  .  .  .  .  .  .  .  .
        """.trimIndent()
        val publication = """
            OpenStax is a nonprofit based at Rice University, and the mission is wider access for students.
            This reader is licensed under a Creative Commons Attribution license, which means the class can share the file.
            Updates can be made when a later printing fixes a small mistake in a worked example.
        """.trimIndent()
        val errata = """
            Errata
            All sample press books undergo a rigorous review before the next printing.
            Errors sometimes occur in a professional textbook after the first release.
            Readers review all errata suggestions before the next printing of this volume.
        """.trimIndent()
        val mixed = """
            $tableCaption
            $body
            $figureCaption
            $physicsCaption
            $mentionsFigure
        """.trimIndent()
        val book = Textbook(
            id = "open-sample",
            title = "Sample Textbook",
            format = "pdf",
            pages = listOf(
                page(7, contents),
                page(5, publication),
                page(9, errata),
                page(17, mixed),
            ),
        )
        val quotes = LiteraturePassages.extractCandidates(book).map { it.anchor.quoteAnchor }
        assertTrue(quotes.any { body in it }, "body proposition stays: $quotes")
        assertTrue(quotes.any { "Figure 12.5 shows" in it }, "a sentence that only mentions a figure stays: $quotes")
        assertTrue(quotes.none { "Social Patterns" in it || "Table of Contents" in it }, "contents page stays out: $quotes")
        assertTrue(quotes.none { it.startsWith("Table 1.1") }, "table title stays out: $quotes")
        assertTrue(quotes.none { it.startsWith("Figure ") }, "figure captions stay out: $quotes")
        assertTrue(quotes.none { "OpenStax" in it || "Creative Commons" in it || "Rice University" in it }, "publication page stays out: $quotes")
        assertTrue(quotes.none { "errata" in it.lowercase() || "rigorous review" in it || "sometimes occur" in it }, "errata page stays out: $quotes")
        assertFalse(LiteraturePassages.bodySentence(tableCaption))
        assertFalse(LiteraturePassages.bodySentence(figureCaption))
        assertFalse(LiteraturePassages.bodySentence(physicsCaption))
        assertTrue(LiteraturePassages.bodySentence(body))
        assertTrue(LiteraturePassages.bodySentence(mentionsFigure))

        val laterChapter = """
            OpenStax hosts a free companion for this chapter.
            A second line names Rice University as the place the project started.
            $body
            $mentionsFigure
            Neighborhood surveys still find the same gap after the program ends.
        """.trimIndent()
        val laterQuotes = LiteraturePassages.extractCandidates(
            Textbook("later-sample", "Later Chapter", "pdf", listOf(page(80, laterChapter))),
        ).map { it.anchor.quoteAnchor }
        assertTrue(laterQuotes.any { body in it }, "a later chapter keeps its body sentence: $laterQuotes")
        assertTrue(laterQuotes.none { "OpenStax" in it || "Rice University" in it }, "publisher sentences on that page stay out: $laterQuotes")
    }

    @Test fun stationsUseTheFilteredPoolAndStayClickable() {
        val body = "Researchers compare local conditions to explain the gap in benefit use."
        val caption = "Figure 11.29 With the valve closed, two balloons of different sizes share one tube."
        val text = "$caption\n$body"
        val book = Textbook(
            "physics-sample",
            "Physics Sample",
            "pdf",
            listOf(page(477, text)),
        )
        val stations = LiteratureStationFollow.stations(book)
        assertEquals(listOf(body), stations.map { it.quote })
        assertEquals(477, stations.single().page)
        var opened: LiteratureStation? = null
        runSkikoComposeUiTest(size = Size(900f, 720f)) {
            setContent {
                CoachTheme(false) {
                    Surface(modifier = Modifier.padding(8.dp)) {
                        LiteratureStationFollowPane(
                            bookIds = listOf(book.id),
                            load = { _ -> stations },
                            onBack = {},
                            onJump = { opened = it },
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithTag("station-follow-ready").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("逐站跟读").assertIsDisplayed()
            onNodeWithTag("station-stop-${book.id}-0").performClick()
            assertEquals(body, opened?.quote)
        }
    }

    @Test fun courseAndGuideScreensExposeTheStationFollowEntry() {
        val detail = CourseDetailSnapshot(
            "course",
            "公开教材",
            CourseExamProfile(),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
        )
        var fromCourse = 0
        var fromGuide = 0
        val root = Files.createTempDirectory("coach-station-follow-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            runSkikoComposeUiTest(size = Size(980f, 860f)) {
                setContent {
                    CoachTheme(false) {
                        Surface {
                            CourseScreen(
                                detail = detail,
                                busy = false,
                                notice = null,
                                onBack = {},
                                onOpenTopic = {},
                                onAddMaterials = {},
                                onRealign = {},
                                onUpdateMaterialAssignment = { _, _, _ -> },
                                onRemoveMaterial = {},
                                onRunHandwrittenVision = {},
                                onRenameTopic = { _, _ -> },
                                onUnlinkTopicSource = { _, _ -> },
                                onSetTopicStatus = { _, _ -> },
                                onUpdateExamProfile = {},
                                onOpenLiteratureGuide = {},
                                onOpenLiteratureFollow = { fromCourse += 1 },
                            )
                        }
                    }
                }
                onNodeWithTag("course-literature-follow").assertIsDisplayed()
                onNodeWithText("逐站跟读").performClick()
                assertEquals(1, fromCourse)
            }
            runSkikoComposeUiTest(size = Size(980f, 860f)) {
                setContent {
                    CoachTheme(false) {
                        Surface {
                            LiteratureGuidePane(
                                detail = detail,
                                library = library,
                                explainer = BookExplainer(),
                                onBack = {},
                                onOpenLiteratureFollow = { fromGuide += 1 },
                                onSource = {},
                            )
                        }
                    }
                }
                onNodeWithTag("guide-station-follow").assertIsDisplayed()
                onNodeWithText("逐站跟读").performClick()
                assertEquals(1, fromGuide)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun epubCourseMaterialsBuildStationsAndJumpWithHighlight() {
        val dir = Files.createTempDirectory("coach-epub-station-jump-")
        try {
            val epub = dir.resolve("novel.epub")
            val containerXml = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="epub/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
            val opf = """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" unique-identifier="uid" version="3.0">
                    <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Epub Follow Sample</dc:title><dc:identifier id="uid">epub-follow-1</dc:identifier></metadata>
                    <manifest>
                        <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                    </manifest>
                    <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
                </package>""".trimIndent()
            val ch1Quote = "Elizabeth walked through the quiet garden before breakfast."
            val ch2Quote = "Darcy read the letter twice beside the north window."
            val ch1 = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h2>Chapter I</h2><p>Introductory note.</p><p>$ch1Quote</p></body></html>"""
            val ch2 = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h2>Chapter II</h2><p>$ch2Quote</p></body></html>"""
            java.util.zip.ZipOutputStream(Files.newOutputStream(epub)).use { z ->
                fun put(name: String, content: String) {
                    z.putNextEntry(java.util.zip.ZipEntry(name))
                    z.write(content.toByteArray())
                    z.closeEntry()
                }
                put("META-INF/container.xml", containerXml)
                put("epub/package.opf", opf)
                put("epub/text/ch1.xhtml", ch1)
                put("epub/text/ch2.xhtml", ch2)
            }
            val library = TextbookLibrary(dir.resolve("library"))
            val imported = library.importBook(epub)
            val courseId = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "EPUB 课程", materialBookIds = listOf(imported.id)).first
            }
            val detail = library.withCourseDatabase { db -> CourseStore.loadCourseDetail(db, courseId, library.clock) }
            val followIds = LiteratureStationFollow.materialBookIds(detail)
            assertEquals(listOf(imported.id), followIds)

            val stations = LiteratureStationFollow.load(library, followIds)
            assertTrue(stations.isNotEmpty(), "EPUB station list must not be empty")
            val firstStation = stations.first()
            assertEquals(ch1Quote, firstStation.quote)

            val controller = TextbookController(library)
            kotlinx.coroutines.runBlocking {
                controller.jumpToMockSourcePage(courseId, firstStation.bookId, firstStation.page, firstStation.quote)
            }
            val ui = controller.state.value
            assertEquals(BookScreen.READER, ui.screen)
            assertEquals(firstStation.page, ui.page)
            val jump = kotlin.test.assertNotNull(ui.pendingCourseJump)
            assertEquals(ch1Quote, jump.text)
            val rawPage = kotlin.test.assertNotNull(ui.book?.page(jump.page))
            assertEquals(ch1Quote, rawPage.text.substring(jump.start, jump.end))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun txtAndEpubSixBooksAreIncludedInGuideAndStationFollow() {
        val dir = Files.createTempDirectory("coach-six-books-guide-")
        val bridge = LiteratureGuideFixture.Bridge()
        try {
            val library = TextbookLibrary(dir.resolve("library"))
            val txtQuotes = listOf(
                "子曰學而時習之不亦說乎有朋自遠方來不亦樂乎。",
                "道可道非常道名可名非常名無名天地之始。",
                "北冥有魚其名為鯤鯤之大不知其幾千里也。",
                "赫胥黎氏此書本以救斯賓塞任天為治之末流。",
                "大哉乾元萬物資始乃統天雲行雨施品物流形。",
            )
            val txtBooks = (1..5).map { idx ->
                val txtPath = dir.resolve("classic-$idx.txt")
                Files.writeString(
                    txtPath,
                    "# 古籍样书$idx\n\n## 第一篇\n\n${txtQuotes[idx - 1]}\n\n先賢嘗言修身察物之道，必求其本源而踐履之。\n",
                )
                library.importBook(txtPath)
            }
            val epubPath = dir.resolve("shiji-sample.epub")
            val containerXml = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="epub/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
            val opf = """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/opf" unique-identifier="uid" version="3.0">
                    <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>史記樣本</dc:title><dc:identifier id="uid">shiji-1</dc:identifier></metadata>
                    <manifest><item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                    <spine><itemref idref="ch1"/></spine>
                </package>""".trimIndent()
            val ch1 = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h2>五帝本紀</h2><p>黃帝者少典之子姓公孫名曰軒轅生而神靈。</p></body></html>"""
            java.util.zip.ZipOutputStream(Files.newOutputStream(epubPath)).use { z ->
                fun put(name: String, content: String) {
                    z.putNextEntry(java.util.zip.ZipEntry(name))
                    z.write(content.toByteArray())
                    z.closeEntry()
                }
                put("META-INF/container.xml", containerXml)
                put("epub/package.opf", opf)
                put("epub/text/ch1.xhtml", ch1)
            }
            val epubBook = library.importBook(epubPath)
            val allBooks = txtBooks + epubBook
            val courseId = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "中文六书", materialBookIds = allBooks.map { it.id }).first
            }
            val detail = library.withCourseDatabase { db -> CourseStore.loadCourseDetail(db, courseId, library.clock) }
            assertEquals(6, detail.materials.count { LiteraturePassages.supportsMaterialFormat(it.format) })
            assertEquals(6, LiteratureStationFollow.materialBookIds(detail).size)
            assertTrue(LiteratureStationFollow.load(library, listOf(txtBooks.first().id)).isNotEmpty())

            val litTxts = txtBooks.take(3).map { library.literatureBook(it.id) }
            val input = LiteratureInput(litTxts, listOf("这几篇古籍如何论述学习与修养？"))
            val reply = LiteratureGuideFixture.reply(input.request())
            val ocr = CachingOcrVerifier { book, page -> book.page(page)?.text.orEmpty() }
            val guide = input.verify(reply, ocr).toComplete(litTxts, input.questions)
            assertTrue(guide != null && guide.papers.size == 3)
        } finally {
            bridge.close()
            dir.toFile().deleteRecursively()
        }
    }
}

private fun page(number: Int, text: String) = BookPage(number, text, guideRegions = listOf(GuideRegion(text)))
