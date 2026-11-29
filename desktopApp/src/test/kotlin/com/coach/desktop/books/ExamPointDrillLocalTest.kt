package com.coach.desktop.books

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runSkikoComposeUiTest
import com.coach.client.PairedCredentials
import com.coach.desktop.DesktopIdentity
import com.coach.ui.CoachTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExamPointDrillLocalTest {
    private val quote = "Supply shifts when input costs fall."
    private val citation = CourseCitationRef(
        bookId = "tb",
        bookTitle = "Textbook",
        role = CourseMaterialRole.CORE_TEXTBOOK,
        page = 1,
        startUtf16 = 0,
        endUtf16 = quote.length,
        quote = quote,
    )

    @Test
    fun packWithoutDrillOmitsTheKeyAndRoundTripsWhenPresent() {
        val plain = CourseTopicPack(topicId = "p", summary = "s", authorityNotice = "n")
        val encoded = CourseJson.encodeTopicPack(plain)
        assertFalse(encoded.contains("\"drill\""))
        val restored = CourseJson.decodeTopicPack(encoded)
        assertNull(restored?.drill)

        val drill = sample(choices = 3, missing = 0)
        val withDrill = plain.copy(drill = drill)
        val again = CourseJson.decodeTopicPack(CourseJson.encodeTopicPack(withDrill))
        assertEquals(3, again?.drill?.choices?.size)
        assertEquals(0, again?.drill?.missingChoices)
        assertEquals("c1", again?.drill?.choices?.first()?.id)
        assertEquals(quote, again?.drill?.choices?.first()?.options?.first()?.citation?.quote)
        assertEquals("3 道单选 · 有论述提纲", ExamPointDrillLocal.statusLine(again?.drill))
    }

    @Test
    fun resumesOldEmptyBatchAndPreservesPreviouslyVerifiedQuestions() {
        val empty = sample(0, 3).copy(essay = null, emptyReason = "模型没有写出可用的题")
        val oldPayload = JsonObject(ExamPointDrillLocal.encode(empty) - "generationVersion")
        assertFalse(ExamPointDrillLocal.isCompleted(point("old", ExamPointDrillLocal.decode(oldPayload)!!)))
        assertTrue(ExamPointDrillLocal.isCompleted(point("good", sample(3, 0))))
        val current = ExamPointDrillLocal.decode(ExamPointDrillLocal.encode(empty.copy(generationVersion = 2)))!!
        assertTrue(ExamPointDrillLocal.isCompleted(point("current", current)))
    }

    @Test
    fun statusLineStatesTheGapOnlyWhenADrillExists() {
        assertNull(ExamPointDrillLocal.statusLine(null))
        val short = sample(choices = 2, missing = 1).copy(essay = null, essayMissing = true)
        assertEquals("缺 1 题 · 论述提纲未通过核对", ExamPointDrillLocal.statusLine(short))
        val empty = sample(choices = 0, missing = 3).copy(essay = null, emptyReason = "只有往年题，不能进题库")
        assertEquals("只有往年题，不能进题库 · 缺 3 题", ExamPointDrillLocal.statusLine(empty))
    }

    @Test
    fun localVerifyDropsACitationThatIsNotOnThePage() {
        val pages = mapOf("tb" to listOf(BookPage(1, "Supply shifts when input costs fall. Demand slopes down.")))
        val bad = citation.copy(quote = "this sentence is not on the page")
        val drill = sample(choices = 1, missing = 2).copy(
            choices = listOf(sample(1, 2).choices.first().let { choice ->
                choice.copy(options = choice.options.mapIndexed { index, opt ->
                    if (index == 0) opt.copy(citation = bad) else opt
                })
            }),
        )
        val verified = ExamPointDrillLocal.verify(drill, pages)
        assertTrue(verified.choices.isEmpty())
        assertEquals(3, verified.missingChoices)
        assertEquals(1, verified.discards["source_mismatch"])
        assertEquals("引用对不上原文，这些题没有留下", verified.emptyReason)
    }

    @Test
    fun reportCountsPointsAgreementAndZeroQuestionReasons() {
        val ready = point("a", sample(3, 0).copy(checked = 3, agreed = 3))
        val empty = point("b", sample(0, 3).copy(checked = 2, agreed = 0, emptyReason = "只有往年题，不能进题库", discards = mapOf("source_mismatch" to 1)))
        val report = ExamPointDrillLocal.report(listOf(ready, empty))
        assertEquals(2, report.pointCount)
        assertEquals(listOf(3, 0), report.questionsPerPoint)
        assertEquals(5, report.checked)
        assertEquals(3, report.agreed)
        assertEquals(1, report.discards["source_mismatch"])
        assertEquals(listOf("第2个：只有往年题，不能进题库"), report.zeroNotes)
        assertFalse(report.summary().contains(quote))
        assertTrue(report.summary().contains("一致3/5"))
    }

    @Test
    fun refreshKeepsAnExistingDrillWhenTheNewPackHasNone() {
        val previous = CourseTopicPack(topicId = "p", summary = "old", authorityNotice = "", drill = sample(3, 0))
        val refreshed = CourseTopicPack(topicId = "p", summary = "new", authorityNotice = "")
        val kept = ExamPointDrillLocal.preserve(refreshed, previous)
        assertEquals(3, kept.drill?.choices?.size)
        assertEquals("new", kept.summary)
        val serverBody = Json.parseToJsonElement(ExamPointDrillLocal.encode(sample(4, 0)).toString()).jsonObject
        assertEquals(4, ExamPointDrillLocal.decode(serverBody)?.choices?.size)
    }

    @Test
    fun verifyPreservesTruthfulEmptyReasonFromServer() {
        val pages = mapOf("tb" to listOf(BookPage(1, "Supply shifts when input costs fall.")))
        val reasons = listOf(
            "模型没有写出可用的题",
            "材料只有目录页，无法出题",
            "核对全部拒掉（答案不一致）",
        )
        for (reason in reasons) {
            val empty = sample(choices = 0, missing = 3).copy(
                essay = null,
                discards = mapOf("malformed" to 1),
                emptyReason = reason,
            )
            val verified = ExamPointDrillLocal.verify(empty, pages)
            assertEquals(reason, verified.emptyReason)
        }
        // Even if emptyReason was omitted when checked > 0, never mislabel as citation mismatch
        val rejectedNoReason = sample(choices = 0, missing = 3).copy(
            essay = null,
            checked = 5,
            agreed = 0,
            discards = mapOf("answer_mismatch" to 5),
            emptyReason = null,
        )
        assertEquals("核对全部拒掉", ExamPointDrillLocal.verify(rejectedNoReason, pages).emptyReason)
    }

    @Test
    fun generateExamPointDrillsRunsInParallelReportsProgressAndResumesAfterInterruption() = runBlocking {
        val dir = Files.createTempDirectory("coach-drill-parallel-")
        try {
            val libDir = dir.resolve("lib")
            val library = TextbookLibrary(libDir, lazyPdfExtras = false)
            val terms = listOf(
                "Tidal locking", "Lunar phase", "Axial tilt",
                "Solar wind", "Orbital period", "Escape velocity",
            )
            val tbFile = dir.resolve("Synthetic-Textbook.md")
            Files.writeString(
                tbFile,
                terms.joinToString("\n\n") { "$it: A synthetic textbook explanation of $it across orbital systems." },
            )
            val slidesFile = dir.resolve("Week1-Slides.md")
            Files.writeString(
                slidesFile,
                terms.joinToString("\n\n") { "Week 1 discussion applies $it in a synthetic scenario." },
            )
            val tbBook = library.stageBookImport(tbFile).book
            val slideBook = library.stageBookImport(slidesFile).book
            val courseId = library.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Synthetic Astronomy",
                    CourseExamProfile(examEnabled = true),
                    listOf(tbBook.id, slideBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }

            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val completedBeforeCancel = AtomicInteger(0)
            val calledTopics = ConcurrentHashMap.newKeySet<String>()

            fun fakeExplainer(cancelAfterTwo: Boolean): BookExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    val topicId = (input["topicId"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    calledTopics += topicId
                    val cur = active.incrementAndGet()
                    peak.accumulateAndGet(cur, ::maxOf)
                    try {
                        delay(80)
                        if (cancelAfterTwo && completedBeforeCancel.incrementAndGet() > 2) {
                            delay(500)
                        }
                        val quoteText = "$title: A synthetic textbook explanation of $title across orbital systems."
                        val cit = CourseCitationRef(tbBook.id, tbBook.title, CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quoteText.length, quote = quoteText)
                        val drill = sample(choices = 3, missing = 0).copy(
                            choices = (1..3).map { i ->
                                TeachingChoice("c$i", "Question $i about $title?", listOf("A", "B", "C", "D").map { l ->
                                    TeachingChoiceOption(l, "Opt $l", l == "A", "Reason $l", cit)
                                })
                            },
                            essay = null,
                        )
                        return CourseServerCallResult(ExamPointDrillLocal.encode(drill), null)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }

            // Pass 1: run with concurrency = 3, then cancel mid-way after 2 points finish
            val controller1 = TextbookController(library)
            controller1.openCourse(courseId)
            val job = launch {
                controller1.generateExamPointDrills(courseId, fakeExplainer(cancelAfterTwo = true), concurrency = 3)
            }
            var waited = 0
            while (waited < 4000) {
                val done = library.courseDetail(courseId).examinableTopics
                    .filter { it.weekLabel == CourseExamPoints.LABEL }
                    .count { ExamPointDrillLocal.isCompleted(it) }
                if (done >= 2) break
                delay(30)
                waited += 30
            }
            job.cancel(CancellationException("simulated close"))
            job.join()

            assertTrue(peak.get() >= 2, "Expected parallel execution (>=2 concurrent), got ${peak.get()}")
            val persistedAfterClose = library.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL && ExamPointDrillLocal.isCompleted(it) }
                .map { it.topicId }
                .toSet()
            assertTrue(persistedAfterClose.size in 2..5, "Expected partial persisted progress, got ${persistedAfterClose.size}")

            // Pass 2: reopen fresh library & controller -> resume skips already-saved points!
            val reopenedLibrary = TextbookLibrary(libDir, lazyPdfExtras = false)
            val controller2 = TextbookController(reopenedLibrary)
            controller2.openCourse(courseId)
            calledTopics.clear()
            controller2.generateExamPointDrills(courseId, fakeExplainer(cancelAfterTwo = false), concurrency = 3)

            // Already-persisted points must NOT be regenerated!
            for (already in persistedAfterClose) {
                assertFalse(already in calledTopics, "Resumed run must skip already-completed topic $already")
            }
            assertEquals(6 - persistedAfterClose.size, calledTopics.size)

            val finalPoints = reopenedLibrary.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL }
            assertEquals(6, finalPoints.count { ExamPointDrillLocal.isCompleted(it) })
            val progress = controller2.state.value.examDrillProgress
            assertEquals(6, progress?.completed)
            assertEquals(6, progress?.total)
            assertEquals(false, progress?.running)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun sixTextbooksWithRelevantPagesSurviveDesktopRequestSelection() {
        val sources = (1..6).map { i ->
            CourseTopicSourceLink(
                topicId = "topic",
                bookId = "book-$i",
                bookTitle = "Book $i",
                bookFormat = "pdf",
                role = CourseMaterialRole.CORE_TEXTBOOK,
                authorityRank = 1,
                startPage = 1,
                endPage = 6,
            )
        }
        val topic = CourseTopicEntry(
            topicId = "topic",
            collectionId = "c",
            weekLabel = CourseExamPoints.LABEL,
            weekNum = null,
            ord = 1,
            title = "Inertia",
            examStatus = CourseTopicStatus.EXAMINABLE,
            userLocked = false,
            sources = sources,
        )
        val detail = CourseDetailSnapshot(
            courseId = "c",
            title = "Course",
            examProfile = CourseExamProfile(examEnabled = true),
            materials = emptyList(),
            examinableTopics = listOf(topic),
            pendingTopics = emptyList(),
            excludedTopics = emptyList(),
        )
        val pages = sources.associate { src ->
            src.bookId to (1..6).map { n ->
                BookPage(n, "Inertia describes resistance to a change in velocity. This example considers body $n in ${src.bookTitle}.")
            }
        }
        val request = CourseAutoAligner.buildTopicPackRequest(detail, topic, pages)
        val ids = request.getValue("blocks").jsonArray.map { it.jsonObject.getValue("bookId").jsonPrimitive.content }.toSet()
        assertEquals(sources.map { it.bookId }.toSet(), ids, "All 6 textbooks must survive outgoing request selection")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun missingBooksDecodePersistStatusLineAndDisplayOnDesktop() {
        val dir = Files.createTempDirectory("coach-drill-missing-books-")
        try {
            val serverBody = buildJsonObject {
                ExamPointDrillLocal.encode(sample(3, 0)).forEach { (k, v) -> put(k, v) }
                put("missingBooks", buildJsonArray {
                    add(buildJsonObject {
                        put("bookId", "book-soc")
                        put("bookTitle", "Sociology 2e")
                        put("status", "filtered")
                        put("reason", "材料只有目录页，无法出题")
                    })
                    add(buildJsonObject {
                        put("bookId", "book-stat")
                        put("bookTitle", "Introductory Statistics")
                        put("status", "failed")
                        put("reason", "上游分片超时")
                    })
                })
            }
            val decoded = ExamPointDrillLocal.decode(serverBody)!!
            assertEquals(2, decoded.missingBooks.size)
            assertEquals("Sociology 2e", decoded.missingBooks[0].bookTitle)
            assertEquals("材料只有目录页，无法出题", decoded.missingBooks[0].reason)

            val verified = ExamPointDrillLocal.verify(decoded, mapOf("tb" to listOf(BookPage(1, quote))))
            assertEquals(2, verified.missingBooks.size)

            val status = ExamPointDrillLocal.statusLine(verified)!!
            assertTrue(status.contains("Sociology 2e"), "statusLine should include missing book title: $status")
            assertTrue(status.contains("材料只有目录页，无法出题"), "statusLine should include missing book reason: $status")
            assertTrue(status.contains("Introductory Statistics"), "statusLine should include second missing book title: $status")

            // Persist in CourseStore SQLite and reload across a fresh TextbookLibrary instance
            val libDir = dir.resolve("lib")
            val lib = TextbookLibrary(libDir, lazyPdfExtras = false)
            val tbFile = dir.resolve("Supply-Textbook.md")
            Files.writeString(tbFile, "Supply shifts: $quote")
            val tbBook = lib.stageBookImport(tbFile).book
            val courseId = lib.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Combined Course",
                    CourseExamProfile(examEnabled = true),
                    listOf(tbBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }
            val topicId = lib.courseDetail(courseId).examinableTopics.first().topicId
            lib.withCourseDatabase { db ->
                CourseStore.saveTopicPack(
                    db,
                    topicId,
                    CourseTopicPack(topicId = topicId, summary = "s", authorityNotice = "", drill = verified),
                    "hash-1",
                )
            }
            val reopened = TextbookLibrary(libDir, lazyPdfExtras = false)
            val reloaded = reopened.courseDetail(courseId).examinableTopics.single { it.topicId == topicId }.pack!!.drill!!
            assertEquals(2, reloaded.missingBooks.size)
            assertEquals("Sociology 2e", reloaded.missingBooks[0].bookTitle)
            assertEquals("上游分片超时", reloaded.missingBooks[1].reason)

            // Verify CourseTeachingDrill displays missingBooks title and reason in UI
            runSkikoComposeUiTest(size = Size(800f, 600f)) {
                setContent {
                    CoachTheme(false) {
                        CourseTeachingDrill(drill = reloaded, onJumpCitation = {})
                    }
                }
                waitForIdle()
                onNodeWithTag("course-teaching-drill-missing-books").assertIsDisplayed()
                onNodeWithText("《Sociology 2e》：材料只有目录页，无法出题", substring = true).assertIsDisplayed()
                onNodeWithText("《Introductory Statistics》：上游分片超时", substring = true).assertIsDisplayed()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun classifyQuestionStateDistinguishesFourStatesIncludingLegacyPackFromSqlite() {
        val dir = Files.createTempDirectory("coach-drill-four-states-")
        try {
            val lib = TextbookLibrary(dir.resolve("lib"), lazyPdfExtras = false)
            val terms = listOf("Tidal locking", "Lunar phase", "Axial tilt", "Solar wind", "Orbital period")
            val tbFile = dir.resolve("Astro-Textbook.md")
            Files.writeString(tbFile, terms.joinToString("\n\n") { "$it: Textbook definition of $it for exam study." })
            val slideFile = dir.resolve("Week1-Slides.md")
            Files.writeString(slideFile, terms.joinToString("\n\n") { "Week 1 slides discuss $it in detail." })
            val tbBook = lib.stageBookImport(tbFile).book
            val slideBook = lib.stageBookImport(slideFile).book
            val courseId = lib.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Astronomy",
                    CourseExamProfile(examEnabled = true),
                    listOf(tbBook.id, slideBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }
            val initialPoints = lib.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL }
            assertTrue(initialPoints.size >= 5, "Expected >= 5 exam points, got ${initialPoints.size}")
            val pReady = initialPoints[0]
            val pNever = initialPoints[1]
            val pDropped = initialPoints[2]
            val pLegacyPack = initialPoints[3]
            val pLegacyDrill = initialPoints[4]

            val readyDrill = sample(choices = 3, missing = 0).copy(checked = 3, agreed = 3, generationVersion = 2)
            val droppedDrill = sample(choices = 0, missing = 3).copy(
                essay = null, checked = 3, agreed = 0,
                discards = mapOf("answer_mismatch" to 3),
                emptyReason = "核对全部拒掉（答案不一致）",
                generationVersion = 2,
            )
            val legacyEmptyDrill = ExamPointDrill(
                choices = emptyList(), essay = null, missingChoices = 3, essayMissing = false,
                discards = emptyMap(), checked = 0, agreed = 0, emptyReason = null, generationVersion = 1,
            )

            lib.withCourseDatabase { db ->
                CourseStore.saveTopicPack(db, pReady.topicId, CourseTopicPack(pReady.topicId, "s", "", drill = readyDrill), pReady.packSourcesHash.orEmpty())
                CourseStore.saveTopicPack(db, pDropped.topicId, CourseTopicPack(pDropped.topicId, "s", "", drill = droppedDrill), pDropped.packSourcesHash.orEmpty())
                CourseStore.saveTopicPack(db, pLegacyDrill.topicId, CourseTopicPack(pLegacyDrill.topicId, "s", "", drill = legacyEmptyDrill), pLegacyDrill.packSourcesHash.orEmpty())
                // Simulate pre-textbook-first legacy pack JSON stored in SQLite
                db.prepareStatement("UPDATE course_topics SET pack_payload_json=? WHERE topic_id=?").use { sql ->
                    sql.setString(1, """{"topicId":"${pLegacyPack.topicId}","summary":"old schema"}""")
                    sql.setString(2, pLegacyPack.topicId)
                    sql.executeUpdate()
                }
            }

            val reloaded = lib.courseDetail(courseId).examinableTopics.associateBy { it.topicId }

            val readyState = ExamPointDrillLocal.classifyQuestionState(reloaded.getValue(pReady.topicId))
            assertEquals(ExamPointQuestionState.HAS_QUESTIONS, readyState.state)
            assertEquals(3, readyState.verifiedChoiceCount)
            assertTrue(readyState.statusText.contains("3 道单选"))
            assertFalse(readyState.showReadFirst)

            val neverState = ExamPointDrillLocal.classifyQuestionState(reloaded.getValue(pNever.topicId))
            assertEquals(ExamPointQuestionState.NEVER_GENERATED, neverState.state)
            assertEquals("还没出题", neverState.statusText)
            assertTrue(neverState.showReadFirst)
            assertEquals("生成题目", neverState.actionLabel)

            val droppedState = ExamPointDrillLocal.classifyQuestionState(reloaded.getValue(pDropped.topicId))
            assertEquals(ExamPointQuestionState.DROPPED_OR_FAILED, droppedState.state)
            assertTrue(droppedState.statusText.contains("核对全部拒掉"))
            assertTrue(droppedState.showReadFirst)
            assertEquals("重试出题", droppedState.actionLabel)

            val legacyPackEntry = reloaded.getValue(pLegacyPack.topicId)
            assertTrue(legacyPackEntry.hasUnreadableLegacyPack)
            val legacyPackState = ExamPointDrillLocal.classifyQuestionState(legacyPackEntry)
            assertEquals(ExamPointQuestionState.UNKNOWN_LEGACY, legacyPackState.state)
            assertEquals("暂无题", legacyPackState.statusText)
            assertTrue(legacyPackState.showReadFirst)

            val legacyDrillState = ExamPointDrillLocal.classifyQuestionState(reloaded.getValue(pLegacyDrill.topicId))
            assertEquals(ExamPointQuestionState.UNKNOWN_LEGACY, legacyDrillState.state)
            assertEquals("暂无题", legacyDrillState.statusText)
            assertTrue(legacyDrillState.showReadFirst)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun singlePointGenerateRetryDeduplicatesClicksAndPreservesOtherPointsScheduleAndExistingQuestions() = runBlocking {
        val dir = Files.createTempDirectory("coach-drill-single-point-")
        try {
            val libDir = dir.resolve("lib")
            val library = TextbookLibrary(libDir, lazyPdfExtras = false)
            val terms = listOf("Tidal locking", "Lunar phase", "Axial tilt", "Solar wind")
            val tbFile = dir.resolve("Astro-Textbook.md")
            Files.writeString(tbFile, terms.joinToString("\n\n") { "$it: A synthetic textbook explanation of $it in detail." })
            val slideFile = dir.resolve("Week1-Slides.md")
            Files.writeString(slideFile, terms.joinToString("\n\n") { "Week 1 slides discuss $it." })
            val tbBook = library.stageBookImport(tbFile).book
            val slideBook = library.stageBookImport(slideFile).book
            val today = LocalDate.of(2026, 12, 1)
            val examDate = LocalDate.of(2026, 12, 20)
            val courseId = library.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Synthetic Astronomy",
                    CourseExamProfile(examEnabled = true, examDate = examDate.toString()),
                    listOf(tbBook.id, slideBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }

            fun makeVerifiedDrill(title: String, count: Int): ExamPointDrill {
                val quoteText = "$title: A synthetic textbook explanation of $title in detail."
                val cit = CourseCitationRef(tbBook.id, tbBook.title, CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quoteText.length, quote = quoteText)
                val rows = (1..count).map { i ->
                    TeachingChoice(
                        id = "c$i",
                        stem = "Question $i about $title?",
                        options = listOf("A", "B", "C", "D").map { l ->
                            TeachingChoiceOption(l, "Opt $l", l == "A", "Reason $l", cit)
                        },
                    )
                }
                return ExamPointDrill(
                    choices = rows,
                    essay = null,
                    missingChoices = (3 - count).coerceAtLeast(0),
                    essayMissing = false,
                    discards = emptyMap(),
                    checked = count,
                    agreed = count,
                    emptyReason = if (count == 0) "核对全部拒掉" else null,
                    generationVersion = 2,
                )
            }

            val points = library.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL }
            assertEquals(4, points.size)
            val pointA = points[0] // starts with 3 verified questions
            val pointB = points[1] // starts NEVER_GENERATED -> fail -> retry -> succeed
            val pointC = points[2] // starts DROPPED_OR_FAILED -> concurrent duplicate clicks -> 1 request

            library.withCourseDatabase { db ->
                CourseStore.saveTopicPack(
                    db,
                    pointA.topicId,
                    CourseTopicPack(pointA.topicId, "s", "", drill = makeVerifiedDrill(pointA.title, 3)),
                    pointA.packSourcesHash.orEmpty(),
                )
                CourseStore.saveTopicPack(
                    db,
                    pointC.topicId,
                    CourseTopicPack(pointC.topicId, "s", "", drill = makeVerifiedDrill(pointC.title, 0).copy(checked = 2, discards = mapOf("answer_mismatch" to 2))),
                    pointC.packSourcesHash.orEmpty(),
                )
                ExamDailyStateStore.writeMinutes(db, ExamDailyStateStore.SHARED_BUDGET_ID, 60)
                ExamDailyStateStore.mergePins(db, courseId, listOf(ExamTaskPin(pointA.topicId, today)))
            }

            val beforePins = library.withCourseDatabase { db -> ExamDailyStateStore.read(db, courseId) }
            val beforeScheduleIds = ExamDailyHome.loadDay(library, today)!!.today.courses.single().lines.size
            val beforePointAChoices = library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack!!.drill!!.choices
            val beforeCountdownOrder = library.courseDetail(courseId).countdownPlan?.rankedTopics?.map { it.topicId }

            val controller = TextbookController(library)
            controller.openCourse(courseId)

            // 1. Failure on pointB -> transitions to DROPPED_OR_FAILED, survives reopen, leaves pointA & schedule unchanged
            val failExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult =
                    CourseServerCallResult(null, "模型服务超时")
            }
            controller.generateExamPointDrill(courseId, pointB.topicId, failExplainer)

            val reopenedAfterFail = TextbookLibrary(libDir, lazyPdfExtras = false)
            val pointBAfterFail = reopenedAfterFail.courseDetail(courseId).examinableTopics.single { it.topicId == pointB.topicId }
            val pointBFailDisplay = ExamPointDrillLocal.classifyQuestionState(pointBAfterFail)
            assertEquals(ExamPointQuestionState.DROPPED_OR_FAILED, pointBFailDisplay.state)
            assertTrue(pointBFailDisplay.statusText.contains("模型服务超时"))
            assertEquals("重试出题", pointBFailDisplay.actionLabel)
            assertFalse(ExamPointDrillLocal.isCompleted(pointBAfterFail), "Failed point must remain retryable in bulk too")

            // 2. Retry on pointB -> sends retryAttempt=1, succeeds with 3 verified choices, pointA & schedule unchanged
            val observedRetryAttempts = mutableListOf<Int>()
            val successExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    observedRetryAttempts += (input["retryAttempt"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 0
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(makeVerifiedDrill(title, 3)), null)
                }
            }
            controller.generateExamPointDrill(courseId, pointB.topicId, successExplainer)
            assertEquals(listOf(1), observedRetryAttempts)

            val afterRetryDetail = library.courseDetail(courseId)
            val pointBAfterRetry = afterRetryDetail.examinableTopics.single { it.topicId == pointB.topicId }
            val pointBReady = ExamPointDrillLocal.classifyQuestionState(pointBAfterRetry)
            assertEquals(ExamPointQuestionState.HAS_QUESTIONS, pointBReady.state)
            assertEquals(3, pointBReady.verifiedChoiceCount)
            assertTrue(pointBReady.statusText.contains("3 道单选"))

            // Other points' questions and schedule are completely unchanged
            val pointAAfterRetry = afterRetryDetail.examinableTopics.single { it.topicId == pointA.topicId }
            assertEquals(beforePointAChoices, pointAAfterRetry.pack!!.drill!!.choices)
            assertEquals(beforePins, library.withCourseDatabase { db -> ExamDailyStateStore.read(db, courseId) })
            assertEquals(beforeCountdownOrder, afterRetryDetail.countdownPlan?.rankedTopics?.map { it.topicId })
            assertEquals(beforeScheduleIds, ExamDailyHome.loadDay(library, today)!!.today.courses.single().lines.size)

            // 3. Duplicate rapid clicks on pointC -> deduplicated to exactly 1 server call
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val callCount = AtomicInteger(0)
            val dedupExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    callCount.incrementAndGet()
                    started.complete(Unit)
                    gate.await()
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(makeVerifiedDrill(title, 2)), null)
                }
            }
            val jobs = (1..3).map { idx ->
                launch {
                    if (idx > 1) started.await()
                    controller.generateExamPointDrill(courseId, pointC.topicId, dedupExplainer)
                }
            }
            started.await()
            assertTrue(pointC.topicId in controller.state.value.activeExamDrillTopicIds)
            delay(50)
            gate.complete(Unit)
            jobs.joinAll()

            assertEquals(1, callCount.get(), "Duplicate clicks on the same point must issue only one request")
            assertFalse(pointC.topicId in controller.state.value.activeExamDrillTopicIds)
            val pointCAfter = library.courseDetail(courseId).examinableTopics.single { it.topicId == pointC.topicId }
            assertEquals(2, pointCAfter.pack!!.drill!!.choices.size)

            // 4. Existing questions on pointA must NEVER decrease on failure, fewer choices, or all-dropped response
            controller.generateExamPointDrill(courseId, pointA.topicId, failExplainer)
            assertEquals(3, library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack!!.drill!!.choices.size)

            val fewerExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(makeVerifiedDrill(title, 1)), null)
                }
            }
            controller.generateExamPointDrill(courseId, pointA.topicId, fewerExplainer)
            assertEquals(3, library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack!!.drill!!.choices.size)

            val droppedExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(makeVerifiedDrill(title, 0)), null)
                }
            }
            controller.generateExamPointDrill(courseId, pointA.topicId, droppedExplainer)
            assertEquals(3, library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack!!.drill!!.choices.size)

            val moreExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(makeVerifiedDrill(title, 4)), null)
                }
            }
            controller.generateExamPointDrill(courseId, pointA.topicId, moreExplainer)
            assertEquals(4, library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack!!.drill!!.choices.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun lateTopicPackRefreshPreservesConcurrentlyGeneratedDrillAndViceVersa() = runBlocking {
        val dir = Files.createTempDirectory("coach-drill-refresh-race-")
        try {
            val libDir = dir.resolve("lib")
            val library = TextbookLibrary(libDir, lazyPdfExtras = false)
            val terms = listOf("Tidal locking", "Lunar phase")
            val tbFile = dir.resolve("Astro-Textbook.md")
            Files.writeString(tbFile, terms.joinToString("\n\n") { "$it: A synthetic textbook explanation of $it in detail." })
            val slideFile = dir.resolve("Week1-Slides.md")
            Files.writeString(slideFile, terms.joinToString("\n\n") { "Week 1 slides discuss $it." })
            val tbBook = library.stageBookImport(tbFile).book
            val slideBook = library.stageBookImport(slideFile).book
            val courseId = library.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Synthetic Astronomy",
                    CourseExamProfile(examEnabled = true),
                    listOf(tbBook.id, slideBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }
            val points = library.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL }
            assertEquals(2, points.size)
            val pointA = points[0]
            val pointB = points[1]

            fun verifiedDrillFor(title: String): ExamPointDrill {
                val quoteText = "$title: A synthetic textbook explanation of $title in detail."
                val cit = CourseCitationRef(tbBook.id, tbBook.title, CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quoteText.length, quote = quoteText)
                return ExamPointDrill(
                    choices = (1..3).map { i ->
                        TeachingChoice(
                            id = "c$i",
                            stem = "Question $i about $title?",
                            options = listOf("A", "B", "C", "D").map { l ->
                                TeachingChoiceOption(l, "Opt $l", l == "A", "Reason $l", cit)
                            },
                        )
                    },
                    essay = null, missingChoices = 0, essayMissing = false,
                    discards = emptyMap(), checked = 3, agreed = 3, emptyReason = null,
                    generationVersion = 2,
                )
            }

            // Scenario A: single-point drill starts -> user clicks "先读这一节" -> background refresh hangs ->
            // drill finishes & persists 3 verified choices -> refresh times out & falls back to offline pack ->
            // 3 verified choices MUST NOT be wiped out.
            val drillStartedA = CompletableDeferred<Unit>()
            val drillGateA = CompletableDeferred<Unit>()
            val refreshStartedA = CompletableDeferred<Unit>()
            val refreshGateA = CompletableDeferred<Unit>()
            val refreshDoneA = CompletableDeferred<Unit>()
            val raceExplainerA = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    drillStartedA.complete(Unit)
                    drillGateA.await()
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(verifiedDrillFor(title)), null)
                }
                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult {
                    refreshStartedA.complete(Unit)
                    refreshGateA.await()
                    return CourseServerCallResult(null, "timeout")
                }
            }

            val controller = TextbookController(library)
            controller.openCourse(courseId)

            val drillJobA = launch {
                controller.generateExamPointDrill(courseId, pointA.topicId, raceExplainerA)
            }
            drillStartedA.await()
            controller.openCourseTopic(courseId, pointA.topicId, raceExplainerA)
            refreshStartedA.await()

            drillGateA.complete(Unit)
            drillJobA.join()
            assertEquals(3, library.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }.pack?.drill?.choices?.size)

            refreshGateA.complete(Unit)
            // Also run an explicit refresh call that times out so we deterministically await completion
            controller.refreshCourseTopicPack(courseId, pointA.topicId, raceExplainerA)
            refreshDoneA.complete(Unit)

            val reopenedA = TextbookLibrary(libDir, lazyPdfExtras = false)
            val afterTimeoutA = reopenedA.courseDetail(courseId).examinableTopics.single { it.topicId == pointA.topicId }
            assertEquals(3, afterTimeoutA.pack?.drill?.choices?.size, "Late timed-out refresh must preserve concurrently generated choices")

            // Scenario B: reverse direction — refresh saves serverBacked reading pack while drill is in flight;
            // when drill finishes, BOTH the serverBacked reading pack summary AND the 3 verified choices survive.
            val drillStartedB = CompletableDeferred<Unit>()
            val drillGateB = CompletableDeferred<Unit>()
            val serverSummary = "服务端刷新后的精讲摘要"
            val raceExplainerB = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    drillStartedB.complete(Unit)
                    drillGateB.await()
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    return CourseServerCallResult(ExamPointDrillLocal.encode(verifiedDrillFor(title)), null)
                }
                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult {
                    val quoteText = "${pointB.title}: A synthetic textbook explanation of ${pointB.title} in detail."
                    val body = buildJsonObject {
                        put("topicId", pointB.topicId)
                        put("summary", serverSummary)
                        put("authorityNotice", "教材优先")
                        put("citations", buildJsonArray {
                            add(buildJsonObject {
                                put("bookId", tbBook.id)
                                put("bookTitle", tbBook.title)
                                put("role", "CORE_TEXTBOOK")
                                put("page", 1)
                                put("startUtf16", 0)
                                put("endUtf16", quoteText.length)
                                put("quote", quoteText)
                            })
                        })
                    }
                    return CourseServerCallResult(body, null)
                }
            }
            val drillJobB = launch {
                controller.generateExamPointDrill(courseId, pointB.topicId, raceExplainerB)
            }
            drillStartedB.await()
            controller.refreshCourseTopicPack(courseId, pointB.topicId, raceExplainerB)
            drillGateB.complete(Unit)
            drillJobB.join()

            val afterBothB = library.courseDetail(courseId).examinableTopics.single { it.topicId == pointB.topicId }
            assertEquals(3, afterBothB.pack?.drill?.choices?.size)
            assertEquals(serverSummary, afterBothB.pack?.summary)
            assertTrue(afterBothB.pack?.serverBacked == true)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun legacyPointKeepsUnknownQuestionStateAfterReadingUntilDrillIsActuallyGenerated() = runBlocking {
        val dir = Files.createTempDirectory("coach-drill-legacy-read-")
        try {
            val libDir = dir.resolve("lib")
            val library = TextbookLibrary(libDir, lazyPdfExtras = false)
            val terms = listOf("Tidal locking", "Lunar phase")
            val tbFile = dir.resolve("Astro-Textbook.md")
            Files.writeString(tbFile, terms.joinToString("\n\n") { "$it: A synthetic textbook explanation of $it in detail." })
            val slideFile = dir.resolve("Week1-Slides.md")
            Files.writeString(slideFile, terms.joinToString("\n\n") { "Week 1 slides discuss $it." })
            val tbBook = library.stageBookImport(tbFile).book
            val slideBook = library.stageBookImport(slideFile).book
            val courseId = library.withCourseDatabase { db ->
                val (cid, _) = CourseStore.createCourse(
                    db,
                    "Synthetic Astronomy",
                    CourseExamProfile(examEnabled = true),
                    listOf(tbBook.id, slideBook.id),
                )
                CourseAutoAligner.alignLocally(db, cid)
                cid
            }
            val points = library.courseDetail(courseId).examinableTopics
                .filter { it.weekLabel == CourseExamPoints.LABEL }
            assertEquals(2, points.size)
            val legacyPackTopic = points[0]
            val legacyDrillTopic = points[1]

            val legacyEmptyDrill = ExamPointDrill(
                choices = emptyList(), essay = null, missingChoices = 3, essayMissing = false,
                discards = emptyMap(), checked = 0, agreed = 0, emptyReason = null, generationVersion = 1,
            )
            library.withCourseDatabase { db ->
                db.prepareStatement("UPDATE course_topics SET pack_payload_json=? WHERE topic_id=?").use { sql ->
                    sql.setString(1, """{"topicId":"${legacyPackTopic.topicId}","summary":"legacy schema without policy"}""")
                    sql.setString(2, legacyPackTopic.topicId)
                    sql.executeUpdate()
                }
                CourseStore.saveTopicPack(
                    db,
                    legacyDrillTopic.topicId,
                    CourseTopicPack(legacyDrillTopic.topicId, "s", "", drill = legacyEmptyDrill),
                    legacyDrillTopic.packSourcesHash.orEmpty(),
                )
            }

            // Before clicking "先读这一节": both show 「暂无题」
            val beforeMap = library.courseDetail(courseId).examinableTopics.associateBy { it.topicId }
            assertEquals("暂无题", ExamPointDrillLocal.classifyQuestionState(beforeMap.getValue(legacyPackTopic.topicId)).statusText)
            assertEquals("暂无题", ExamPointDrillLocal.classifyQuestionState(beforeMap.getValue(legacyDrillTopic.topicId)).statusText)

            val offlineExplainer = object : BookExplainer(library = library) {
                init {
                    identity = DesktopIdentity("http://127.0.0.1:18791", PairedCredentials("dev", "tok"))
                    loaded = true
                }
                override suspend fun load() { loaded = true }
                override suspend fun courseTopicPack(input: JsonObject): CourseServerCallResult =
                    CourseServerCallResult(null, "timeout")
                override suspend fun examPointDrill(input: JsonObject): CourseServerCallResult {
                    val title = (input["topicTitle"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    val quoteText = "$title: A synthetic textbook explanation of $title in detail."
                    val cit = CourseCitationRef(tbBook.id, tbBook.title, CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quoteText.length, quote = quoteText)
                    val drill = ExamPointDrill(
                        choices = (1..3).map { i ->
                            TeachingChoice("c$i", "Q$i about $title?", listOf("A", "B", "C", "D").map { l ->
                                TeachingChoiceOption(l, "Opt $l", l == "A", "Reason $l", cit)
                            })
                        },
                        essay = null, missingChoices = 0, essayMissing = false,
                        discards = emptyMap(), checked = 3, agreed = 3, emptyReason = null,
                        generationVersion = 2,
                    )
                    return CourseServerCallResult(ExamPointDrillLocal.encode(drill), null)
                }
            }

            val controller = TextbookController(library)
            controller.openCourse(courseId)

            // User clicks "先读这一节" on both legacy topics and refreshes reading pack, then returns to map
            controller.openCourseTopic(courseId, legacyPackTopic.topicId, offlineExplainer)
            controller.refreshCourseTopicPack(courseId, legacyPackTopic.topicId, offlineExplainer)
            controller.openCourseTopic(courseId, legacyDrillTopic.topicId, offlineExplainer)
            controller.refreshCourseTopicPack(courseId, legacyDrillTopic.topicId, offlineExplainer)
            controller.openCourse(courseId)

            val afterReadReopened = TextbookLibrary(libDir, lazyPdfExtras = false)
            val afterReadMap = afterReadReopened.courseDetail(courseId).examinableTopics.associateBy { it.topicId }
            val legacyPackAfterRead = ExamPointDrillLocal.classifyQuestionState(afterReadMap.getValue(legacyPackTopic.topicId))
            assertEquals(ExamPointQuestionState.UNKNOWN_LEGACY, legacyPackAfterRead.state)
            assertEquals("暂无题", legacyPackAfterRead.statusText)
            assertTrue(legacyPackAfterRead.showReadFirst)

            val legacyDrillAfterRead = ExamPointDrillLocal.classifyQuestionState(afterReadMap.getValue(legacyDrillTopic.topicId))
            assertEquals(ExamPointQuestionState.UNKNOWN_LEGACY, legacyDrillAfterRead.state)
            assertEquals("暂无题", legacyDrillAfterRead.statusText)
            assertTrue(legacyDrillAfterRead.showReadFirst)

            // Once the user actually triggers drill generation, unknown flag clears and transitions to HAS_QUESTIONS
            controller.generateExamPointDrill(courseId, legacyPackTopic.topicId, offlineExplainer)
            val afterGenerate = library.courseDetail(courseId).examinableTopics.single { it.topicId == legacyPackTopic.topicId }
            val afterGenerateDisplay = ExamPointDrillLocal.classifyQuestionState(afterGenerate)
            assertEquals(ExamPointQuestionState.HAS_QUESTIONS, afterGenerateDisplay.state)
            assertEquals(3, afterGenerateDisplay.verifiedChoiceCount)
            assertFalse(afterGenerate.pack?.drillHistoryUnknown == true)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun sample(choices: Int, missing: Int): ExamPointDrill {
        val rows = (1..choices).map { index ->
            TeachingChoice(
                id = "c$index",
                stem = "Why does a lower input cost move the curve $index?",
                options = listOf("A", "B", "C", "D").map { letter ->
                    TeachingChoiceOption(letter, "option $letter", letter == "A", "because $letter", citation)
                },
            )
        }
        return ExamPointDrill(
            choices = rows,
            essay = EssayOutline(
                thesis = "Cheaper inputs change the amount offered.",
                paragraphs = listOf(
                    EssayOutlineParagraph("Firms offer more when an input gets cheaper.", citation),
                    EssayOutlineParagraph("Buyers still want less at a higher price.", citation),
                ),
            ),
            missingChoices = missing,
            essayMissing = false,
            discards = emptyMap(),
            checked = choices,
            agreed = choices,
            emptyReason = null,
        )
    }

    private fun point(id: String, drill: ExamPointDrill) = CourseTopicEntry(
        topicId = id,
        collectionId = "course",
        weekLabel = CourseExamPoints.LABEL,
        weekNum = null,
        ord = 1,
        title = "point",
        examStatus = CourseTopicStatus.EXAMINABLE,
        userLocked = false,
        pack = CourseTopicPack(topicId = id, summary = "s", authorityNotice = "", drill = drill),
    )
}
