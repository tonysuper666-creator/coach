package com.coach.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.coach.desktop.books.*
import com.coach.ui.CoachTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SkiaLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities

/**
 * Real desktop live-window (`ComposeWindow`) end-to-end verification for TON-1792 (2.0-W2-B).
 * Uses a synthetic non-copyrighted book, opens a real macOS/Windows `ComposeWindow`, interacts
 * through all 5 companion modules, leaves mid-draft, disposes the window (cold restart), opens
 * a second real `ComposeWindow`, verifies Home shows `练习草稿已保存`, clicks Home's single
 * PrimaryButton (`继续`), and asserts exact page, drawer, module, typed draft, and hint-tier resume.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
class SingleBookCompanionLiveWindowTest {

    private fun samplePack(book: Textbook, group: ChapterSectionGroup): BookCompanionPack {
        val sec1 = group.sections.first()
        val blk1 = sec1.blocks.firstOrNull { !it.heading } ?: sec1.blocks.first()
        val quote1 = blk1.text.take(24)
        val anchor1 = BookCompanionAnchor(
            pdfPage = blk1.page,
            blockId = blk1.id,
            startUtf16 = blk1.start,
            endUtf16 = blk1.start + quote1.length,
            quoteAnchor = quote1,
        )
        return BookCompanionPack(
            bookId = book.id,
            chapterId = group.chapterId,
            chapterTitle = group.chapterTitle,
            coreQuestion = "信息不对称如何在保险与医疗市场引发逆向选择？",
            keyPoints = listOf(
                BookCompanionKeyPoint("kp-1", sec1.id, "投保人比保险公司更了解自身风险，统一费率会挤出低风险群体。", anchor1),
                BookCompanionKeyPoint("kp-2", sec1.id, "保费随高风险占比上升而不断抬高，最终导致市场萎缩。", anchor1),
            ),
            jargonGlosses = listOf(
                BookCompanionJargon("unravel", "市场逐层瓦解，低风险人群相继退出。"),
            ),
            pretest = listOf(
                BookCompanionQuiz(
                    id = "pre-1",
                    sectionId = sec1.id,
                    stem = "当保险公司无法区分高低风险人群并按均价收费时，最先退出的通常是哪类人群？",
                    options = listOf("低风险人群", "高风险人群", "所有人群同时退出", "风险偏好最高者"),
                    correctOption = "低风险人群",
                    explanation = "对低风险者而言，混合保费高于其预期赔付，因此最先退出。",
                    revealHint = "答案依据在第 ${blk1.page} 页。",
                    kind = "MCQ",
                    anchor = anchor1,
                ),
            ),
            derivations = listOf(
                BookCompanionDerivation(
                    id = "drv-1",
                    sectionId = sec1.id,
                    title = "混合保费盈亏平衡条件",
                    setup = "设高风险占比为 q，高低风险赔付概率分别为 pH 与 pL。",
                    steps = listOf("第一步：写出期望赔付 E[L] = (q·pH + (1-q)·pL)·L。", "第二步：比较低风险愿付保费与 E[L]。"),
                    graphCheck = "核对横轴为参保覆盖率，纵轴为保费与边际成本。",
                    pitfall = "不要把平均成本曲线误画成单调上升。",
                    anchor = anchor1,
                ),
            ),
            optionalPractice = listOf(
                BookCompanionQuiz(
                    id = "prac-mcq-1",
                    sectionId = sec1.id,
                    stem = "强制全员参保如何缓解逆向选择死亡螺旋？",
                    options = listOf("把低风险人群留在风险池以压低平均保费", "提高医疗服务边际成本"),
                    correctOption = "把低风险人群留在风险池以压低平均保费",
                    explanation = "强制参保阻止低风险退出，从而稳住混合费率。",
                    kind = "MCQ",
                    anchor = anchor1,
                ),
                BookCompanionQuiz(
                    id = "prac-calc-2",
                    sectionId = sec1.id,
                    stem = "写出两类风险混合均衡下计算盈亏平衡保费的推导步骤。",
                    options = emptyList(),
                    correctOption = "E[L] = q·pH·L + (1-q)·pL·L",
                    explanation = "按人口比例加权期望损失即可得到精算公平保费。",
                    kind = "SHORT_CALC",
                    anchor = anchor1,
                ),
            ),
            exerciseHints = listOf(
                BookCompanionExerciseHint(
                    id = "ex-1",
                    sectionId = sec1.id,
                    problemLabel = "习题 1",
                    questionSummary = "分析两类健康状态下的逆向选择均衡是否存在。",
                    hint1Direction = "提示 1：先分别算出两类人群的精算公平费率。",
                    hint2Method = "提示 2：检验低风险群体是否愿意接受混合费率。",
                    hint3Check = "核对结论：若低风险最高愿付低于混合费率，则不存在混合均衡。",
                    anchor = anchor1,
                ),
            ),
        )
    }

    @Test
    fun realDesktopWindowCompanionInterruptAndColdRestartResume() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val shotsDir = (System.getProperty("coach.w2b.liveShotsDir") ?: System.getenv("COACH_W2B_LIVE_SHOTS_DIR"))
            ?.takeIf { it.isNotBlank() }?.let(Path::of)?.also { Files.createDirectories(it) }

        val root = Files.createTempDirectory("coach-w2b-live-window-")
        try {
            val md = root.resolve("health-econ-live.md").also {
                Files.writeString(
                    it,
                    """
                    # Chapter 1 Asymmetric Information

                    When buyers hold private risk information, pooled insurance premiums exceed low-risk willingness to pay.

                    As low-risk buyers exit the pool, average claims rise and the market unravels toward higher prices.

                    # Chapter 2 Risk Pooling

                    Compulsory participation stabilizes average claim costs across heterogeneous households.
                    """.trimIndent(),
                )
            }
            val libDir = root.resolve("library")
            val library1 = TextbookLibrary(libDir)
            val book = library1.importBook(md)
            val group = ChapterCompanionGrouping.groupForSection(book, 0)
            assertNotNull(group)
            library1.saveChapterCompanion(book.id, group!!.chapterId, samplePack(book, group))

            val controller1 = TextbookController(library1)
            runBlocking {
                controller1.load()
                controller1.read()
            }

            // 1. Open real desktop ComposeWindow #1, open companion drawer, exercise all 5 modules, leave mid-draft
            val window1 = edt {
                ComposeWindow().apply {
                    title = "Coach W2-B Live Window Session 1"
                    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                    setBounds(
                        screen.x + 20,
                        screen.y + 20,
                        minOf(1440, (screen.width - 40).coerceAtLeast(800)),
                        minOf(900, (screen.height - 80).coerceAtLeast(600)),
                    )
                    setContent { WindowsTextbookHost(controller1) { null } }
                    isVisible = true
                }
            }
            val cachedFirstScreenMs: Double
            try {
                waitFor("reader ready", window1) {
                    node(window1, "textbook-reader") != null &&
                        edt {
                            activeSurfaces(window1).firstOrNull()
                                ?.let { it.layer.canvas.width > 0 && it.layer.canvas.height > 0 } == true
                        }
                }
                // Reveal immersive HUD via ComposeSceneMediator (works reliably on Windows without OS foreground)
                // and click `伴读`, falling back once to Tab or single-shot `L` without polling spam.
                val drawerOpenStart = System.nanoTime()
                revealHudViaMediator(window1)
                val hudOrDrawerAfterHover = waitUntilTrue(window1, timeoutSeconds = 3) {
                    node(window1, "immersive-companion-drawer") != null ||
                        node(window1, "immersive-companion-toggle") != null
                }
                if (!hudOrDrawerAfterHover) {
                    sendKeyViaMediator(window1, KeyEvent.VK_TAB)
                    waitUntilTrue(window1, timeoutSeconds = 3) {
                        node(window1, "immersive-companion-drawer") != null ||
                            node(window1, "immersive-companion-toggle") != null
                    }
                }
                if (node(window1, "immersive-companion-drawer") == null &&
                    node(window1, "immersive-companion-toggle") != null
                ) {
                    click(window1, "immersive-companion-toggle")
                }
                if (node(window1, "immersive-companion-drawer") == null) {
                    sendKeyViaMediator(window1, KeyEvent.VK_L, 'l')
                }
                waitFor("companion drawer visible", window1) {
                    node(window1, "immersive-companion-drawer") != null &&
                        node(window1, "companion-core-question") != null
                }
                cachedFirstScreenMs = (System.nanoTime() - drawerOpenStart) / 1_000_000.0
                assertTrue("Cached companion first-screen load must be <= 5000ms (was ${cachedFirstScreenMs}ms)", cachedFirstScreenMs <= 5_000.0)

                // Module 2: Pretest -> choose + mark guessed + check
                click(window1, "companion-mod-pretest")
                waitFor("pretest option", window1) { node(window1, "pretest-opt-0-0") != null }
                click(window1, "pretest-opt-0-0")
                click(window1, "pretest-guess-0")
                click(window1, "pretest-submit-0")
                waitFor("pretest feedback", window1) { node(window1, "pretest-feedback-0") != null }

                // Module 3: Derivation template
                click(window1, "companion-mod-derivation")
                waitFor("derivation card", window1) { node(window1, "derivation-card-0") != null }

                // Module 5: Exercise progressive hints -> open tier 1 & tier 2
                click(window1, "companion-mod-exercises")
                waitFor("exercise card", window1) { node(window1, "exercise-hint-card-0") != null }
                click(window1, "exercise-reveal-0")
                waitFor("hint 1 visible", window1) { node(window1, "exercise-hint1-0") != null }
                click(window1, "exercise-reveal-0")
                waitFor("hint 2 visible", window1) { node(window1, "exercise-hint2-0") != null }

                // Module 4: Optional practice -> pick MCQ + type unfinished calculation draft
                click(window1, "companion-mod-practice")
                waitFor("practice draft input", window1) { node(window1, "practice-draft-input-1") != null }
                click(window1, "practice-opt-0-0")
                setText(window1, "practice-draft-input-1", "Step 1: E[L] = 0.2*200 + 0.8*50")
                waitFor("draft persisted to SQLite", window1) {
                    library1.loadChapterPracticeDraft(book.id, group.chapterId)
                        ?.practiceTextDrafts?.get("prac-calc-2") == "Step 1: E[L] = 0.2*200 + 0.8*50"
                }
                shotsDir?.let { shot(window1, it.resolve("live-01-mid-practice.png")) }
                runBlocking {
                    controller1.flushPendingSaves()
                    controller1.back()
                }
            } finally {
                // Real window disposal (simulating mid-practice app close)
                edt { window1.dispose() }
            }

            // 2. Cold restart: fresh TextbookLibrary + fresh TextbookController + real ComposeWindow #2
            val library2 = TextbookLibrary(libDir)
            val controller2 = TextbookController(library2)
            runBlocking { controller2.load() }
            assertEquals(BookScreen.HOME, controller2.state.value.screen)
            assertEquals("PRACTICE", controller2.state.value.activePracticeDraft?.activeModule)

            val window2 = edt {
                ComposeWindow().apply {
                    title = "Coach W2-B Live Window Session 2"
                    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                    setBounds(
                        screen.x + 20,
                        screen.y + 20,
                        minOf(1440, (screen.width - 40).coerceAtLeast(800)),
                        minOf(900, (screen.height - 80).coerceAtLeast(600)),
                    )
                    setContent { WindowsTextbookHost(controller2) { null } }
                    isVisible = true
                }
            }
            val resumeMs: Double
            try {
                waitFor("home focus card with draft saved", window2) {
                    val meta = node(window2, "home-focus-meta")?.config?.getOrNull(SemanticsProperties.Text)
                        ?.joinToString("") { it.text }.orEmpty()
                    node(window2, "home-read") != null && meta.contains("练习草稿已保存")
                }
                shotsDir?.let { shot(window2, it.resolve("live-02-home-continue.png")) }

                val resumeStart = System.nanoTime()
                click(window2, "home-read")
                waitFor("exact practice draft resumed", window2) {
                    val input = node(window2, "practice-draft-input-1")
                    val editable = input?.config?.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
                    node(window2, "immersive-companion-drawer") != null &&
                        editable.contains("Step 1: E[L] = 0.2*200 + 0.8*50")
                }
                resumeMs = (System.nanoTime() - resumeStart) / 1_000_000.0
                shotsDir?.let { shot(window2, it.resolve("live-03-resumed-practice.png")) }

                // Verify tier-2 exercise hint also survived cold restart
                click(window2, "companion-mod-exercises")
                waitFor("hint 2 restored", window2) {
                    node(window2, "exercise-hint1-0") != null && node(window2, "exercise-hint2-0") != null
                }
                shotsDir?.let { shot(window2, it.resolve("live-04-resumed-hints.png")) }
                println("W2B_LIVE_WINDOW_METRICS={\"cachedFirstScreenMs\":$cachedFirstScreenMs,\"coldRestartResumeMs\":$resumeMs,\"realComposeWindow\":true}")
            } finally {
                edt { window2.dispose() }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun chapterOpenQuestionStaysWithItsChapterOnContinueAndNavigation() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-chapter-open-window-")
        try {
            val library = TextbookLibrary(root.resolve("library"), todayCardEnabled = true)
            val source = root.resolve("chapters.md")
            Files.writeString(source, listOf("Supply", "Demand").mapIndexed { i, title ->
                "# Chapter ${i + 1} $title\n\n$title curves describe how market prices affect the quantity traded."
            }.joinToString("\n\u000c\n"))
            val book = library.importBook(source)
            val chapters = book.lessons.indices.mapNotNull { ChapterCompanionGrouping.groupForSection(book, it) }
                .distinctBy { it.chapterId }
            assertEquals(2, chapters.size)
            val (first, second) = chapters
            fun question(group: ChapterSectionGroup): String {
                val block = group.sections.flatMap { it.blocks }.first { !it.heading }
                val points = (1..3).map { i ->
                    ChapterOpenPoint("p$i", "Point $i", block.id, block.page, block.text.take(10), block.start, block.start + 10)
                }
                return ChapterOpenJson.encodeQuestion(ChapterOpenQuestion("Explain ${group.chapterTitle}", points))
            }
            val old = ChapterPracticeDraft(
                bookId = book.id, tocNodeId = first.chapterId, page = first.firstPage, companionOpen = true,
                openQuestionJson = question(first), openAnswerDraft = "unfinished first chapter retry",
                openAttemptsJson = ChapterOpenJson.encodeAttempts(listOf(ChapterOpenAttempt(1, "first answer",
                    listOf(com.coach.domain.grade.ChapterOpenJudgement("p1", "ZERO", "first feedback", ""))))),
            )
            library.saveChapterPracticeDraft(book.id, first.chapterId, first.pageCount, old)
            library.save(book.copy(readingPage = second.firstPage))
            val controller = TextbookController(library)
            runBlocking { controller.load(); controller.openBook(book.id) }
            assertEquals(second.firstPage, controller.state.value.page)
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val explainer = object : BookExplainer(DesktopConnectionSettings(root.resolve("connection"), { null }), library) {
                override suspend fun generateChapterOpenQuestion(input: JsonObject): CourseServerCallResult {
                    requests += input.getValue("chapterId").jsonPrimitive.content
                    return CourseServerCallResult(Json.parseToJsonElement(question(second)).jsonObject, null)
                }
            }
            val window = edt {
                ComposeWindow().apply {
                    title = "Coach chapter open question"
                    setSize(1280, 820)
                    setContent {
                        val ui = controller.state.collectAsState().value
                        CoachTheme {
                            TextbookReader(ui, library, UnconnectedBookLearningSupport, null, remember { FocusRequester() },
                                onNoteSession = {}, onPage = { runBlocking { controller.page(it) } },
                                onBack = {}, onLearn = {}, explainProvider = explainer, resumeDraft = ui.activePracticeDraft,
                                onPracticeDraftChange = controller::saveChapterPracticeDraft)
                        }
                    }
                    isVisible = true
                }
            }
            try {
                fun hasText(value: String) = edt {
                    nodes(window).any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value } }
                }
                waitFor("second chapter question on reopen", window) {
                    check(!hasText("Explain ${first.chapterTitle}")) { "Continue showed the previous chapter's question" }
                    hasText("Explain ${second.chapterTitle}")
                }
                assertTrue(node(window, "chapter-open-attempt-0") == null)
                setText(window, "chapter-open-input", "second chapter draft")
                waitFor("second answer saved", window) {
                    library.loadChapterPracticeDraft(book.id, second.chapterId)?.openAnswerDraft == "second chapter draft"
                }
                sendKeyViaMediator(window, KeyEvent.VK_T, 't')
                click(window, "toc-item-0")
                waitFor("first chapter question and grade", window) {
                    hasText("Explain ${first.chapterTitle}") && node(window, "chapter-open-attempt-0") != null
                }
                fun input() = node(window, "chapter-open-input")?.config?.getOrNull(SemanticsProperties.EditableText)?.text
                assertEquals(old.openAnswerDraft, input())
                edt {
                    val surface = activeSurfaces(window).first()
                    val canvas = surface.layer.canvas
                    val wheel = MouseWheelEvent(canvas, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0,
                        canvas.width / 4, canvas.height / 2, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1)
                    invokeDeclared(surface.mediator, "onMouseWheelEvent", MouseWheelEvent::class.java, wheel)
                }
                waitFor("second chapter draft on return", window) {
                    hasText("Explain ${second.chapterTitle}") && input() == "second chapter draft"
                }
                assertTrue(node(window, "chapter-open-attempt-0") == null)
                assertEquals(listOf(second.chapterId), requests)
            } finally {
                edt { window.dispose() }
                runBlocking { controller.flushPendingSaves() }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun directoryRestoresEachSavedQuestionAndRetriesOnlyItsRemainingPoints() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-directory-window-")
        val directory = root.resolve("library")
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val grades = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val labels = listOf("未作答", "待补读", "已完成")
        try {
            val library = TextbookLibrary(directory)
            BookHudPreferenceStore(directory).setPinned(true)
            val books = listOf("11", "12").mapIndexed { bookIndex, name ->
                val fixture = System.getenv("COACH_TOC_BOOKS")?.let { Path.of(it, "book-$name.md") }
                    ?: root.resolve("book-$name.md").also { path ->
                        Files.writeString(path, (1..4).joinToString("\n\u000c\n") { i ->
                            "# Chapter $i\n\nBook $name chapter $i explains a different example in this series."
                        })
                    }
                val book = library.importBook(fixture)
                StudyModeStore.save(library, BookStudyPreference(bookId = book.id, userLocked = true))
                val chapters = BookChapterResolver.chapters(book).filter { it.sectionIndices.isNotEmpty() }.take(3)
                assertEquals(3, chapters.size)
                chapters.forEachIndexed { i, chapter ->
                    val block = chapter.sectionIndices.flatMap { book.lessons[it].blocks }.first { !it.heading && it.text.length >= 5 }
                    val points = (1..3).map { id -> ChapterOpenPoint("p$id", "Point $name-$i-$id", block.id, block.page,
                        block.text.take(5), block.start, block.start + 5) }
                    val state = (bookIndex + i) % 3
                    val attempts = if (state == 0) emptyList() else listOf(ChapterOpenAttempt(1, "Initial answer",
                        points.map { point ->
                            val verdict = if (state == 1 && point.id == "p3") "PARTIAL" else "FULL"
                            com.coach.domain.grade.ChapterOpenJudgement(point.id, verdict, "", "")
                        }))
                    val draft = ChapterPracticeDraft(book.id, chapter.tocNodeId, chapter.firstPage,
                        openQuestionJson = ChapterOpenJson.encodeQuestion(ChapterOpenQuestion("Question $name-$i", points)),
                        openAttemptsJson = ChapterOpenJson.encodeAttempts(attempts))
                    library.saveChapterPracticeDraft(book.id, chapter.tocNodeId, chapter.pagesTotal, draft)
                }
                book to chapters
            }
            for (round in 0..1) {
                val reopened = TextbookLibrary(directory)
                val controller = TextbookController(reopened)
                runBlocking { controller.load(); controller.openBook(books.first().first.id) }
                val explainer = object : BookExplainer(DesktopConnectionSettings(root.resolve("connection"), { null }), reopened) {
                    override suspend fun generateChapterOpenQuestion(input: JsonObject): CourseServerCallResult {
                        requests.incrementAndGet()
                        return CourseServerCallResult(null, "Unexpected generation")
                    }
                    override suspend fun gradeAndDiagnosePractice(input: JsonObject): PracticeGradeDiagnoseResult {
                        grades += input
                        return PracticeGradeDiagnoseResult.Ready(PracticeGradeDiagnoseResponse(
                            rubricItems = listOf(PracticeRubricItemGrade("p3", "FULL"))))
                    }
                }
                val displayedBook = java.util.concurrent.atomic.AtomicReference<String>()
                val window = edt {
                    ComposeWindow().apply {
                        setSize(1280, 820)
                        setContent {
                            val ui = controller.state.collectAsState().value
                            CoachTheme(dark = round == 1) {
                                androidx.compose.runtime.SideEffect { displayedBook.set(ui.book?.id) }
                                TextbookReader(ui, reopened, UnconnectedBookLearningSupport, null, remember { FocusRequester() },
                                    onNoteSession = {}, onPage = { runBlocking { controller.page(it) } },
                                    onBack = {}, onLearn = {}, explainProvider = explainer, resumeDraft = ui.activePracticeDraft,
                                    onPracticeDraftChange = controller::saveChapterPracticeDraft)
                            }
                        }
                        isVisible = true
                    }
                }
                try {
                    fun hasText(text: String) = edt {
                        nodes(window).any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
                    }
                    fun openDirectory(bookId: String) {
                        waitFor("reader ready", window) {
                            displayedBook.get() == bookId && node(window, "chapter-question-close") == null &&
                                node(window, "v7-directory-drawer") == null
                        }
                        click(window, "v7-directory-toggle")
                        waitFor("directory", window) { node(window, "v7-directory-drawer") != null }
                    }
                    books.forEachIndexed { bookIndex, (book, chapters) ->
                        if (bookIndex > 0) runBlocking { controller.openBook(book.id) }
                        val name = if (bookIndex == 0) "11" else "12"
                        fun checkRows(retried: Boolean) {
                            chapters.forEachIndexed { i, chapter ->
                                val row = book.tocNodes.indexOfFirst { it.id == chapter.tocNodeId }
                                val label = if (retried && bookIndex == 0 && i == 1) "已完成" else labels[(bookIndex + i) % 3]
                                waitFor("book $name row $i = $label", window) {
                                    node(window, "toc-question-$row")?.config?.getOrNull(SemanticsProperties.Text)
                                        ?.singleOrNull()?.text == label
                                }
                            }
                        }
                        chapters.forEachIndexed { i, chapter ->
                            openDirectory(book.id)
                            checkRows(round == 1 && bookIndex == 0 && i > 1)
                            val row = book.tocNodes.indexOfFirst { it.id == chapter.tocNodeId }
                            if (bookIndex == 0 && i == 0) {
                                System.getenv("COACH_W2B_LIVE_SHOTS_DIR")?.let {
                                    shot(window, Path.of(it, "directory-$round.png"))
                                }
                            }
                            click(window, "toc-question-$row")
                            waitFor("correct question", window) { hasText("Question $name-$i") }
                            if ((bookIndex + i) % 3 == 1) {
                                waitFor("remaining claim", window) { hasText("Point $name-$i-3") }
                                if (round == 1 && bookIndex == 0) {
                                    setText(window, "chapter-open-input", "Supplement")
                                    click(window, "chapter-open-submit")
                                    waitFor("retry recorded", window) { node(window, "chapter-open-attempt-1") != null }
                                }
                            }
                            click(window, "chapter-question-close")
                        }
                        // Keep the companion open while browsing into a chapter with no saved question.
                        val emptyChapter = BookChapterResolver.chapters(book).firstOrNull {
                            it.sectionIndices.isNotEmpty() && it !in chapters
                        }
                        if (round == 0 && emptyChapter != null) {
                            click(window, "immersive-companion-toggle")
                            waitFor("existing question in companion", window) { node(window, "chapter-open-card") != null }
                            openDirectory(book.id)
                            val row = book.tocNodes.indexOfFirst { it.id == emptyChapter.tocNodeId }
                            assertTrue(node(window, "toc-question-$row") == null)
                            click(window, "toc-item-$row")
                            waitFor("generation awaits an explicit request", window) { hasText("这一章的开放题还没准备好。") }
                            click(window, "companion-close")
                            openDirectory(book.id)
                            val lastSaved = book.tocNodes.indexOfFirst { it.id == chapters.last().tocNodeId }
                            click(window, "toc-item-$lastSaved")
                        }
                    }
                } finally {
                    edt { window.dispose() }
                    runBlocking { controller.flushPendingSaves() }
                }
            }
            assertEquals(0, requests.get())
            assertEquals(1, grades.size)
            assertEquals(books.first().second[1].tocNodeId, grades.single().getValue("chapterId").jsonPrimitive.content)
            assertEquals("""["p3"]""", grades.single().getValue("retryPointIds").toString())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun nodes(window: ComposeWindow): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        val owners = window.semanticsOwners + ownedDialogs(window).flatMap { it.semanticsOwners }
        return owners.flatMap { walk(it.unmergedRootSemanticsNode) }
    }

    private fun ownedDialogs(window: java.awt.Window): List<ComposeDialog> =
        window.ownedWindows.filter { it.isVisible }.flatMap { listOfNotNull(it as? ComposeDialog) + ownedDialogs(it) }

    private fun node(window: ComposeWindow, tag: String): SemanticsNode? =
        edt { nodes(window).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag } }

    private data class LiveSurface(val layer: SkiaLayer, val mediator: Any, val focusable: Boolean)

    private fun reflectField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("${target.javaClass.name}.$name")
    }

    private fun invokeDeclared(target: Any, name: String, paramType: Class<*>, arg: Any): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val m = cls.getDeclaredMethod(name, paramType)
                m.isAccessible = true
                return m.invoke(target, arg)
            } catch (_: NoSuchMethodException) {
                cls = cls.superclass
            }
        }
        throw NoSuchMethodException("${target.javaClass.name}.$name(${paramType.name})")
    }

    private fun collectSkiaLayers(c: Component): List<SkiaLayer> {
        val res = mutableListOf<SkiaLayer>()
        if (c is SkiaLayer && c.isShowing) res += c
        if (c is Container) {
            for (ch in c.components) res += collectSkiaLayers(ch)
        }
        return res
    }

    private fun activeSurfaces(window: ComposeWindow): List<LiveSurface> {
        val panel = reflectField(window, "composePanel") ?: return emptyList()
        val getContainer = panel.javaClass.getDeclaredMethod("getComposeContainer").apply { isAccessible = true }
        val container = getContainer.invoke(panel) ?: return emptyList()
        val out = mutableListOf<LiveSurface>()
        fun addFor(mediator: Any?, focusable: Boolean) {
            if (mediator == null) return
            val comp = mediator.javaClass.getMethod("getContentComponent").invoke(mediator) as? Component ?: return
            for (layer in collectSkiaLayers(comp)) {
                out += LiveSurface(layer, mediator, focusable)
            }
        }
        addFor(reflectField(container, "mediator"), true)
        val layers = (reflectField(container, "layers") as? List<*>).orEmpty()
        for (layer in layers) {
            if (layer == null) continue
            val mediator = layer.javaClass.getDeclaredMethod("getMediator").apply { isAccessible = true }.invoke(layer)
            val focusable = layer.javaClass.getMethod("getFocusable").invoke(layer) as Boolean
            addFor(mediator, focusable)
        }
        return out
    }

    private fun takeLogicalFocus(mediator: Any) {
        val manager = mediator.javaClass.getMethod("getFocusManager").invoke(mediator)
        val hasFocus = manager.javaClass.getMethod("getHasFocus").invoke(manager) as Boolean
        if (hasFocus) return
        val companion = Class.forName("androidx.compose.ui.focus.FocusDirection").getField("Companion").get(null)
        val enter = companion.javaClass.methods.first { it.name.startsWith("getEnter-") }.invoke(companion)
        val take = manager.javaClass.methods.first { it.name.startsWith("takeFocus-") }
        take.invoke(manager, enter)
    }

    private fun allAwtTargets(window: ComposeWindow): List<Component> {
        val out = mutableListOf<Component>()
        fun walk(c: Component) {
            out += c
            if (c is Container) {
                for (child in c.components) walk(child)
            }
        }
        walk(window.contentPane)
        return out.reversed() // deepest child (SkiaLayer / canvas) first
    }

    private fun revealHudViaMediator(window: ComposeWindow) {
        edt {
            val main = activeSurfaces(window).firstOrNull()
            if (main != null) {
                runCatching { takeLogicalFocus(main.mediator) }
                val lx = (main.layer.canvas.width / 2).coerceAtLeast(10)
                val ly = 8
                val now = System.currentTimeMillis()
                invokeDeclared(
                    main.mediator,
                    "onMouseEvent",
                    MouseEvent::class.java,
                    MouseEvent(main.layer.canvas, MouseEvent.MOUSE_ENTERED, now, 0, lx, ly, 0, false, MouseEvent.NOBUTTON),
                )
                invokeDeclared(
                    main.mediator,
                    "onMouseEvent",
                    MouseEvent::class.java,
                    MouseEvent(main.layer.canvas, MouseEvent.MOUSE_MOVED, now + 1, 0, lx, ly, 0, false, MouseEvent.NOBUTTON),
                )
            } else {
                val now = System.currentTimeMillis()
                for (target in allAwtTargets(window)) {
                    target.dispatchEvent(MouseEvent(target, MouseEvent.MOUSE_ENTERED, now, 0, 700, 10, 0, false))
                    target.dispatchEvent(MouseEvent(target, MouseEvent.MOUSE_MOVED, now + 1, 0, 700, 10, 0, false))
                }
            }
            runCatching { window.renderImmediately() }
        }
        Thread.sleep(150)
    }

    private fun sendKeyViaMediator(window: ComposeWindow, keyCode: Int, keyChar: Char = KeyEvent.CHAR_UNDEFINED) {
        edt {
            val surfaces = activeSurfaces(window)
            val target = surfaces.lastOrNull { it.focusable } ?: surfaces.firstOrNull()
            val now = System.currentTimeMillis()
            if (target != null) {
                runCatching { takeLogicalFocus(target.mediator) }
                invokeDeclared(
                    target.mediator,
                    "onKeyEvent",
                    KeyEvent::class.java,
                    KeyEvent(target.layer.canvas, KeyEvent.KEY_PRESSED, now, 0, keyCode, keyChar),
                )
                invokeDeclared(
                    target.mediator,
                    "onKeyEvent",
                    KeyEvent::class.java,
                    KeyEvent(target.layer.canvas, KeyEvent.KEY_RELEASED, now + 1, 0, keyCode, keyChar),
                )
            } else {
                for (c in allAwtTargets(window)) {
                    c.dispatchEvent(KeyEvent(c, KeyEvent.KEY_PRESSED, now, 0, keyCode, keyChar))
                    c.dispatchEvent(KeyEvent(c, KeyEvent.KEY_RELEASED, now + 1, 0, keyCode, keyChar))
                }
            }
            runCatching { window.renderImmediately() }
        }
        Thread.sleep(120)
    }

    private fun diagState(window: ComposeWindow): String = runCatching {
        edt {
            val surfaces = runCatching { activeSurfaces(window) }.getOrDefault(emptyList())
            val firstCanvas = surfaces.firstOrNull()?.layer?.canvas?.let { "${it.width}x${it.height}" } ?: "none"
            val tags = nodes(window).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.distinct().take(40)
            "surfaces=${surfaces.size},canvas=$firstCanvas,focused=${window.isFocused},tags=$tags"
        }
    }.getOrElse { "diagError=${it.message}" }

    private fun click(window: ComposeWindow, tag: String) {
        waitFor(tag, window) { node(window, tag) != null }
        edt {
            val target = requireNotNull(node(window, tag)) { "Missing node $tag" }
            assertTrue("Click failed on $tag", target.config[SemanticsActions.OnClick].action!!.invoke())
            runCatching { window.renderImmediately() }
        }
        Thread.sleep(30)
    }

    private fun setText(window: ComposeWindow, tag: String, value: String) {
        waitFor(tag, window) { node(window, tag) != null }
        edt {
            val target = requireNotNull(node(window, tag)) { "Missing text field $tag" }
            assertTrue("SetText failed on $tag", target.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
            runCatching { window.renderImmediately() }
        }
        Thread.sleep(30)
    }

    private fun shot(window: ComposeWindow, target: Path) {
        Thread.sleep(200)
        edt {
            window.renderImmediately()
            VerifyHooks.capture(window, target.toFile())
        }
    }

    private fun waitUntilTrue(
        window: ComposeWindow? = null,
        timeoutSeconds: Long = 3,
        pollMs: Long = 40,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        while (true) {
            if (window != null) {
                edt { runCatching { window.renderImmediately() } }
            }
            if (condition()) return true
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(pollMs)
        }
    }

    private fun waitFor(
        label: String,
        window: ComposeWindow? = null,
        timeoutSeconds: Long = 20,
        pollMs: Long = 40,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        while (true) {
            if (window != null) {
                edt { runCatching { window.renderImmediately() } }
            }
            if (condition()) return
            check(System.nanoTime() < deadline) {
                val diag = window?.let { "; diag=${diagState(it)}" }.orEmpty()
                "Timed out waiting for: $label$diag"
            }
            Thread.sleep(pollMs)
        }
    }

    private fun <T> edt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
}
