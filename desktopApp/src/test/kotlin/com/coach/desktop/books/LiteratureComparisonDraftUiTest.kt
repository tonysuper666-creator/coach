package com.coach.desktop.books

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.coach.desktop.DesktopConnectionSettings
import com.coach.desktop.WindowsTextbookHost
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LiteratureComparisonDraftUiTest {
    @Test
    fun editedDraftSurvivesPendingFailSuccessReopenSwitchAndExports() {
        val root = Files.createTempDirectory("coach-ton2064-ui-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val books = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val ids = books.map { it.id }
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "文献手改保留测试", CourseExamProfile(), ids).first
            }
            library.withCourseDatabase { db ->
                db.prepareStatement("UPDATE collection_materials SET week_num=? WHERE collection_id=?").use { sql ->
                    sql.setInt(1, 3)
                    sql.setString(2, course)
                    sql.executeUpdate()
                }
            }
            ReadingSettings(library.directory).chooseAiExplain(true)

            var mode by mutableStateOf(FakeMode.INITIAL)
            var pendingGate = CompletableDeferred<Unit>()
            val explainer = object : BookExplainer(DesktopConnectionSettings(root.resolve("conn"), { null }), library) {
                override suspend fun load() {
                    loaded = true
                }

                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult {
                    return when (mode) {
                        FakeMode.INITIAL -> CourseServerCallResult(comparisonReply(input, outlineCount = 4), null)
                        FakeMode.PENDING_THEN_FAIL -> {
                            pendingGate.await()
                            CourseServerCallResult(null, "模拟网络失败")
                        }
                        FakeMode.SUCCESS_CANDIDATE -> CourseServerCallResult(
                            overrideComparisonText(
                                comparisonReply(input, outlineCount = 4),
                                claimText = "第二轮生成的候选主张XYZ",
                                methodText = "第二轮生成的候选方法XYZ",
                                thesisPrefix = "第二轮候选论点XYZ",
                            ),
                            null,
                        )
                    }
                }
            }

            val editedClaim0 = "手改第一篇主张内容_A1"
            val editedMethod1 = "手改第二篇方法内容_B2"
            val editedThesis0 = "手改第一条综述论点_T1"
            val editedThesis1 = "手改第二条综述论点_T2"
            val editedWhilePending = "候选未出时继续补充的第一篇主张_A1b"
            val digest = LiteratureComparisonStore.digest(ids)
            val exportedFile = library.directory.resolve("literature-comparisons").resolve(digest.take(12) + ".md")

            var activeController by mutableStateOf(TextbookController(library))
            var reopenEpoch by mutableStateOf(0)
            runSkikoComposeUiTest(size = Size(1280f, 820f), density = Density(1f)) {
                setContent {
                    key(reopenEpoch) {
                        WindowsTextbookHost(activeController, bookExplainer = explainer) { null }
                    }
                }

                fun openCourseComparison(ctrl: TextbookController) {
                    waitUntil(timeoutMillis = 20_000) { ctrl.state.value.catalog.size == books.size }
                    runBlocking { ctrl.openCourse(course) }
                    waitUntil(timeoutMillis = 15_000) {
                        onAllNodesWithTag("course-literature-comparison").fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("course-literature-comparison").performClick()
                }

                fun fieldValue(tag: String): String {
                    val node = onNodeWithTag(tag).fetchSemanticsNode()
                    return node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
                }

                openCourseComparison(activeController)
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-week-3").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-week-3").performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onNodeWithTag("comparison-generate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
                }
                onNodeWithTag("comparison-generate").performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                }

                // Edit 2 table cells and 2 outline theses
                onNodeWithTag("comparison-claim-${ids[0]}").performScrollTo().performTextReplacement(editedClaim0)
                onNodeWithTag("comparison-method-${ids[1]}").performScrollTo().performTextReplacement(editedMethod1)
                onNodeWithTag("comparison-thesis-0").performScrollTo().performTextReplacement(editedThesis0)
                onNodeWithTag("comparison-thesis-1").performScrollTo().performTextReplacement(editedThesis1)
                waitUntil(timeoutMillis = 10_000) {
                    val stored = library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) }
                    val restored = stored?.stored?.let { LiteratureComparisonInput.restore(it, books.map { b -> library.literatureBook(b.id) }) }
                    stored?.edited == true &&
                        restored?.rows?.get(0)?.claim?.text == editedClaim0 &&
                        restored.rows[1].method.text == editedMethod1 &&
                        restored.outline.getOrNull(0)?.thesis == editedThesis0 &&
                        restored.outline.getOrNull(1)?.thesis == editedThesis1
                }

                // 1) Pending path: while candidate has not returned, edited draft remains editable and exportable
                mode = FakeMode.PENDING_THEN_FAIL
                pendingGate = CompletableDeferred()
                onNodeWithTag("comparison-regenerate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onNodeWithTag("comparison-regenerate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) != null
                }
                assertEquals(editedClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))
                onNodeWithTag("comparison-claim-${ids[0]}").performScrollTo().performTextReplacement(editedWhilePending)
                onNodeWithTag("comparison-export").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    Files.isRegularFile(exportedFile) && editedWhilePending in Files.readString(exportedFile)
                }

                // 2) Failure path: let regenerate fail, verify 4/4 edits remain and survive reopen
                pendingGate.complete(Unit)
                waitUntil(timeoutMillis = 15_000) {
                    onNodeWithTag("comparison-regenerate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null &&
                        onAllNodesWithTag("comparison-notice").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-notice").assertTextContains("重新生成失败，已保留当前手改稿", substring = true)
                assertEquals(editedWhilePending, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))

                // Reopen after failure
                val afterFailController = TextbookController(library)
                activeController = afterFailController
                reopenEpoch++
                openCourseComparison(afterFailController)
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(editedWhilePending, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))

                // Restore claim0 to editedClaim0 cleanly before success regeneration
                onNodeWithTag("comparison-claim-${ids[0]}").performScrollTo().performTextReplacement(editedClaim0)
                waitUntil(timeoutMillis = 10_000) {
                    val stored = library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) }
                    val restored = stored?.stored?.let { LiteratureComparisonInput.restore(it, books.map { b -> library.literatureBook(b.id) }) }
                    restored?.rows?.get(0)?.claim?.text == editedClaim0
                }

                // 3) Success path: regenerate succeeds, stores candidate separately, active stays on edited draft
                mode = FakeMode.SUCCESS_CANDIDATE
                onNodeWithTag("comparison-regenerate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty() &&
                        onNodeWithTag("comparison-regenerate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
                }
                assertEquals(editedClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))

                // Close & reopen: active is STILL the edited draft, and candidate button persists
                val afterSuccessController = TextbookController(library)
                activeController = afterSuccessController
                reopenEpoch++
                openCourseComparison(afterSuccessController)
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(editedClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))

                // Inspect candidate separately without losing edited draft
                onNodeWithTag("comparison-view-candidate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-candidate-view").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-candidate-claim-${ids[0]}").assertTextContains("第二轮生成的候选主张XYZ", substring = true)
                onNodeWithTag("comparison-candidate-thesis-0").assertTextContains("第二轮候选论点XYZ", substring = true)

                // Return to edited draft without adopting
                onNodeWithTag("comparison-view-active").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-claim-${ids[0]}").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(editedClaim0, fieldValue("comparison-claim-${ids[0]}"))

                // 4) Adopt candidate -> reopen -> switch back to previous edited draft
                onNodeWithTag("comparison-adopt-candidate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-restore-edited").fetchSemanticsNodes().isNotEmpty() &&
                        fieldValue("comparison-claim-${ids[0]}") == "第二轮生成的候选主张XYZ"
                }

                val afterAdoptController = TextbookController(library)
                activeController = afterAdoptController
                reopenEpoch++
                openCourseComparison(afterAdoptController)
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-restore-edited").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals("第二轮生成的候选主张XYZ", fieldValue("comparison-claim-${ids[0]}"))

                onNodeWithTag("comparison-restore-edited").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty() &&
                        fieldValue("comparison-claim-${ids[0]}") == editedClaim0
                }
                assertEquals(editedClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(editedMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(editedThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(editedThesis1, fieldValue("comparison-thesis-1"))

                // 5) Verify 4 source citation jumps still work after switching back
                val sourceTags = listOf(
                    "comparison-source-${ids[0]}-claim",
                    "comparison-source-${ids[1]}-method",
                    "comparison-source-${ids[2]}-claim",
                )
                for (tag in sourceTags) {
                    val expectedBookId = tag.removePrefix("comparison-source-").substringBeforeLast("-")
                    onNodeWithTag(tag).performScrollTo().performClick()
                    waitUntil(timeoutMillis = 15_000) {
                        val st = afterAdoptController.state.value
                        st.screen == BookScreen.READER && st.book?.id == expectedBookId && st.page >= 1
                    }
                    runBlocking { afterAdoptController.back() }
                    waitUntil(timeoutMillis = 15_000) {
                        onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                    }
                }
                // 4th jump: an outline source link
                val outlineMatcher = SemanticsMatcher("testTag starts with comparison-outline-") { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("comparison-outline-") == true
                }
                val outlineNode = onAllNodes(outlineMatcher).onFirst().fetchSemanticsNode()
                val outlineTag = requireNotNull(outlineNode.config.getOrNull(SemanticsProperties.TestTag))
                val outlineBookId = outlineTag.removePrefix("comparison-outline-").substringBeforeLast("-")
                onAllNodes(outlineMatcher).onFirst().performScrollTo().performClick()
                waitUntil(timeoutMillis = 15_000) {
                    val st = afterAdoptController.state.value
                    st.screen == BookScreen.READER && st.book?.id == outlineBookId && st.page >= 1
                }
                runBlocking { afterAdoptController.back() }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                }

                // 6) Export Markdown contains all 4/4 manual edits and PDF citations
                Files.deleteIfExists(exportedFile)
                onNodeWithTag("comparison-export").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    Files.isRegularFile(exportedFile) && onAllNodesWithTag("comparison-markdown").fetchSemanticsNodes().isNotEmpty()
                }
                val exported = Files.readString(exportedFile)
                assertTrue(editedClaim0 in exported)
                assertTrue(editedMethod1 in exported)
                assertTrue(editedThesis0 in exported)
                assertTrue(editedThesis1 in exported)
                assertFalse("第二轮生成的候选主张XYZ" in exported)
                assertTrue("PDF 第" in exported)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun upgradedLegacyComparisonPreservesDraftOnFirstRegenerate() {
        val root = Files.createTempDirectory("coach-ton2064-legacy-ui-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val books = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val ids = books.map { it.id }
            val litBooks = ids.map { library.literatureBook(it) }
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "旧版升级首次重生成", CourseExamProfile(), ids).first
            }
            val legacyClaim0 = "升级前已有手改主张_L1"
            val legacyMethod1 = "升级前已有手改方法_L2"
            val legacyThesis0 = "升级前已有综述论点_L3"
            val legacyThesis1 = "升级前已有综述论点_L4"
            val pageOcr = LiteratureOcrVerifier { book, pdfPage -> book.page(pdfPage)?.text.orEmpty() }
            val input = LiteratureComparisonInput(litBooks)
            val legacyTable = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
                .editClaim(ids[0], legacyClaim0)
                .editMethod(ids[1], legacyMethod1)
                .editThesis(0, legacyThesis0)
                .editThesis(1, legacyThesis1)
            val digest = LiteratureComparisonStore.digest(ids)
            library.withCourseDatabase { db ->
                db.createStatement().use { sql ->
                    sql.executeUpdate(
                        """CREATE TABLE literature_comparisons(
                        course TEXT NOT NULL,
                        digest TEXT NOT NULL,
                        books TEXT NOT NULL,
                        result TEXT,
                        last_opened INTEGER NOT NULL,
                        PRIMARY KEY(course, digest))""",
                    )
                }
                db.prepareStatement(
                    "INSERT INTO literature_comparisons(course, digest, books, result, last_opened) VALUES(?,?,?,?,?)",
                ).use { sql ->
                    sql.setString(1, course)
                    sql.setString(2, digest)
                    sql.setString(3, JsonArray(ids.map(::JsonPrimitive)).toString())
                    sql.setString(4, LiteratureComparisonInput.toStoredJson(legacyTable).toString())
                    sql.setLong(5, 1_700_000_000_000L)
                    sql.executeUpdate()
                }
            }
            ReadingSettings(library.directory).chooseAiExplain(true)
            val explainer = object : BookExplainer(DesktopConnectionSettings(root.resolve("conn"), { null }), library) {
                override suspend fun load() { loaded = true }
                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult {
                    return CourseServerCallResult(
                        overrideComparisonText(
                            comparisonReply(input, outlineCount = 3),
                            claimText = "升级后首次重生成候选主张_NEW",
                            methodText = "升级后首次重生成候选方法_NEW",
                            thesisPrefix = "升级后新候选论点_NEW",
                        ),
                        null,
                    )
                }
            }
            val exportedFile = library.directory.resolve("literature-comparisons").resolve(digest.take(12) + ".md")
            val controller = TextbookController(library)
            runSkikoComposeUiTest(size = Size(1280f, 820f), density = Density(1f)) {
                setContent {
                    WindowsTextbookHost(controller, bookExplainer = explainer) { null }
                }
                waitUntil(timeoutMillis = 20_000) { controller.state.value.catalog.size == books.size }
                runBlocking { controller.openCourse(course) }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("course-literature-comparison").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("course-literature-comparison").performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                }
                fun fieldValue(tag: String): String =
                    onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

                assertEquals(legacyClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(legacyMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(legacyThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(legacyThesis1, fieldValue("comparison-thesis-1"))

                // Immediately regenerate without editing again after upgrade
                onNodeWithTag("comparison-regenerate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty() &&
                        onNodeWithTag("comparison-regenerate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
                }
                assertEquals(legacyClaim0, fieldValue("comparison-claim-${ids[0]}"))
                assertEquals(legacyMethod1, fieldValue("comparison-method-${ids[1]}"))
                assertEquals(legacyThesis0, fieldValue("comparison-thesis-0"))
                assertEquals(legacyThesis1, fieldValue("comparison-thesis-1"))

                onNodeWithTag("comparison-export").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    Files.isRegularFile(exportedFile) && onAllNodesWithTag("comparison-markdown").fetchSemanticsNodes().isNotEmpty()
                }
                val exported = Files.readString(exportedFile)
                assertTrue(legacyClaim0 in exported)
                assertTrue(legacyMethod1 in exported)
                assertTrue(legacyThesis0 in exported)
                assertTrue(legacyThesis1 in exported)
                assertFalse("升级后首次重生成候选主张_NEW" in exported)

                onNodeWithTag("comparison-view-candidate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-candidate-view").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-candidate-claim-${ids[0]}").assertTextContains("升级后首次重生成候选主张_NEW", substring = true)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun sourceJumpsLocateSentencesInReaderWhenOffsetsShiftAcrossHeaderedPdfs() {
        val root = Files.createTempDirectory("coach-ton2064-shifted-ui-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val books = (1..3).map { idx ->
                val path = root.resolve("Headered-$idx.pdf")
                PDDocument().use { pdf ->
                    val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
                    pdf.documentInformation.title = "RFC Study Paper $idx"
                    pdf.documentInformation.author = "Tester$idx"
                    repeat(2) { pageIdx ->
                        val page = PDPage()
                        pdf.addPage(page)
                        PDPageContentStream(pdf, page).use { stream ->
                            fun line(y: Float, size: Float, text: String) {
                                stream.beginText()
                                stream.setFont(font, size)
                                stream.newLineAtOffset(45f, y)
                                stream.showText(text)
                                stream.endText()
                            }
                            line(770f, 9f, "RFC Header $idx [Page ${pageIdx + 1}]")
                            line(705f, 12f, "Paper $idx page ${pageIdx + 1} claim states that flowering plants")
                            line(688f, 12f, "adapt rapidly under shaded plots.")
                            line(665f, 12f, "Method $idx page ${pageIdx + 1} measured faster growth across paired plots.")
                        }
                    }
                    pdf.save(path.toFile())
                }
                library.importBook(path)
            }
            val ids = books.map { it.id }
            val lit0 = library.literatureBook(ids[0])
            val raw0 = library.book(ids[0])
            assertTrue(
                lit0.page(1)!!.text.indexOf("Method 1 page 1") != raw0.page(1)!!.text.indexOf("Method 1 page 1"),
                "Running header + line wrap must shift offsets between literatureBook and raw library.book",
            )
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "页眉偏移定位", CourseExamProfile(), ids).first
            }
            library.withCourseDatabase { db ->
                db.prepareStatement("UPDATE collection_materials SET week_num=? WHERE collection_id=?").use { sql ->
                    sql.setInt(1, 3)
                    sql.setString(2, course)
                    sql.executeUpdate()
                }
            }
            ReadingSettings(library.directory).chooseAiExplain(true)
            var useCandidate = false
            val explainer = object : BookExplainer(DesktopConnectionSettings(root.resolve("conn"), { null }), library) {
                override suspend fun load() { loaded = true }
                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult {
                    val base = comparisonReply(input, outlineCount = 4)
                    val out = if (!useCandidate) base else overrideComparisonText(
                        base,
                        claimText = "第二轮候选主张_SHIFT",
                        methodText = "第二轮候选方法_SHIFT",
                        thesisPrefix = "第二轮候选论点_SHIFT",
                    )
                    return CourseServerCallResult(out, null)
                }
            }
            val controller = TextbookController(library)
            runSkikoComposeUiTest(size = Size(1280f, 820f), density = Density(1f)) {
                setContent {
                    WindowsTextbookHost(controller, bookExplainer = explainer) { null }
                }
                waitUntil(timeoutMillis = 20_000) { controller.state.value.catalog.size == books.size }
                runBlocking { controller.openCourse(course) }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("course-literature-comparison").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("course-literature-comparison").performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("comparison-week-3").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-week-3").performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onNodeWithTag("comparison-generate").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
                }
                onNodeWithTag("comparison-generate").performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-claim-${ids[0]}").performScrollTo().performTextReplacement("偏移测试主张_S1")
                onNodeWithTag("comparison-method-${ids[1]}").performScrollTo().performTextReplacement("偏移测试方法_S2")
                onNodeWithTag("comparison-thesis-0").performScrollTo().performTextReplacement("偏移测试论点_S3")
                onNodeWithTag("comparison-thesis-1").performScrollTo().performTextReplacement("偏移测试论点_S4")

                useCandidate = true
                onNodeWithTag("comparison-regenerate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-adopt-candidate").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-restore-edited").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("comparison-restore-edited").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("comparison-view-candidate").fetchSemanticsNodes().isNotEmpty()
                }

                // Click 4 citations and verify every single one locates remote-highlight in the reader!
                val sourceTags = listOf(
                    "comparison-source-${ids[0]}-claim",
                    "comparison-source-${ids[1]}-method",
                    "comparison-source-${ids[2]}-claim",
                )
                for (tag in sourceTags) {
                    val expectedBookId = tag.removePrefix("comparison-source-").substringBeforeLast("-")
                    onNodeWithTag(tag).performScrollTo().performClick()
                    waitUntil(timeoutMillis = 15_000) {
                        val st = controller.state.value
                        st.screen == BookScreen.READER && st.book?.id == expectedBookId && st.page >= 1 &&
                            onAllNodesWithTag("remote-highlight").fetchSemanticsNodes().isNotEmpty()
                    }
                    assertTrue(onAllNodesWithTag("source-anchor-status").fetchSemanticsNodes().isEmpty())
                    runBlocking { controller.back() }
                    waitUntil(timeoutMillis = 15_000) {
                        onAllNodesWithTag("comparison-table").fetchSemanticsNodes().isNotEmpty()
                    }
                }
                val outlineMatcher = SemanticsMatcher("testTag starts with comparison-outline-") { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("comparison-outline-") == true
                }
                val outlineTag = requireNotNull(
                    onAllNodes(outlineMatcher).onFirst().fetchSemanticsNode().config.getOrNull(SemanticsProperties.TestTag),
                )
                val outlineBookId = outlineTag.removePrefix("comparison-outline-").substringBeforeLast("-")
                onAllNodes(outlineMatcher).onFirst().performScrollTo().performClick()
                waitUntil(timeoutMillis = 15_000) {
                    val st = controller.state.value
                    st.screen == BookScreen.READER && st.book?.id == outlineBookId && st.page >= 1 &&
                        onAllNodesWithTag("remote-highlight").fetchSemanticsNodes().isNotEmpty()
                }
                assertTrue(onAllNodesWithTag("source-anchor-status").fetchSemanticsNodes().isEmpty())
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private enum class FakeMode { INITIAL, PENDING_THEN_FAIL, SUCCESS_CANDIDATE }

    private fun overrideComparisonText(
        reply: JsonObject,
        claimText: String,
        methodText: String,
        thesisPrefix: String,
    ): JsonObject = buildJsonObject {
        put("rows", buildJsonArray {
            reply.getValue("rows").jsonArray.forEach { elem ->
                val row = elem.jsonObject
                add(buildJsonObject {
                    row.forEach { (k, v) ->
                        when (k) {
                            "claim" -> put("claim", buildJsonObject {
                                put("text", claimText)
                                put("ref", v.jsonObject.getValue("ref"))
                            })
                            "method" -> put("method", buildJsonObject {
                                put("text", methodText)
                                put("ref", v.jsonObject.getValue("ref"))
                            })
                            else -> put(k, v)
                        }
                    }
                })
            }
        })
        put("outline", buildJsonArray {
            reply.getValue("outline").jsonArray.forEachIndexed { idx, elem ->
                val pt = elem.jsonObject
                add(buildJsonObject {
                    pt.forEach { (k, v) ->
                        if (k == "thesis") put("thesis", "$thesisPrefix ${idx + 1}：更新后的综合结论。")
                        else put(k, v)
                    }
                })
            }
        })
    }
}
