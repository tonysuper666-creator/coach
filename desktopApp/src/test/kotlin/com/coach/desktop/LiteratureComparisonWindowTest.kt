package com.coach.desktop

import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.coach.ai.BridgeClient
import com.coach.ai.BridgeConfig
import com.coach.desktop.books.BookExplainer
import com.coach.desktop.books.BookScreen
import com.coach.desktop.books.ComparisonCell
import com.coach.desktop.books.CourseExamProfile
import com.coach.desktop.books.CourseServerCallResult
import com.coach.desktop.books.CourseStore
import com.coach.desktop.books.LiteratureComparisonInput
import com.coach.desktop.books.LiteratureComparisonStore
import com.coach.desktop.books.LiteratureGuideFixture
import com.coach.desktop.books.LiteratureOcrVerifier
import com.coach.desktop.books.PaperColor
import com.coach.desktop.books.ReadingSettings
import com.coach.desktop.books.TextbookController
import com.coach.desktop.books.TextbookLibrary
import com.coach.desktop.books.comparisonReply
import com.coach.server.LiteratureComparisonService
import com.sun.net.httpserver.HttpServer
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.awt.GraphicsEnvironment
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real Compose windows for the literature comparison table.
 * The model is a local Haiku batch stand-in. Citation checks use the library OCR path.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
class LiteratureComparisonWindowTest {
    @Test fun comparisonFromThreePdfsLight() = verify(PaperColor.LIGHT, reopen = true)

    @Test fun comparisonFromThreePdfsDark() = verify(PaperColor.DARK, reopen = false)

    @Test fun editedDraftPreservedAcrossRegenerateFailReopenAndSwitch() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-comparison-draft-window-")
        val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
        val books = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
        val ids = books.map { it.id }
        val course = library.withCourseDatabase { db ->
            CourseStore.createCourse(db, "文献手改窗口验证", CourseExamProfile(), ids).first
        }
        library.withCourseDatabase { db ->
            db.prepareStatement("UPDATE collection_materials SET week_num=? WHERE collection_id=?").use { sql ->
                sql.setInt(1, 3)
                sql.setString(2, course)
                sql.executeUpdate()
            }
        }
        ReadingSettings(library.directory).choosePaper(PaperColor.LIGHT)
        ReadingSettings(library.directory).chooseAiExplain(true)
        val bridge = ComparisonBridge()
        val mode = AtomicReference("initial")
        val explainer = object : BookExplainer(library = library) {
            override suspend fun load() { loaded = true }
            override suspend fun courseTopicPack(input: kotlinx.serialization.json.JsonObject): CourseServerCallResult {
                return when (mode.get()) {
                    "fail" -> CourseServerCallResult(null, "模拟重生成失败")
                    "candidate" -> {
                        val base = comparisonReply(input, outlineCount = 4)
                        val overridden = buildJsonObject {
                            put("rows", buildJsonArray {
                                base.getValue("rows").jsonArray.forEach { elem ->
                                    val row = elem.jsonObject
                                    add(buildJsonObject {
                                        row.forEach { (k, v) ->
                                            if (k == "claim") {
                                                put("claim", buildJsonObject {
                                                    put("text", "窗口候选新主张XYZ")
                                                    put("ref", v.jsonObject.getValue("ref"))
                                                })
                                            } else {
                                                put(k, v)
                                            }
                                        }
                                    })
                                }
                            })
                            put("outline", buildJsonArray {
                                base.getValue("outline").jsonArray.forEachIndexed { idx, elem ->
                                    val pt = elem.jsonObject
                                    add(buildJsonObject {
                                        pt.forEach { (k, v) ->
                                            if (k == "thesis") put("thesis", "窗口候选新论点XYZ ${idx + 1}")
                                            else put(k, v)
                                        }
                                    })
                                }
                            })
                        }
                        CourseServerCallResult(overridden, null)
                    }
                    else -> CourseServerCallResult(bridge.service.generate(input, "local", "synthetic", "desktop"), null)
                }
            }
        }
        val controller = TextbookController(library)
        val window = openWindow(controller, explainer, "Coach · 文献手改保留")
        val claim0 = "真窗口手改主张_W1"
        val method1 = "真窗口手改方法_W2"
        val thesis0 = "真窗口手改论点_W3"
        val thesis1 = "真窗口手改论点_W4"
        try {
            openComparison(window, controller, course, books.size)
            click(window, "comparison-week-3")
            waitFor("generate enabled", window) {
                node(window, "comparison-generate")?.config?.contains(SemanticsProperties.Disabled) == false
            }
            click(window, "comparison-generate")
            waitFor("comparison table", window, timeoutSeconds = 120) { node(window, "comparison-table") != null }

            setText(window, "comparison-claim-${ids[0]}", claim0)
            setText(window, "comparison-method-${ids[1]}", method1)
            setText(window, "comparison-thesis-0", thesis0)
            setText(window, "comparison-thesis-1", thesis1)
            waitFor("four edits saved", window) { storedClaim(library, course, ids) == claim0 }

            mode.set("fail")
            click(window, "comparison-regenerate")
            waitFor("fail keeps edited draft", window) {
                node(window, "comparison-regenerate")?.config?.contains(SemanticsProperties.Disabled) == false &&
                    "已保留当前手改稿" in allText(window)
            }
            assertEquals(claim0, fieldText(window, "comparison-claim-${ids[0]}"))
            assertEquals(method1, fieldText(window, "comparison-method-${ids[1]}"))
            assertEquals(thesis0, fieldText(window, "comparison-thesis-0"))
            assertEquals(thesis1, fieldText(window, "comparison-thesis-1"))

            mode.set("candidate")
            click(window, "comparison-regenerate")
            waitFor("candidate stored while keeping edited", window) {
                node(window, "comparison-view-candidate") != null &&
                    node(window, "comparison-regenerate")?.config?.contains(SemanticsProperties.Disabled) == false
            }
            assertEquals(claim0, fieldText(window, "comparison-claim-${ids[0]}"))

            edt { window.dispose() }
            val secondController = TextbookController(library)
            val second = openWindow(secondController, explainer, "Coach · 文献手改保留 重开")
            try {
                openComparison(second, secondController, course, books.size)
                waitFor("reopened edited draft with candidate button", second) {
                    node(second, "comparison-view-candidate") != null &&
                        fieldText(second, "comparison-claim-${ids[0]}") == claim0
                }
                click(second, "comparison-view-candidate")
                waitFor("candidate preview", second) { node(second, "comparison-candidate-view") != null }
                click(second, "comparison-adopt-candidate")
                waitFor("adopted candidate", second) {
                    node(second, "comparison-restore-edited") != null &&
                        fieldText(second, "comparison-claim-${ids[0]}") == "窗口候选新主张XYZ"
                }
                click(second, "comparison-restore-edited")
                waitFor("restored edited draft", second) {
                    node(second, "comparison-view-candidate") != null &&
                        fieldText(second, "comparison-claim-${ids[0]}") == claim0 &&
                        fieldText(second, "comparison-method-${ids[1]}") == method1 &&
                        fieldText(second, "comparison-thesis-0") == thesis0 &&
                        fieldText(second, "comparison-thesis-1") == thesis1
                }
                click(second, "comparison-export")
                val digest = LiteratureComparisonStore.digest(ids)
                val exported = library.directory.resolve("literature-comparisons").resolve(digest.take(12) + ".md")
                waitFor("markdown exported", second) {
                    node(second, "comparison-markdown") != null && Files.isRegularFile(exported)
                }
                val md = Files.readString(exported)
                assertTrue(claim0 in md && method1 in md && thesis0 in md && thesis1 in md)

                val sourceTags = listOf(
                    "comparison-source-${ids[0]}-claim",
                    "comparison-source-${ids[1]}-method",
                    "comparison-source-${ids[2]}-claim",
                )
                for (tag in sourceTags) {
                    val expectedBookId = tag.removePrefix("comparison-source-").substringBeforeLast("-")
                    click(second, tag)
                    waitFor("reader opened with highlight for $tag", second) {
                        val st = secondController.state.value
                        st.screen == BookScreen.READER && st.book?.id == expectedBookId && st.page >= 1 &&
                            node(second, "remote-highlight") != null
                    }
                    runBlocking { secondController.back() }
                    waitFor("comparison restored", second) { node(second, "comparison-table") != null }
                }
                val outlineTag = requireNotNull(
                    edt {
                        nodes(second).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                            .firstOrNull { it.startsWith("comparison-outline-") }
                    },
                )
                val outlineBookId = outlineTag.removePrefix("comparison-outline-").substringBeforeLast("-")
                click(second, outlineTag)
                waitFor("reader opened with highlight for $outlineTag", second) {
                    val st = secondController.state.value
                    st.screen == BookScreen.READER && st.book?.id == outlineBookId && st.page >= 1 &&
                        node(second, "remote-highlight") != null
                }
            } finally {
                edt { second.dispose() }
            }
        } finally {
            bridge.close()
            edt { runCatching { window.dispose() } }
            root.toFile().deleteRecursively()
        }
    }

    @Test fun upgradedLegacyComparisonPreservesDraftAndLocatesShiftedSources() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-comparison-legacy-window-")
        val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
        val books = (1..3).map { idx ->
            val path = root.resolve("WinHeadered-$idx.pdf")
            PDDocument().use { pdf ->
                val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
                pdf.documentInformation.title = "Win RFC $idx"
                pdf.documentInformation.author = "Author$idx"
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
                        line(770f, 9f, "Running Header $idx [Page ${pageIdx + 1}]")
                        line(705f, 12f, "Paper $idx page ${pageIdx + 1} states that flowering plants")
                        line(688f, 12f, "adapt rapidly in shade.")
                        line(665f, 12f, "Method $idx page ${pageIdx + 1} measured faster growth across plots.")
                    }
                }
                pdf.save(path.toFile())
            }
            library.importBook(path)
        }
        val ids = books.map { it.id }
        val litBooks = ids.map { library.literatureBook(it) }
        val course = library.withCourseDatabase { db ->
            CourseStore.createCourse(db, "旧库升级窗口验证", CourseExamProfile(), ids).first
        }
        val legacyClaim0 = "窗口旧库主张_L1"
        val legacyMethod1 = "窗口旧库方法_L2"
        val legacyThesis0 = "窗口旧库论点_L3"
        val legacyThesis1 = "窗口旧库论点_L4"
        val pageOcr = LiteratureOcrVerifier { book, pdfPage -> book.page(pdfPage)?.text.orEmpty() }
        val input = LiteratureComparisonInput(litBooks)
        val legacyTable = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 4), pageOcr).table)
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
        ReadingSettings(library.directory).choosePaper(PaperColor.LIGHT)
        ReadingSettings(library.directory).chooseAiExplain(true)
        val explainer = object : BookExplainer(library = library) {
            override suspend fun load() { loaded = true }
            override suspend fun courseTopicPack(input: kotlinx.serialization.json.JsonObject): CourseServerCallResult {
                val base = comparisonReply(input, outlineCount = 4)
                val overridden = buildJsonObject {
                    put("rows", buildJsonArray {
                        base.getValue("rows").jsonArray.forEach { elem ->
                            val row = elem.jsonObject
                            add(buildJsonObject {
                                row.forEach { (k, v) ->
                                    if (k == "claim") {
                                        put("claim", buildJsonObject {
                                            put("text", "升级后重生成候选主张XYZ")
                                            put("ref", v.jsonObject.getValue("ref"))
                                        })
                                    } else put(k, v)
                                }
                            })
                        }
                    })
                    put("outline", base.getValue("outline"))
                }
                return CourseServerCallResult(overridden, null)
            }
        }
        val controller = TextbookController(library)
        val window = openWindow(controller, explainer, "Coach · 旧库升级验证")
        try {
            openComparison(window, controller, course, books.size)
            waitFor("legacy table shown", window) {
                node(window, "comparison-table") != null &&
                    fieldText(window, "comparison-claim-${ids[0]}") == legacyClaim0
            }
            click(window, "comparison-regenerate")
            waitFor("candidate created while preserving legacy draft", window) {
                node(window, "comparison-view-candidate") != null &&
                    node(window, "comparison-regenerate")?.config?.contains(SemanticsProperties.Disabled) == false
            }
            assertEquals(legacyClaim0, fieldText(window, "comparison-claim-${ids[0]}"))
            assertEquals(legacyMethod1, fieldText(window, "comparison-method-${ids[1]}"))
            assertEquals(legacyThesis0, fieldText(window, "comparison-thesis-0"))
            assertEquals(legacyThesis1, fieldText(window, "comparison-thesis-1"))

            click(window, "comparison-source-${ids[1]}-method")
            waitFor("shifted source highlighted in reader", window) {
                val st = controller.state.value
                st.screen == BookScreen.READER && st.book?.id == ids[1] && st.page >= 1 &&
                    node(window, "remote-highlight") != null
            }
        } finally {
            edt { runCatching { window.dispose() } }
            root.toFile().deleteRecursively()
        }
    }

    private fun verify(paper: PaperColor, reopen: Boolean) {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-comparison-window-")
        val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
        val books = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
        val course = library.withCourseDatabase { db ->
            CourseStore.createCourse(db, "文献对比", CourseExamProfile(), books.map { it.id }).first
        }
        library.withCourseDatabase { db ->
            db.prepareStatement("UPDATE collection_materials SET week_num=? WHERE collection_id=?").use { sql ->
                sql.setInt(1, 3)
                sql.setString(2, course)
                sql.executeUpdate()
            }
        }
        ReadingSettings(library.directory).choosePaper(paper)
        ReadingSettings(library.directory).chooseAiExplain(true)
        val bridge = ComparisonBridge()
        val explainer = object : BookExplainer(library = library) {
            override suspend fun load() { loaded = true }
            override suspend fun courseTopicPack(input: kotlinx.serialization.json.JsonObject) =
                CourseServerCallResult(bridge.service.generate(input, "local", "synthetic", "desktop"), null)
        }
        val controller = TextbookController(library)
        val window = openWindow(controller, explainer, "Coach · 文献对比 ${paper.name}")
        val claim = "窗口里改过的主张。"
        try {
            openComparison(window, controller, course, books.size)
            click(window, "comparison-week-3")
            waitFor("generate enabled", window) {
                node(window, "comparison-generate")?.config?.contains(SemanticsProperties.Disabled) == false
            }
            click(window, "comparison-generate")
            waitFor("comparison table", window, timeoutSeconds = 120) { node(window, "comparison-table") != null }
            assertEquals(1, bridge.keys.size)
            val firstId = books[0].id
            click(window, "comparison-source-$firstId-claim")
            waitFor("reader opened on the cited page", window) {
                val state = controller.state.value
                state.screen == BookScreen.READER && state.book?.id == firstId && state.page in 1..2
            }
            runBlocking { controller.back() }
            waitFor("comparison restored", window) { node(window, "comparison-table") != null }
            setText(window, "comparison-claim-$firstId", claim)
            waitFor("edited claim saved", window) { storedClaim(library, course, books.map { it.id }) == claim }
            click(window, "comparison-export")
            val digest = LiteratureComparisonStore.digest(books.map { it.id })
            val exported = library.directory.resolve("literature-comparisons").resolve(digest.take(12) + ".md")
            waitFor("markdown exported", window) {
                node(window, "comparison-markdown") != null && Files.isRegularFile(exported)
            }
            val markdown = Files.readString(exported)
            assertTrue(claim in markdown)
            assertTrue("PDF 第" in markdown)
            assertTrue(node(window, "comparison-outline") != null)
            if (!reopen) return
            edt { window.dispose() }
            val again = TextbookController(library)
            val second = openWindow(again, explainer, "Coach · 文献对比 再次打开")
            try {
                openComparison(second, again, course, books.size)
                waitFor("cached comparison", second) {
                    node(second, "comparison-table") != null && fieldText(second, "comparison-claim-$firstId") == claim
                }
                assertEquals(1, bridge.keys.size)
                waitFor("cached table says it was not regenerated", second) {
                    "没有重新生成" in allText(second)
                }
                click(second, "comparison-regenerate")
                waitFor("regenerated without reusing the cache", second, timeoutSeconds = 120) {
                    bridge.keys.size == 2 &&
                        node(second, "comparison-table") != null &&
                        node(second, "comparison-regenerate")?.config?.contains(SemanticsProperties.Disabled) == false &&
                        "没有重新生成" !in allText(second)
                }
            } finally {
                edt { second.dispose() }
            }
        } finally {
            bridge.close()
            edt { runCatching { window.dispose() } }
            root.toFile().deleteRecursively()
        }
    }

    private fun storedClaim(library: TextbookLibrary, course: String, ids: List<String>): String? {
        val lit = ids.map(library::literatureBook)
        val loaded = library.withCourseDatabase { db ->
            LiteratureComparisonStore.load(db, course, LiteratureComparisonStore.digest(ids))
        } ?: return null
        return LiteratureComparisonInput.restore(loaded.stored ?: return null, lit)
            ?.rows?.firstOrNull { it.bookId == ids.first() }?.claim?.text
    }

    private fun openComparison(window: ComposeWindow, controller: TextbookController, course: String, expectedBooks: Int) {
        waitFor("library loaded", window) { controller.state.value.catalog.size == expectedBooks }
        runBlocking { controller.openCourse(course) }
        click(window, "course-literature-comparison")
    }
}

private fun openWindow(controller: TextbookController, explainer: BookExplainer, title: String): ComposeWindow =
    edt { ComposeWindow().apply {
        this.title = title
        setSize(1080, 780)
        setContent { WindowsTextbookHost(controller, bookExplainer = explainer) { null } }
        isVisible = true
    } }

/** Local batch stand-in. The first response is complete; the service test covers the pending poll. */
private class ComparisonBridge : AutoCloseable {
    val keys = CopyOnWriteArrayList<String>()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val request = Json.parseToJsonElement(exchange.requestBody.reader(Charsets.UTF_8).readText()).jsonObject
            val headers = exchange.requestHeaders
            check(headers.getFirst("X-Coach-Task") == "literature_comparison")
            check(headers.getFirst("X-Coach-Background") == "1")
            check(request["model"] == JsonPrimitive(BridgeClient.HAIKU))
            keys.add(requireNotNull(headers.getFirst("X-Coach-Batch-Key")))
            val user = request.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonPrimitive.content
            val reply = comparisonReply(Json.parseToJsonElement(user).jsonObject, outlineCount = 4)
            val body = buildJsonObject {
                put("choices", buildJsonArray {
                    add(buildJsonObject { put("message", buildJsonObject { put("content", reply.toString()) }) })
                })
                put("x_coach", buildJsonObject {
                    put("status", "complete")
                    put("served_by", BridgeClient.HAIKU)
                    put("finish_reason", "stop")
                    put("physical_calls", 1)
                    put("fallback", false)
                })
            }
            val bytes = body.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val service = LiteratureComparisonService(
        BridgeClient(BridgeConfig("http://127.0.0.1:${http.address.port}", testTraffic = true)),
    )
    override fun close() { http.stop(0) }
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun nodes(window: ComposeWindow): List<SemanticsNode> {
    fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
    return window.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun node(window: ComposeWindow, tag: String): SemanticsNode? =
    edt { nodes(window).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag } }

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun click(window: ComposeWindow, tag: String) {
    waitFor(tag, window) { node(window, tag) != null }
    edt {
        val target = requireNotNull(node(window, tag)) { "Missing node $tag" }
        assertTrue("Click failed on $tag", target.config[SemanticsActions.OnClick].action!!.invoke())
        runCatching { window.renderImmediately() }
    }
    Thread.sleep(40)
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun setText(window: ComposeWindow, tag: String, value: String) {
    waitFor(tag, window) { node(window, tag) != null }
    edt {
        fun action(n: SemanticsNode): ((AnnotatedString) -> Boolean)? =
            n.config.getOrNull(SemanticsActions.SetText)?.action ?: n.children.firstNotNullOfOrNull(::action)
        val target = requireNotNull(node(window, tag)) { "Missing text field $tag" }
        val set = requireNotNull(action(target)) { "comparison field $tag" }
        assertTrue("SetText failed on $tag", set.invoke(AnnotatedString(value)))
        runCatching { window.renderImmediately() }
    }
    Thread.sleep(40)
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun fieldText(window: ComposeWindow, tag: String): String = edt {
    fun from(n: SemanticsNode): String? =
        n.config.getOrNull(SemanticsProperties.EditableText)?.text ?: n.children.firstNotNullOfOrNull(::from)
    node(window, tag)?.let(::from).orEmpty()
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun allText(window: ComposeWindow): String = edt {
    nodes(window).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString("\n") { it.text }
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
private fun waitFor(
    label: String,
    window: ComposeWindow,
    timeoutSeconds: Long = 20,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
    while (true) {
        edt { runCatching { window.renderImmediately() } }
        if (condition()) return
        check(System.nanoTime() < deadline) {
            val tags = runCatching {
                edt { nodes(window).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.distinct().take(40) }
            }.getOrNull()
            "Timed out waiting for: $label; tags=$tags"
        }
        Thread.sleep(40)
    }
}

private fun <T> edt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return block()
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(block) }
    return checkNotNull(result).getOrThrow()
}
