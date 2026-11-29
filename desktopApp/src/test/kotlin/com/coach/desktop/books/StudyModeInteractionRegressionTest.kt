package com.coach.desktop.books

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.coach.client.PairedCredentials
import com.coach.desktop.DesktopConnectionSettings
import com.coach.desktop.DesktopIdentity
import com.coach.desktop.WindowsTextbookHost
import com.coach.ui.CoachTheme
import com.coach.ui.v7.LocalV7ReducedMotion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StudyModeInteractionRegressionTest {

    @AfterTest
    fun resetConnectivityAfter() {
        CoachConnectivityRegistry.resetForTests()
    }

    /**
     * Wait for async `PageExplanation` IO work above the map surface to finish and for the target
     * node's bounds to settle before scrolling and clicking, preventing mid-click layout shifts
     * from cancelling Compose `clickable` gestures.
     */
    private fun ComposeUiTest.clickAfterCompanionSettle(tag: String) {
        var stableBounds: androidx.compose.ui.geometry.Rect? = null
        waitUntil(timeoutMillis = 10_000) {
            val loadingDone = onAllNodesWithText("正在讲解这一页…").fetchSemanticsNodes().isEmpty() &&
                onAllNodesWithText("正在打开讲解…").fetchSemanticsNodes().isEmpty()
            val node = runCatching { onNodeWithTag(tag).fetchSemanticsNode() }.getOrNull()
            if (!loadingDone || node == null) {
                stableBounds = null
                return@waitUntil false
            }
            val currentBounds = node.boundsInRoot
            val settled = stableBounds == currentBounds
            stableBounds = currentBounds
            settled
        }
        waitForIdle()
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private open class FakeStudyExplainer(
        home: Path,
        library: TextbookLibrary,
        private val onModeFetch: suspend (
            bookId: String,
            mode: String,
            input: JsonObject,
            onProgress: (chars: Int, firstTokenMs: Long?, delta: String) -> Unit,
        ) -> CourseServerCallResult = { _, _, _, _ -> CourseServerCallResult(null, "offline") },
    ) : BookExplainer(DesktopConnectionSettings(home = home, environment = { null }), library) {
        init {
            identity = DesktopIdentity("http://127.0.0.1:1", PairedCredentials("dev-test", "tok-test"))
            loaded = true
            revoked = false
        }

        override fun unifiedUploadClient(): UnifiedBookRemoteClient? = null

        override suspend fun load() {
            loaded = true
        }

        override suspend fun generateChapterOpenQuestion(input: JsonObject): CourseServerCallResult =
            CourseServerCallResult(null, "skip open question", ExplainTrouble.Other)

        override suspend fun fetchChapterCompanion(
            requestJson: JsonObject,
            blocks: List<SourceBlock>,
        ): ChapterCompanionFetchResult = ChapterCompanionFetchResult.Failed("skip legacy", ExplainTrouble.Other)

        override suspend fun fetchStudyModePack(
            bookId: String,
            mode: String,
            input: JsonObject,
            onBusy: (String) -> Unit,
            onProgress: (chars: Int, firstTokenMs: Long?, delta: String) -> Unit,
        ): CourseServerCallResult = onModeFetch(bookId, mode, input, onProgress)
    }

    private fun seed24ChapterLibrary(root: Path): Triple<TextbookLibrary, Textbook, ChapterSectionGroup> {
        val libDir = Files.createDirectories(root.resolve("lib"))
        val library = TextbookLibrary(libDir)
        library.catalog()
        val pages = (1..620).map { p ->
            BookPage(number = p, text = "Page $p synthetic health economics adverse selection and risk pooling.")
        }
        val lessons = buildList {
            for (ch in 1..24) {
                val p = 10 + (ch - 1) * 24
                add(
                    BookLesson(
                        id = "ch-$ch-1",
                        title = "$ch.1 Core Model $ch",
                        blocks = listOf(
                            SourceBlock("c-$ch-1h", p, 0, 14, true, "$ch.1 Core Model $ch"),
                            SourceBlock("c-$ch-1b", p + 2, 15, 70, false, "Adverse selection model chapter $ch section 1."),
                        ),
                    ),
                )
                add(
                    BookLesson(
                        id = "ch-$ch-2",
                        title = "$ch.2 Empirical Evidence $ch",
                        blocks = listOf(
                            SourceBlock("c-$ch-2h", p + 11, 0, 18, true, "$ch.2 Empirical Evidence $ch"),
                            SourceBlock("c-$ch-2b", p + 12, 19, 80, false, "Empirical insurance demand elasticity in chapter $ch."),
                        ),
                    ),
                )
            }
        }
        DriverManager.getConnection("jdbc:sqlite:${libDir.resolve("library.sqlite")}").use { db ->
            db.createStatement().use { st ->
                st.execute("INSERT OR REPLACE INTO books(id, title, format, reading_page, touched) VALUES('bk-24', 'Health Economics', 'pdf', 178, 1000)")
            }
        }
        val chapters = (1..24).map { chapter ->
            val start = 10 + (chapter - 1) * 24
            BookTocNode("ch-$chapter", null, chapter - 1, 1, TocNodeKind.CHAPTER, chapter.toString(),
                "Chapter $chapter", start, if (chapter == 24) pages.last().number else start + 23,
                source = HeadingSource.PDF_OUTLINE)
        }
        val structure = BookStructure(pageRoles = emptyMap(), sections = emptyList(), source = "PDF_OUTLINE", tocNodes = chapters).apply {
            resolvedLessons = lessons
        }
        val book = Textbook(
            id = "bk-24",
            title = "Health Economics",
            format = "pdf",
            pages = pages,
            readingPage = 178,
            structure = structure,
        )
        val ch8FirstLessonIdx = lessons.indexOfFirst { it.id == "ch-8-1" }
        val ch8Group = ChapterCompanionGrouping.groupForSection(book, ch8FirstLessonIdx)!!
        return Triple(library, book, ch8Group)
    }

    @Test
    fun originalOnlySuppressesAutomaticRequestsOnOpenAndAfterChangingDetail() {
        val root = Files.createTempDirectory("original-only-companion-")
        try {
            val (library, book, group) = seed24ChapterLibrary(root)
            val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val explainer = object : FakeStudyExplainer(root, library, { _, _, _, _ ->
                calls.add("mode")
                CourseServerCallResult(null, "offline")
            }) {
                init { loaded = false }
                override suspend fun load() { calls.add("load"); super.load() }
                override suspend fun explainLessonWithStance(blocks: List<SourceBlock>, bookPages: Int, stanceRequest: ExplainStanceRequest?, requestId: String): ExplainResult {
                    calls.add("page")
                    return super.explainLessonWithStance(blocks, bookPages, stanceRequest, requestId)
                }
                override suspend fun fetchChapterCompanion(requestJson: JsonObject, blocks: List<SourceBlock>): ChapterCompanionFetchResult {
                    calls.add("chapter")
                    return super.fetchChapterCompanion(requestJson, blocks)
                }
            }
            val section = book.lessons.indexOfFirst { it.id == group.sections.first().id }
            var pref by mutableStateOf(BookStudyPreference(book.id, BookStudyMode.BOOK_MAP, detailLevel = ExplainDetailLevel.ORIGINAL_ONLY))
            var open by mutableStateOf(true)
            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true) {
                            if (open) SingleBookCompanionPanel(
                                book = book, currentPage = group.firstPage, currentSectionIndex = section,
                                explainer = explainer, library = library, studyPreference = pref,
                                draft = ChapterPracticeDraft(bookId = book.id, tocNodeId = group.chapterId, page = group.firstPage),
                                onDraftChange = {}, onOpenAnchor = {}, onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {}, onOpenLogin = {},
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("mode-surface-BOOK_MAP").assertExists()
                assertTrue(calls.isEmpty(), calls.toString())
                pref = pref.copy(detailLevel = ExplainDetailLevel.BRIEF)
                waitUntil(timeoutMillis = 5_000) { "page" in calls && "load" in calls }
                assertTrue("mode" !in calls, "BOOK_MAP must not auto-spend streaming mode quota: $calls")
                onNodeWithTag("book-map-v2-generate").assertExists()
                // "page" is recorded when the request starts; the error text is composed after it fails.
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("page-explanation-error").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithTag("page-explanation-error").assertTextContains("段落位置无法核对", substring = true)
                pref = pref.copy(mode = BookStudyMode.DIAGNOSTIC_SKIP)
                waitUntil(timeoutMillis = 5_000) { "mode" in calls }
                val before = calls.toList()
                pref = pref.copy(detailLevel = ExplainDetailLevel.ORIGINAL_ONLY)
                waitForIdle()
                open = false
                waitForIdle()
                pref = pref.copy(mode = BookStudyMode.READ_THROUGH)
                open = true
                waitForIdle()
                onNodeWithText("只看原文 · 可以在学法中调整讲解详略。").assertExists()
                assertEquals(before, calls.toList())
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun questionDrivenDoesNotTriggerRequestPerKeystrokeOnlyOnSubmit() {
        val root = Files.createTempDirectory("qdriven-debounce-")
        try {
            val (library, book, _) = seed24ChapterLibrary(root)
            val ch8FirstIdx = book.lessons.indexOfFirst { it.id == "ch-8-1" }
            val requests = mutableListOf<String>()
            val explainer = FakeStudyExplainer(root, library) { _, mode, input, _ ->
                if (mode == "QUESTION_DRIVEN") {
                    val q = input["inquiryQuestion"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    requests += q
                    val packJson = """{"questionFocus":"$q","directConclusion":"Direct evidence for $q","evidenceHits":[{"hitId":"h1","bodyJumpPage":178,"quoteAnchor":"Adverse selection model chapter 8 section 1","howItAnswersQuestion":"Shows mechanism","limitOrCounterpoint":"Static setting"}],"argumentationScaffold":["Point 1"],"antiGhostwriteNotice":"Outline only"}"""
                    val obj = kotlinx.serialization.json.Json.parseToJsonElement(packJson) as JsonObject
                    CourseServerCallResult(obj, null)
                } else {
                    CourseServerCallResult(buildJsonObject { }, null)
                }
            }

            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                var pref by mutableStateOf(
                    BookStudyPreference(
                        bookId = book.id,
                        mode = BookStudyMode.QUESTION_DRIVEN,
                        userLocked = true,
                        detailLevel = ExplainDetailLevel.DETAILED,
                        explainLang = ExplainLanguage.BILINGUAL,
                        inquiryQuestion = "",
                    ),
                )
                var draft by mutableStateOf(ChapterPracticeDraft(bookId = book.id, tocNodeId = "ch-8-1", page = 178))

                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            SingleBookCompanionPanel(
                                book = book,
                                currentPage = 178,
                                currentSectionIndex = ch8FirstIdx,
                                explainer = explainer,
                                library = library,
                                draft = draft,
                                onDraftChange = { draft = it },
                                onOpenAnchor = {},
                                studyPreference = pref,
                                onUpdateStudyPreference = { next, _ -> pref = next },
                                onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {},
                                onOpenLogin = {},
                            )
                        }
                    }
                }
                waitForIdle()
                assertTrue(requests.isEmpty())

                onNodeWithTag("question-driven-input").performClick()
                for (ch in listOf("a", "b", "c", "d", "e")) {
                    onNodeWithTag("question-driven-input").performTextInput(ch)
                    waitForIdle()
                }
                assertEquals(emptyList(), requests, "Typing abc/abcd/abcde must not fire online requests per keystroke")
                onNodeWithTag("question-driven-pending-hint").assertIsDisplayed()

                onNodeWithTag("question-driven-submit").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { requests.size == 1 }
                waitForIdle()
                assertEquals(listOf("abcde"), requests)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun bookMapBatchSectionClickJumpsToRealChapterPageNeverPageOne() {
        val root = Files.createTempDirectory("batch-sec-page-")
        try {
            val (library, book, _) = seed24ChapterLibrary(root)
            val ch8FirstIdx = book.lessons.indexOfFirst { it.id == "ch-8-1" }
            val legacyBatchChapterJson = """{"chapterNum":8,"chapterTitle":"8.1 Core Model 8","oneLiner":"第八章核心结论","coreClaims":[{"claim":"核心论断","importance":"CORE","pdfPage":178,"quoteAnchor":"Adverse selection model chapter 8 section 1"}],"sections":[{"sectionTitle":"8.1 Core Model 8","summary":"基础定义","skipUnlessExam":false},{"sectionTitle":"8.2 Empirical Evidence 8","summary":"实证检验","skipUnlessExam":false,"pdfPage":1}]}"""
            StudyModeStore.saveModePackJson(
                library = library,
                bookId = book.id,
                chapterNum = 8,
                mode = BookStudyMode.BOOK_MAP,
                detailLevel = ExplainDetailLevel.BRIEF,
                explainLang = ExplainLanguage.BILINGUAL,
                inquiryQuestion = "",
                packJson = legacyBatchChapterJson,
            )

            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                var pref by mutableStateOf(
                    BookStudyPreference(
                        bookId = book.id,
                        mode = BookStudyMode.BOOK_MAP,
                        userLocked = true,
                        detailLevel = ExplainDetailLevel.BRIEF,
                        explainLang = ExplainLanguage.BILINGUAL,
                    ),
                )
                var jumpedPage by mutableStateOf(-1)
                val explainer = FakeStudyExplainer(root, library)

                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            SingleBookCompanionPanel(
                                book = book,
                                currentPage = 178,
                                currentSectionIndex = ch8FirstIdx,
                                explainer = explainer,
                                library = library,
                                draft = ChapterPracticeDraft(bookId = book.id, tocNodeId = "ch-8-1", page = 178),
                                onDraftChange = {},
                                onOpenAnchor = { jumpedPage = it.pdfPage },
                                studyPreference = pref,
                                onUpdateStudyPreference = { next, _ -> pref = next },
                                onJumpPage = { jumpedPage = it },
                                onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {},
                                onOpenLogin = {},
                            )
                        }
                    }
                }
                clickAfterCompanionSettle("book-map-section-0")
                assertEquals(178, jumpedPage, "Missing pdfPage in batch section must resolve to section p.178, never p.1")

                clickAfterCompanionSettle("book-map-section-1")
                assertEquals(189, jumpedPage, "Section 8.2 must jump to its real start page p.189, never p.1")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun streamingDeltaRendersProgressivelyBeforePackCompletes() {
        val root = Files.createTempDirectory("stream-delta-ui-")
        try {
            val (library, book, _) = seed24ChapterLibrary(root)
            val ch8FirstIdx = book.lessons.indexOfFirst { it.id == "ch-8-1" }
            val finishGate = CompletableDeferred<CourseServerCallResult>()
            val explainer = FakeStudyExplainer(root, library) { _, mode, _, onProgress ->
                assertEquals("READ_THROUGH", mode)
                onProgress(48, 120L, """{"learningArc":"本章主线：逆向选择引发市场失灵"""")
                onProgress(160, null, ""","sections":[{"sectionId":"ch-8-1","title":"8.1 柠檬市场","pdfPage":178,"plainExplanation":"好车逐层退出市场"""")
                finishGate.await()
            }

            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                val pref = BookStudyPreference(
                    bookId = book.id,
                    mode = BookStudyMode.READ_THROUGH,
                    userLocked = true,
                    detailLevel = ExplainDetailLevel.DETAILED,
                    explainLang = ExplainLanguage.BILINGUAL,
                )
                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            SingleBookCompanionPanel(
                                book = book,
                                currentPage = 178,
                                currentSectionIndex = ch8FirstIdx,
                                explainer = explainer,
                                library = library,
                                draft = ChapterPracticeDraft(bookId = book.id, tocNodeId = "ch-8-1", page = 178),
                                onDraftChange = {},
                                onOpenAnchor = {},
                                studyPreference = pref,
                                onUpdateStudyPreference = { _, _ -> },
                                onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {},
                                onOpenLogin = {},
                            )
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) {
                    runCatching {
                        onNodeWithTag("mode-streaming-preview").assertTextContains("好车逐层退出市场", substring = true)
                    }.isSuccess
                }
                onNodeWithTag("mode-streaming-preview").assertTextContains("本章主线：逆向选择引发市场失灵", substring = true)

                val finalJson = """{"learningArc":"本章主线：逆向选择引发市场失灵","sections":[{"sectionId":"ch-8-1","title":"8.1 柠檬市场","pdfPage":178,"quoteAnchor":"Adverse selection model chapter 8 section 1","keyConcept":"逆向选择","plainExplanation":"好车逐层退出市场导致均衡萎缩"}]}"""
                finishGate.complete(CourseServerCallResult(kotlinx.serialization.json.Json.parseToJsonElement(finalJson) as JsonObject, null))
                waitUntil(timeoutMillis = 5_000) {
                    runCatching { onNodeWithTag("live-read-through-card").assertIsDisplayed() }.isSuccess
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun onlineDiagnosticSkipAndProblemDrivenPersistAcrossModeSwitchAndRestart() {
        val root = Files.createTempDirectory("online-state-persist-")
        try {
            val (library, book, ch8Group) = seed24ChapterLibrary(root)
            val ch8FirstIdx = book.lessons.indexOfFirst { it.id == "ch-8-1" }
            val diagJson = """{"skipPolicy":"Pass gate to skip section 8.1","diagnosticGates":[{"gateId":"g1","sectionTitle":"8.1 Core Model 8","targetConcept":"Adverse selection","questionType":"CONCEPT_CHECK","questionPrompt":"Who exits first?","options":["Low-risk buyers","High-risk buyers"],"correctIndex":0,"passSkipNote":"Skip 8.1","missRemediation":"Review p.178","missJumpPdfPage":178,"quoteAnchor":"Adverse selection model chapter 8 section 1"}]}"""
            val probJson = """{"strategyNote":"Attempt Ex 8.1 first","problems":[{"problemId":"p1","title":"Ex 8.1","exercisePdfPage":189,"exerciseQuoteAnchor":"Empirical insurance demand elasticity in chapter 8","attemptPrompt":"Set up indifference condition","scaffoldingHints":["Step 1: Compute pooled premium","Step 2: Compare willingness to pay"],"keyDerivationCheck":"E[L] = q*L_H + (1-q)*L_L","bodyPdfPage":178,"quoteAnchor":"Adverse selection model chapter 8 section 1","answerOutline":["Compare actuarially fair rates"]}]}"""
            val mapJson = """{"oneLiner":"Chapter 8 map","sections":[]}"""
            StudyModeStore.saveModePackJson(library, book.id, 8, BookStudyMode.DIAGNOSTIC_SKIP, ExplainDetailLevel.DETAILED, ExplainLanguage.BILINGUAL, "", diagJson)
            StudyModeStore.saveModePackJson(library, book.id, 8, BookStudyMode.PROBLEM_DRIVEN, ExplainDetailLevel.DETAILED, ExplainLanguage.BILINGUAL, "", probJson)
            StudyModeStore.saveModePackJson(library, book.id, 8, BookStudyMode.BOOK_MAP, ExplainDetailLevel.DETAILED, ExplainLanguage.BILINGUAL, "", mapJson)

            val explainer = FakeStudyExplainer(root, library)

            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                var showPanel by mutableStateOf(true)
                var pref by mutableStateOf(
                    BookStudyPreference(
                        bookId = book.id,
                        mode = BookStudyMode.DIAGNOSTIC_SKIP,
                        userLocked = true,
                        detailLevel = ExplainDetailLevel.DETAILED,
                        explainLang = ExplainLanguage.BILINGUAL,
                    ),
                )
                var draft by mutableStateOf(ChapterPracticeDraft(bookId = book.id, tocNodeId = ch8Group.chapterId, page = 178))

                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            if (showPanel) {
                                SingleBookCompanionPanel(
                                    book = book,
                                    currentPage = 178,
                                    currentSectionIndex = ch8FirstIdx,
                                    explainer = explainer,
                                    library = library,
                                    draft = draft,
                                    onDraftChange = { updated ->
                                        draft = updated
                                        library.saveChapterPracticeDraft(book.id, ch8Group.chapterId, book.pages.size, updated)
                                    },
                                    onOpenAnchor = {},
                                    studyPreference = pref,
                                    onUpdateStudyPreference = { next, _ -> pref = next },
                                    onCommitQuizAnswer = { _, _, _, _ -> },
                                    onAskAboutText = {},
                                    onOpenLogin = {},
                                )
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("diagnostic-live-skip-progress").assertExists() }.isSuccess }
                onNodeWithTag("diagnostic-live-skip-progress").assertTextContains("0 / 1", substring = true)
                onNodeWithTag("diagnostic-live-opt-g1-0").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("diagnostic-live-skip-progress").assertExists() }.isSuccess }
                onNodeWithTag("diagnostic-live-skip-progress").assertTextContains("1 / 1", substring = true)
                assertTrue("skip-ch-8-1" in draft.pretestSubmitted, "Passing gate must record skip-ch-8-1 progress")
                assertTrue("diag-live-8-g1" in draft.pretestSubmitted)

                // Switch to PROBLEM_DRIVEN and reveal Step 1 hint
                pref = pref.copy(mode = BookStudyMode.PROBLEM_DRIVEN)
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("problem-live-hint-p1").assertExists() }.isSuccess }
                onNodeWithTag("problem-live-hint-p1").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("提示：Step 1: Compute pooled premium").assertExists() }.isSuccess }
                onNodeWithText("提示：Step 1: Compute pooled premium").assertIsDisplayed()
                assertEquals(1, draft.exerciseHintLevels["prob-live-8-p1"])

                // Simulate mode switch to BOOK_MAP + full restart reloading draft from SQLite
                pref = pref.copy(mode = BookStudyMode.BOOK_MAP)
                waitForIdle()
                showPanel = false
                waitForIdle()

                draft = library.loadChapterPracticeDraft(book.id, ch8Group.chapterId)!!
                pref = pref.copy(mode = BookStudyMode.DIAGNOSTIC_SKIP)
                showPanel = true
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("diagnostic-live-skip-progress").assertExists() }.isSuccess }

                onNodeWithTag("diagnostic-live-skip-progress").assertTextContains("1 / 1", substring = true)
                onNodeWithText("✓ 已掌握（已标为跳过「8.1 Core Model 8」）：Skip 8.1").assertIsDisplayed()

                pref = pref.copy(mode = BookStudyMode.PROBLEM_DRIVEN)
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("提示：Step 1: Compute pooled premium").assertExists() }.isSuccess }
                onNodeWithText("提示：Step 1: Compute pooled premium").assertIsDisplayed()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun bookMapClaimClickPassesNonZeroExactOffsetsForEpubWrappedQuotesAndCrossPageSplits() {
        val root = Files.createTempDirectory("book-map-epub-highlight-")
        try {
            val libDir = Files.createDirectories(root.resolve("lib"))
            val library = TextbookLibrary(libDir)
            library.catalog()

            val p23Text = """# CHAPTER V.




OF THE REAL AND NOMINAL PRICE OF COMMODITIES, OR OF THEIR PRICE IN LABOUR, AND
THEIR PRICE IN MONEY.






Every man is rich or poor according to the degree in which he can afford to
enjoy the necessaries, conveniencies, and amusements of human life. But after
the division of labour has once thoroughly taken place, it is but a very small
part of these with which a man’s own labour can supply him. The value of any
commodity is equal to the quantity of labour which it enables him to"""

            val p24Text = """purchase or command in the market. Labour therefore, is the real measure of the
exchangeable value of all commodities."""

            val pages = (1..22).map { p -> BookPage(p, "Front page $p text.") } +
                listOf(BookPage(23, p23Text), BookPage(24, p24Text))
            val lesson = BookLesson(
                id = "ch-5",
                title = "CHAPTER V. OF THE REAL AND NOMINAL PRICE OF COMMODITIES",
                blocks = listOf(
                    SourceBlock("ch5-h", 23, 0, 12, true, "# CHAPTER V."),
                    SourceBlock("ch5-b", 23, 120, p23Text.length, false, p23Text.substring(120)),
                    SourceBlock("ch5-b2", 24, 0, p24Text.length, false, p24Text),
                ),
            )
            DriverManager.getConnection("jdbc:sqlite:${libDir.resolve("library.sqlite")}").use { db ->
                db.createStatement().use { st ->
                    st.execute("INSERT OR REPLACE INTO books(id, title, format, reading_page, touched) VALUES('bk-wealth', 'Wealth of Nations', 'epub', 23, 1000)")
                }
            }
            val structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = "EPUB_NAV",
                tocNodes = listOf(
                    BookTocNode("ch-5", null, 0, 1, TocNodeKind.CHAPTER, "5", lesson.title, 23, 24, source = HeadingSource.EPUB_TOC),
                ),
            ).apply { resolvedLessons = listOf(lesson) }
            val book = Textbook(
                id = "bk-wealth",
                title = "Wealth of Nations",
                format = "epub",
                pages = pages,
                readingPage = 23,
                structure = structure,
            )

            // Cross-page split check: sentence spans end of p.23 into start of p.24.
            val crossAnchor = resolveStudyModeAnchor(
                book = book,
                claimedPage = 23,
                quoteAnchor = "equal to the quantity of labour which it enables him to purchase or command in the market",
                chapterPageRange = 23..24,
            )
            assertTrue(crossAnchor.startUtf16 in 0 until crossAnchor.endUtf16, "Cross-page EPUB quote must resolve non-zero range: $crossAnchor")
            val crossPageText = book.page(crossAnchor.pdfPage)!!.text
            assertEquals(crossPageText.substring(crossAnchor.startUtf16, crossAnchor.endUtf16), crossAnchor.quoteAnchor)

            // Save a BOOK_MAP pack with whitespace-collapsed + ASCII-apostrophe quoteAnchor (simulating server/cached payload without offsets).
            val mapJson = """{"chapterNum":1,"chapterTitle":"CHAPTER V","oneLiner":"劳动决定商品真实价格","coreClaims":[{"claim":"个人劳动仅满足极少需要","importance":"CORE","pdfPage":23,"quoteAnchor":"part of these with which a man's own labour can supply him"}],"sections":[{"sectionTitle":"CHAPTER V","summary":"真实价格与名义价格","skipUnlessExam":false,"pdfPage":23}]}"""
            StudyModeStore.saveModePackJson(
                library = library,
                bookId = book.id,
                chapterNum = 1,
                mode = BookStudyMode.BOOK_MAP,
                detailLevel = ExplainDetailLevel.BRIEF,
                explainLang = ExplainLanguage.BILINGUAL,
                inquiryQuestion = "",
                packJson = mapJson,
            )

            val receivedAnchors = mutableListOf<BookCompanionAnchor>()
            val explainer = FakeStudyExplainer(root, library)
            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                val pref = BookStudyPreference(
                    bookId = book.id,
                    mode = BookStudyMode.BOOK_MAP,
                    userLocked = true,
                    detailLevel = ExplainDetailLevel.BRIEF,
                    explainLang = ExplainLanguage.BILINGUAL,
                )
                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            SingleBookCompanionPanel(
                                book = book,
                                currentPage = 23,
                                currentSectionIndex = 0,
                                explainer = explainer,
                                library = library,
                                draft = ChapterPracticeDraft(bookId = book.id, tocNodeId = "ch-5", page = 23),
                                onDraftChange = {},
                                onOpenAnchor = { receivedAnchors += it },
                                studyPreference = pref,
                                onUpdateStudyPreference = { _, _ -> },
                                onJumpPage = {},
                                onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {},
                                onOpenLogin = {},
                            )
                        }
                    }
                }
                clickAfterCompanionSettle("book-map-claim-jump-0")

                assertEquals(1, receivedAnchors.size)
                val clicked = receivedAnchors.single()
                assertEquals(23, clicked.pdfPage)
                assertTrue(clicked.startUtf16 > 0 && clicked.endUtf16 > clicked.startUtf16, "Map jump must pass non-zero UTF-16 offsets, got $clicked")
                assertEquals(
                    p23Text.substring(clicked.startUtf16, clicked.endUtf16),
                    clicked.quoteAnchor,
                    "Passed quoteAnchor must match raw page slice so TextbookReader enters handleCitationJump",
                )
            }

            // Real public-corpus EPUB regression verification when corpus is present on the host.
            val corpusRoot = Path.of(System.getProperty("user.home"), "Coach", "materials", "public-corpus", "nonfiction")
            val realBooks = listOf(
                corpusRoot.resolve("origin-of-species").resolve("origin-of-species.epub") to listOf(
                    8 to "When we look to the individuals of the same variety or sub-variety of our older cultivated plants and animals",
                    25 to "rarity or absence of distinct breeds of the cat, the donkey",
                    26 to "Before applying the principles arrived at in the last chapter to organic beings",
                    33 to "cannot be distinguished from species, - except, firstly, by the discovery",
                    34 to "Before entering on the subject of this chapter, I must make a few preliminary remarks",
                ),
                corpusRoot.resolve("wealth-of-nations").resolve("wealth-of-nations.epub") to listOf(
                    16 to "for such parts of the produce of other men's labour",
                    19 to "very small part of a man's wants which the produce of his own labour",
                    23 to "Every man is rich or poor according to the degree in which he can afford to enjoy the necessaries",
                ),
            )
            for ((epubPath, probes) in realBooks) {
                if (!Files.exists(epubPath)) continue
                val imported = library.importBook(epubPath)
                for ((probePage, probeQuote) in probes) {
                    val anchor = resolveStudyModeAnchor(
                        book = imported,
                        claimedPage = probePage,
                        quoteAnchor = probeQuote,
                        chapterPageRange = (probePage - 2).coerceAtLeast(1)..(probePage + 2).coerceAtMost(imported.pages.size),
                    )
                    assertTrue(
                        anchor.startUtf16 in 0 until anchor.endUtf16,
                        "Real EPUB ${epubPath.fileName} p.$probePage failed to resolve non-zero offsets: $anchor",
                    )
                    val targetText = imported.page(anchor.pdfPage)!!.text
                    assertEquals(
                        targetText.substring(anchor.startUtf16, anchor.endUtf16),
                        anchor.quoteAnchor,
                        "Real EPUB ${epubPath.fileName} p.${anchor.pdfPage} slice mismatch",
                    )
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun bookMapClaimClickHighlightsSentenceInsideLiveReaderViewportForOriginAndEpub() {
        val root = Files.createTempDirectory("book-map-live-reader-hl-")
        try {
            val libDir = Files.createDirectories(root.resolve("lib"))
            val library = TextbookLibrary(libDir)
            val originPath = Path.of(
                System.getProperty("user.home"),
                "Coach", "materials", "public-corpus", "nonfiction", "origin-of-species", "origin-of-species.epub",
            )
            val useRealOrigin = Files.exists(originPath)
            val book = if (useRealOrigin) {
                library.importBook(originPath)
            } else {
                val md = root.resolve("origin-synthetic.md").also {
                    Files.writeString(
                        it,
                        """
                        # CHAPTER I. VARIATION UNDER DOMESTICATION

                        When we look to the individuals of the same variety or sub-variety of our older
                        cultivated plants and animals, one of the first points which strikes us is that
                        they generally differ much more from each other under domestication than in nature.

                        # CHAPTER II. VARIATION UNDER NATURE

                        Before applying the principles arrived at in the last chapter to organic beings
                        in a state of nature, we must briefly discuss whether these latter are subject to
                        any variation at all across different climates.
                        """.trimIndent(),
                    )
                }
                library.importBook(md)
            }

            val firstChapterPage = if (useRealOrigin) 8 else 1
            val targetQuote = "When we look to the individuals of the same variety or sub-variety of our older cultivated plants and animals"
            val ellipsisQuote = "\"When we look to the individuals of the same variety... cultivated plants and animals\""
            val chPos = StudyModeChapterNumbering.resolve(book, firstChapterPage, firstChapterPage)
            val packJson = """{"chapterNum":${chPos.chapterNumber},"chapterTitle":"CHAPTER I","oneLiner":"家养状态下的变异远高于自然界","coreClaims":[{"claim":"家养动植物个体间差异更大","importance":"CORE","pdfPage":$firstChapterPage,"quoteAnchor":"$targetQuote"},{"claim":"省略号引文也能高亮原句","importance":"SUPPORTING","pdfPage":$firstChapterPage,"quoteAnchor":${kotlinx.serialization.json.JsonPrimitive(ellipsisQuote)}}],"sections":[{"sectionTitle":"CHAPTER I","summary":"家养变异","skipUnlessExam":false,"pdfPage":$firstChapterPage}]}"""
            StudyModeStore.save(
                library,
                BookStudyPreference(
                    bookId = book.id,
                    mode = BookStudyMode.BOOK_MAP,
                    userLocked = true,
                    detailLevel = ExplainDetailLevel.BRIEF,
                    explainLang = ExplainLanguage.BILINGUAL,
                ),
            )
            StudyModeStore.saveModePackJson(
                library = library,
                bookId = book.id,
                chapterNum = chPos.chapterNumber,
                mode = BookStudyMode.BOOK_MAP,
                detailLevel = ExplainDetailLevel.BRIEF,
                explainLang = ExplainLanguage.BILINGUAL,
                inquiryQuestion = "",
                packJson = packJson,
            )
            ReadingSettings(libDir).chooseSectionSummary(false)
            val controller = TextbookController(library)
            runBlocking<Unit> {
                controller.load()
                controller.openBook(book.id, targetPage = firstChapterPage)
            }
            val explainer = FakeStudyExplainer(root, library)

            runSkikoComposeUiTest(size = Size(1360f, 900f), density = Density(1f)) {
                setContent {
                    CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                        WindowsTextbookHost(controller = controller, bookExplainer = explainer, chooseBook = { null })
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().isNotEmpty()
                }
                // Open the companion drawer if not already open.
                if (runCatching { onNodeWithTag("single-book-companion").assertExists() }.isFailure) {
                    onNodeWithTag("textbook-reader").performKeyInput { pressKey(Key.Tab) }
                    onNodeWithTag("immersive-companion-toggle").performClick()
                    waitForIdle()
                }
                clickAfterCompanionSettle("book-map-claim-jump-0")
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().any { node ->
                        val text = node.config[SemanticsProperties.Text].firstOrNull() ?: return@any false
                        text.spanStyles.any { span ->
                            span.item.background != Color.Unspecified &&
                                text.text.substring(span.start, span.end).contains("individuals", ignoreCase = true)
                        }
                    }
                }
                clickAfterCompanionSettle("book-map-claim-jump-1")
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().any { node ->
                        val text = node.config[SemanticsProperties.Text].firstOrNull() ?: return@any false
                        text.spanStyles.any { span ->
                            span.item.background != Color.Unspecified &&
                                text.text.substring(span.start, span.end).contains("variety", ignoreCase = true)
                        }
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun bookMapConsecutiveSectionAndClaimClicksDeliverExactCallbacksUnderIoLatency() {
        val root = Files.createTempDirectory("book-map-consecutive-io-")
        try {
            val (library, book, _) = seed24ChapterLibrary(root)
            val ch8FirstIdx = book.lessons.indexOfFirst { it.id == "ch-8-1" }
            val packJson = """{"chapterNum":8,"chapterTitle":"8.1 Core Model 8","oneLiner":"第八章核心结论","coreClaims":[{"claim":"核心论断","importance":"CORE","pdfPage":180,"quoteAnchor":"adverse selection and risk pooling"}],"sections":[{"sectionTitle":"8.1 Core Model 8","summary":"基础定义","skipUnlessExam":false},{"sectionTitle":"8.2 Empirical Evidence 8","summary":"实证检验","skipUnlessExam":false,"pdfPage":1}]}"""
            StudyModeStore.saveModePackJson(
                library = library,
                bookId = book.id,
                chapterNum = 8,
                mode = BookStudyMode.BOOK_MAP,
                detailLevel = ExplainDetailLevel.BRIEF,
                explainLang = ExplainLanguage.BILINGUAL,
                inquiryQuestion = "",
                packJson = packJson,
            )

            val sectionJumps = mutableListOf<Int>()
            val claimAnchors = mutableListOf<BookCompanionAnchor>()
            val explainer = object : FakeStudyExplainer(root, library) {
                override suspend fun explainLesson(blocks: List<SourceBlock>, bookPages: Int, requestId: String): ExplainResult {
                    withContext(Dispatchers.IO) { Thread.sleep(25) }
                    return super.explainLesson(blocks, bookPages, requestId)
                }
            }

            runSkikoComposeUiTest(size = Size(820f, 1050f)) {
                var pref by mutableStateOf(
                    BookStudyPreference(
                        bookId = book.id,
                        mode = BookStudyMode.BOOK_MAP,
                        userLocked = true,
                        detailLevel = ExplainDetailLevel.BRIEF,
                        explainLang = ExplainLanguage.BILINGUAL,
                    ),
                )
                setContent {
                    CoachTheme(false) {
                        CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                            SingleBookCompanionPanel(
                                book = book,
                                currentPage = 180,
                                currentSectionIndex = ch8FirstIdx,
                                explainer = explainer,
                                library = library,
                                draft = ChapterPracticeDraft(bookId = book.id, tocNodeId = "ch-8-1", page = 180),
                                onDraftChange = {},
                                onOpenAnchor = { claimAnchors += it },
                                studyPreference = pref,
                                onUpdateStudyPreference = { next, _ -> pref = next },
                                onJumpPage = { sectionJumps += it },
                                onCommitQuizAnswer = { _, _, _, _ -> },
                                onAskAboutText = {},
                                onOpenLogin = {},
                            )
                        }
                    }
                }

                clickAfterCompanionSettle("book-map-section-0")
                assertEquals(listOf(178), sectionJumps)

                clickAfterCompanionSettle("book-map-section-1")
                assertEquals(listOf(178, 189), sectionJumps)

                clickAfterCompanionSettle("book-map-claim-jump-0")
                assertEquals(1, claimAnchors.size)
                val anchor = claimAnchors.single()
                assertEquals(180, anchor.pdfPage)
                assertTrue(anchor.startUtf16 > 0 && anchor.endUtf16 > anchor.startUtf16, "Expected non-zero UTF-16 offsets: $anchor")
                assertEquals(
                    book.page(180)!!.text.substring(anchor.startUtf16, anchor.endUtf16),
                    anchor.quoteAnchor,
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun bookMapLiveWindowSectionAndClaimClickNavigationAcrossPages() {
        val root = Files.createTempDirectory("book-map-live-sec-claim-")
        try {
            val libDir = Files.createDirectories(root.resolve("lib"))
            val library = TextbookLibrary(libDir)
            val epubPath = root.resolve("sample4.epub")
            val bodyPad = "Insurance contracts balance risk pooling against moral hazard and adverse selection across heterogeneous buyers."
            ZipOutputStream(Files.newOutputStream(epubPath)).use { zip ->
                zip.putNextEntry(ZipEntry("mimetype"))
                zip.write("application/epub+zip".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("META-INF/container.xml"))
                zip.write("""<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zip.write("""<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Economics Sample</dc:title></metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="p0" href="p0.xhtml" media-type="application/xhtml+xml"/><item id="p1" href="p1.xhtml" media-type="application/xhtml+xml"/><item id="p2" href="p2.xhtml" media-type="application/xhtml+xml"/><item id="p3" href="p3.xhtml" media-type="application/xhtml+xml"/><item id="p4" href="p4.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="p0"/><itemref idref="p1"/><itemref idref="p2"/><itemref idref="p3"/><itemref idref="p4"/></spine></package>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/nav.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="p1.xhtml#s1">1 Chapter One</a><ol><li><a href="p1.xhtml#s1">1.1 Core Model</a></li><li><a href="p4.xhtml#s2">1.2 Empirical Evidence</a></li></ol></li></ol></nav></body></html>""".toByteArray())
                zip.closeEntry()
                val p0Paras = (1..20).joinToString("") { "<p>Front matter preface paragraph $it.</p>" }
                val p1Paras = (1..22).joinToString("") { "<p>Section 1.1 paragraph $it: $bodyPad</p>" }
                val p2Paras = (1..24).joinToString("") { "<p>Page two paragraph $it: $bodyPad</p>" }
                val p3Paras = (1..24).joinToString("") { "<p>Page three paragraph $it: $bodyPad</p>" }
                val p4Paras = (1..22).joinToString("") { "<p>Section 1.2 paragraph $it: $bodyPad</p>" }
                zip.putNextEntry(ZipEntry("OEBPS/p0.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Preface</p>$p0Paras</body></html>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/p1.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h1 id="s1">1.1 Core Model</h1><p>Adverse selection model causes market unraveling in insurance.</p>$p1Paras</body></html>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/p2.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body>$p2Paras</body></html>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/p3.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body>$p3Paras</body></html>""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/p4.xhtml"))
                zip.write("""<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h1 id="s2">1.2 Empirical Evidence</h1><p>Empirical insurance demand elasticity estimates confirm sorting.</p>$p4Paras</body></html>""".toByteArray())
                zip.closeEntry()
            }

            val book = library.importBook(epubPath)
            assertTrue(book.lessons.size >= 2, "Expected distinct section lessons, got ${book.lessons.map { "${it.id}:${it.firstPage}-${it.lastPage}" }}")
            val sec1Page = book.lessons.first { it.title.contains("1.1") }.firstPage
            val sec2Page = book.lessons.first { it.title.contains("1.2") }.firstPage
            assertTrue(sec1Page > 1 && sec2Page > sec1Page, "Expected sec1Page>1 and sec2Page>sec1Page, got $sec1Page..$sec2Page")
            val chPos = StudyModeChapterNumbering.resolve(book, sec1Page, sec1Page)
            val packJson = """{"chapterNum":${chPos.chapterNumber},"chapterTitle":"1 Chapter One","oneLiner":"Core insurance model","coreClaims":[{"claim":"Adverse selection","importance":"CORE","pdfPage":$sec1Page,"quoteAnchor":"Adverse selection model causes market unraveling in insurance."},{"claim":"Empirical sorting","importance":"SUPPORTING","pdfPage":$sec2Page,"quoteAnchor":"Empirical insurance demand elasticity estimates confirm sorting."}],"sections":[{"sectionTitle":"1.1 Core Model","summary":"Model","skipUnlessExam":false},{"sectionTitle":"1.2 Empirical Evidence","summary":"Evidence","skipUnlessExam":false,"pdfPage":1}]}"""
            StudyModeStore.save(
                library,
                BookStudyPreference(
                    bookId = book.id,
                    mode = BookStudyMode.BOOK_MAP,
                    userLocked = true,
                    detailLevel = ExplainDetailLevel.BRIEF,
                    explainLang = ExplainLanguage.BILINGUAL,
                ),
            )
            StudyModeStore.saveModePackJson(
                library = library,
                bookId = book.id,
                chapterNum = chPos.chapterNumber,
                mode = BookStudyMode.BOOK_MAP,
                detailLevel = ExplainDetailLevel.BRIEF,
                explainLang = ExplainLanguage.BILINGUAL,
                inquiryQuestion = "",
                packJson = packJson,
            )
            ReadingSettings(libDir).chooseSectionSummary(false)
            val controller = TextbookController(library)
            runBlocking<Unit> {
                controller.load()
                controller.openBook(book.id, targetPage = sec1Page)
            }
            val explainer = FakeStudyExplainer(root, library)

            runSkikoComposeUiTest(size = Size(1360f, 900f), density = Density(1f)) {
                setContent {
                    CompositionLocalProvider(LocalReadingAiExplain provides true, LocalV7ReducedMotion provides true) {
                        WindowsTextbookHost(controller = controller, bookExplainer = explainer, chooseBook = { null })
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().isNotEmpty()
                }
                if (runCatching { onNodeWithTag("single-book-companion").assertExists() }.isFailure) {
                    onNodeWithTag("textbook-reader").performKeyInput { pressKey(Key.Tab) }
                    onNodeWithTag("immersive-companion-toggle").performClick()
                    waitForIdle()
                }

                clickAfterCompanionSettle("book-map-section-1")
                waitUntil(timeoutMillis = 5_000) { controller.state.value.page == sec2Page }
                assertEquals(sec2Page, controller.state.value.page)

                clickAfterCompanionSettle("book-map-section-0")
                waitUntil(timeoutMillis = 5_000) { controller.state.value.page == sec1Page }
                assertEquals(sec1Page, controller.state.value.page)

                clickAfterCompanionSettle("book-map-claim-jump-1")
                waitUntil(timeoutMillis = 10_000) {
                    controller.state.value.page == sec2Page &&
                        onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().any { node ->
                            val text = node.config[SemanticsProperties.Text].firstOrNull() ?: return@any false
                            text.spanStyles.any { span ->
                                span.item.background != Color.Unspecified &&
                                    text.text.substring(span.start, span.end).contains("Empirical insurance", ignoreCase = true)
                            }
                        }
                }

                clickAfterCompanionSettle("book-map-claim-jump-0")
                waitUntil(timeoutMillis = 10_000) {
                    controller.state.value.page == sec1Page &&
                        onAllNodes(SemanticsMatcher.keyIsDefined(BookPageSources)).fetchSemanticsNodes().any { node ->
                            val text = node.config[SemanticsProperties.Text].firstOrNull() ?: return@any false
                            text.spanStyles.any { span ->
                                span.item.background != Color.Unspecified &&
                                    text.text.substring(span.start, span.end).contains("Adverse selection", ignoreCase = true)
                            }
                        }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
