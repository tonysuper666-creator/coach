package com.coach.server

import com.coach.domain.*
import com.coach.ai.*
import com.coach.core.LedgerActor
import com.coach.store.LedgerStore
import com.coach.store.SourcePage
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class ReaderExplanationTest {
    private val pack = SourcePack(listOf(SourcePage("synthetic-slides", 4, "Synthetic pears grow in the orchard.")))
    private fun payload(text: String, vararg anchors: String = arrayOf("S1")) = json(
        "paragraphs" to JsonArray(listOf(json("text" to text, "anchors" to JsonArray(anchors.map(::JsonPrimitive)))))
    ).toString()

    @Test fun fullLessonRetainsNinetyFourBlocksThroughTheRealSourceSandbox(): Unit = runBlocking {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Mac"))
        Harness().use { h ->
            val pages = (1..94).map { n ->
                val page = (n - 1) / 14 + 1
                SourcePage("${"a".repeat(64)}:p$page:${n * 100}", page, "Self authored plant process $n.")
            }
            val reader = ReaderExplanation(h.actor, BridgeClient(BridgeConfig(h.stub.baseUrl)))
            h.stub.stream(1, payload("这些过程共同组成这一节。", "S1", "S94"), StubTutor.terminal("complete"), StubTutor.DONE)
            val result = reader.explainLesson("d", json("requestId" to "ab12", "kind" to "lesson"), pages,
                com.coach.domain.scope.VisibleScope.learner(), sourcesCurrent = { true })
            assertEquals(listOf(pages.first().docId, pages.last().docId),
                result.getValue("sources").jsonArray.map { it.jsonObject.str("docId") })
            assertEquals(1, h.stub.requests)
            val system = Json.parseToJsonElement(h.stub.requestBodies.single()).jsonObject.getValue("messages").jsonArray
                .single { it.jsonObject.str("role") == "system" }.jsonObject.str("content")
            pages.forEach { assertTrue(system.contains(it.text)) }
        }
    }

    @Test fun explainLessonAcceptsMultiParagraphPayloadAndPreservesAllCitations(): Unit = runBlocking {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Mac"))
        Harness().use { h ->
            val pages = (1..94).map { n ->
                val page = (n - 1) / 14 + 1
                SourcePage("${"a".repeat(64)}:p$page:${n * 100}", page, "Self authored plant process $n.")
            }
            val reader = ReaderExplanation(h.actor, BridgeClient(BridgeConfig(h.stub.baseUrl)))
            val fourParagraphs = json("paragraphs" to JsonArray(listOf(
                json("text" to "第一部分先讲起点。", "anchors" to JsonArray(listOf(JsonPrimitive("S1")))),
                json("text" to "第二部分展开核心关系。", "anchors" to JsonArray(listOf(JsonPrimitive("S25")))),
                json("text" to "第三部分说明条件变化。", "anchors" to JsonArray(listOf(JsonPrimitive("S60")))),
                json("text" to "第四部分总结全节要点。", "anchors" to JsonArray(listOf(JsonPrimitive("S94")))),
            ))).toString()
            h.stub.stream(1, fourParagraphs, StubTutor.terminal("complete"), StubTutor.DONE)
            val result = reader.explainLesson("d", json("requestId" to "ab13", "kind" to "lesson"), pages,
                com.coach.domain.scope.VisibleScope.learner(), sourcesCurrent = { true })
            assertEquals(listOf(pages[0].docId, pages[24].docId, pages[59].docId, pages[93].docId),
                result.getValue("sources").jsonArray.map { it.jsonObject.str("docId") })
            assertEquals(1, h.stub.requests)
        }
    }

    @Test fun longSelectionCitationsKeepDistinctVerifiedSentencesInOneBlock() {
        val raw = "Unrelated. ".repeat(220) + "A lantern glows. A bell rings."
        val pack = SourcePack(listOf(SourcePage("book:p25:0", 25, raw)))
        val payload = """{"paragraphs":[{"text":"灯亮了。","anchors":["S1"],"quotes":{"S1":"lantern glows"}},{"text":"钟响了。","anchors":["S1"],"quotes":{"S1":"bell rings"}}]}"""
        val (answer, cites) = assertNotNull(checkedReaderPayload(payload, pack, sentenceSources = true))
        assertTrue("【S2】" in answer)
        assertEquals(listOf("A lantern glows.", "A bell rings."), cites.map { it.jsonObject.str("quote") })
        assertNull(checkedReaderPayload(payload.replace("bell rings", "missing"), pack, sentenceSources = true))
    }

    @Test fun checkedReaderPayloadHonorsMaxParagraphsLimit() {
        fun multi(count: Int) = json("paragraphs" to JsonArray((1..count).map {
            json("text" to "第 $it 段有依据。", "anchors" to JsonArray(listOf(JsonPrimitive("S1"))))
        })).toString()
        val defaultReasons = mutableListOf<ReaderFormatReason>()
        assertNull(checkedReaderPayload(multi(3), pack, onReject = defaultReasons::add))
        assertEquals(listOf(ReaderFormatReason.PARAGRAPH_COUNT), defaultReasons)

        assertNotNull(checkedReaderPayload(multi(6), pack, maxParagraphs = 6))
        val lessonReasons = mutableListOf<ReaderFormatReason>()
        assertNull(checkedReaderPayload(multi(7), pack, maxParagraphs = 6, onReject = lessonReasons::add))
        assertEquals(listOf(ReaderFormatReason.PARAGRAPH_COUNT), lessonReasons)
    }

    @Test fun rawTabMatchesFinalValidationWithoutCountingAsBodyProgress() {
        val prefix = "{\"paragraphs\":[{\"text\":\""
        val body = "的解释。"
        val suffix = "\",\"anchors\":[\"S1\"]}]}"
        val raw = prefix + "有依据\t" + body + suffix
        assertEquals("有依据\t${body}【S1】", assertNotNull(checkedReaderPayload(raw, pack)).first)
        val progress = ReaderBodyProgress()
        assertFalse(progress.push(prefix))
        assertTrue(progress.push("有依据"))
        assertFalse(progress.push("\t"), "A raw tab must not renew the content deadline")
        assertFalse(progress.invalid, "The final validator accepts this raw tab")
        assertTrue(progress.push(body))
        assertFalse(progress.push(suffix))
        assertFalse(progress.invalid)
    }

    @Test fun structuredOutputRequiresDeclaredCitationsAndPreservesTheWholeAnswerGate() {
        val valid = payload("“Synthetic pears”是这里的例子。")
        assertEquals("“Synthetic pears”是这里的例子。【S1】", checkedReaderPayload(valid, pack)!!.first)
        assertEquals(4, checkedReaderPayload(valid, pack)!!.second.single().jsonObject.num("pdfPage"))
        for (invalid in listOf(
            payload("“合成梨”是这里的例子。"), // The observed paraphrase-in-quotes failure must still refuse.
            payload("“synthetic pears”是这里的例子。"),
            payload("不存在的来源。", "S9"), payload("未声明来源。", *emptyArray()),
            payload("自行嵌入依据。【S1】"), payload("PDF page 99 says this."),
            payload("有依据。\n\nWait, I should correct the formatting."),
            "{\"paragraphs\":[{\"text\":\"有依据。\",\"anchors\":[\"S1\"]},{\"text\":\"漏引。\",\"anchors\":[]}]}",
            "{\"paragraphs\":[{\"text\":\"有依据。\",\"anchors\":[\"S1\"]}],\"correction\":\"uncited\"}",
            valid + "\nWait, I should correct the formatting.",
            "有依据。【S1】\n\nWait, I should correct the formatting."
        )) assertNull(checkedReaderPayload(invalid, pack), invalid)
    }
    @Test fun diagnosticCodesDistinguishRefusalsWithoutLeakingContentOrChangingValidation() {
        val cases = listOf(
            "PRIVATE " + "x".repeat(12_000) to ReaderFormatReason.PAYLOAD_SIZE,
            "PRIVATE invalid JSON" to ReaderFormatReason.PAYLOAD_JSON,
            "{\"paragraphs\":[],\"PRIVATE\":true}" to ReaderFormatReason.ROOT_FIELDS,
            payload("PRIVATE\nline") to ReaderFormatReason.PARAGRAPH_TEXT,
            payload("PRIVATE", "S99") to ReaderFormatReason.ANCHORS,
            payload("PRIVATE page 99") to ReaderFormatReason.ANSWER_LOCATOR,
            payload("“PRIVATE fabricated quotation”") to ReaderFormatReason.ANSWER_CITATION,
        )
        for ((input, expected) in cases) {
            val reasons = mutableListOf<ReaderFormatReason>()
            assertNull(checkedReaderPayload(input, pack, reasons::add))
            assertEquals(listOf(expected), reasons)
            assertFalse(reasons.single().name.contains("PRIVATE"))
        }
        val reasons = mutableListOf<ReaderFormatReason>()
        assertNotNull(checkedReaderPayload(payload("有依据的说明。"), pack, reasons::add))
        assertNotNull(checkedReaderPayload("{\"paragraphs\":[]}", pack, reasons::add))
        assertTrue(reasons.isEmpty())
        assertEquals(ReaderFormatReason.STREAM_JSON, ReaderFormat().reason)
    }

    @Test fun cleanMarkdownJsonFenceAcceptedWhilePreambleAndTrailingTextStayRejected(): Unit = runBlocking {
        val inner = payload("“Synthetic pears”是这里的例子。")
        for (wrapped in listOf(
            "```json\n$inner\n```",
            "```JSON\r\n$inner\r\n```",
            "```\n$inner\n```",
        )) {
            val parsed = assertNotNull(checkedReaderPayload(wrapped, pack), wrapped)
            assertEquals("“Synthetic pears”是这里的例子。【S1】", parsed.first)
            assertEquals(4, parsed.second.single().jsonObject.num("pdfPage"))
        }

        val guideInner = """{"brief":["一"],"recap":"提要","paragraphs":[{"text":"“Synthetic pears”是这里的例子。","anchors":["S1"]}]}"""
        assertNotNull(checkedGuidePayload("```json\n$guideInner\n```", pack))
        val structInner = """{"sections":[{"startBlockId":"S1","title":"第一节"}]}"""
        assertNotNull(checkedStructurePayload("```json\n$structInner\n```", pack))

        for (bad in listOf(
            "Here is the answer:\n```json\n$inner\n```",
            "```json\n$inner\n```\nWait, I should correct the formatting.",
            "```python\n$inner\n```",
            "```json\n$inner",
            "```json\n${payload("“Synthetic apples”并不在原文。")}\n```",
            "```json\n${payload("PDF page 99 says this.")}\n```",
        )) {
            assertNull(checkedReaderPayload(bad, pack), bad)
        }

        Harness().use { h ->
            h.stub.stream(1, "```json\n${payload("有依据的解释。")}\n```", StubTutor.terminal("complete"), StubTutor.DONE)
            val answer = h.reader.explain(
                "d",
                "c",
                json("requestId" to "af12", "kind" to "explain"),
                "Synthetic pears",
                pack.pages,
                com.coach.domain.scope.VisibleScope.learner(),
            )
            assertTrue(answer.str("text").contains("有依据的解释。"))
            assertEquals(4, answer.getValue("sources").jsonArray.single().jsonObject.num("pdfPage"))
            assertEquals(1, h.stub.requests)
        }
    }
    @Test fun insufficientEvidenceReturnsFixedUncitedResponseWithoutRetry() = runBlocking {
        Harness().use { h ->
            h.stub.stream(1, """{"paragraphs":[]}""", StubTutor.terminal("complete"), StubTutor.DONE)
            val answer = h.reader.explain("d", "c", json("requestId" to "ae", "kind" to "explain"),
                "Synthetic pears", pack.pages, com.coach.domain.scope.VisibleScope.learner())
            assertEquals("依据不足，无法确认。", answer.str("text"))
            assertTrue(answer.getValue("sources").jsonArray.isEmpty())
            assertEquals(1, h.stub.requests)
            assertNull(checkedReaderPayload("""{"paragraphs":[],"extra":"unsupported claim"}""", pack))
        }
    }
    @Test fun citationsAndVerbatimQuotesMustAllBelongToVisiblePages() {
        val result = checkedReaderAnswer("“Synthetic pears”是这里的例子。【S1】", pack)!!
        assertEquals(4, result.second.single().jsonObject.num("pdfPage"))
        for (invalid in listOf("没有依据的段落。", "编造页。【S9】", "“Synthetic apples”并不在原文。【S1】",
            "好的一段。【S1】\n\n没有依据的第二段。", "PDF page 99 says this.【S1】"))
            assertNull(checkedReaderAnswer(invalid, pack), invalid)
    }
    @Test fun onlyUsedAnchorsAreReturnedAndSourceVersionsChangeWithText() {
        val two = SourcePack(pack.pages + SourcePage("synthetic-book", 8, "Another synthetic page."))
        assertEquals("synthetic-book", checkedReaderAnswer("另一种说法。【S2】", two)!!.second.single().jsonObject.str("docId"))
        assertNotEquals(notesVersion("Synthetic A"), notesVersion("Synthetic B"))
        assertEquals(notesVersion("Synthetic A"), notesVersion("Synthetic A"))
    }
    private class Harness : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = LedgerStore(Files.createTempDirectory("reader-synthetic-"))
        val actor = LedgerActor(scope, store)
        val stub = StubTutor()
        // Model/contract tests run on any host; SourceReadSandboxTest owns real OS isolation checks.
        val reader = ReaderExplanation(actor, BridgeClient(BridgeConfig(stub.baseUrl)), readSources = { pack, _ -> pack })
        override fun close() { runBlocking { actor.close() }; scope.cancel(); stub.close() }
    }
    @Test fun explicitSelectionUsesVisibleCoursePagesAndNeverStartsWithoutEvidence() = runBlocking {
        Harness().use { h ->
            val request = json("requestId" to "aa", "kind" to "explain")
            val private = SourcePage("sealed", 1, "Synthetic confidential key", learnerVisible = false)
            assertTrue(h.reader.explain("d", "c", request, "Synthetic", listOf(private), com.coach.domain.scope.VisibleScope.learner()).str("text").contains("无法确认"))
            assertEquals(0, h.stub.requests)
            // A page outside the (narrowed) scope is refused even though the page itself is learner-visible.
            val outside = com.coach.domain.scope.VisibleScope.learner().narrowToPages(pack.pages.first().docId, 900..999)
            assertTrue(h.reader.explain("d", "c", request, "Synthetic", pack.pages, outside).str("text").contains("无法确认"))
            assertEquals(0, h.stub.requests)
            h.stub.stream(1, payload("“Synthetic pears”是课件中的例子。"), StubTutor.terminal("complete"), StubTutor.DONE)
            val answer = h.reader.explain("d", "c", request, "Synthetic pears", pack.pages + private, com.coach.domain.scope.VisibleScope.learner())
            assertTrue(answer.str("text").contains("Synthetic pears"))
            assertEquals(4, answer["sources"]!!.jsonArray.single().jsonObject.num("pdfPage"))
            assertEquals(1, h.stub.requests)
            assertFalse(h.stub.requestBodies.single().contains("confidential"))
            h.stub.httpError(503)
            assertTrue(h.reader.explain("d", "c", json("requestId" to "ab", "kind" to "example"), "Synthetic", pack.pages, com.coach.domain.scope.VisibleScope.learner()).str("text").contains("无法确认"))
            h.stub.stream(1, payload("恢复后返回的解释。"), StubTutor.terminal("complete"), StubTutor.DONE)
            assertTrue(h.reader.explain("d", "c", json("requestId" to "ac", "kind" to "example"), "Synthetic", pack.pages, com.coach.domain.scope.VisibleScope.learner()).str("text").contains("恢复后"))
            assertTrue(h.actor.execute { events("c") }.isEmpty(), "AI must not change quiz or mastery state")
        }
    }
    @Test fun filteredSelectionCannotBorrowAnUnrelatedVisibleAnchor() = runBlocking {
        Harness().use { h ->
            val request = json("requestId" to "aa", "kind" to "explain")
            val private = SourcePage("private", 1, "Synthetic confidential key", learnerVisible = false)
            val later = SourcePage("later", 9, "Synthetic unlearned chapter")
            val scope = com.coach.domain.scope.VisibleScope.learner().narrowToPages("synthetic-slides", 4..4)
            for (quote in listOf(private.text, later.text, "", "not provided")) {
                val result = h.reader.explain("d", "c", request, quote, pack.pages + private + later, scope)
                assertTrue(result.str("text").contains("无法确认"))
                assertTrue(result.getValue("sources").jsonArray.isEmpty())
            }
            // The pack's six-page budget can also remove a selected page after scope filtering.
            val crowded = (1..6).map { SourcePage("public-$it", it, "Other synthetic material", score = 10.0) } +
                SourcePage("dropped", 7, "Synthetic dropped selection")
            assertTrue(h.reader.explain("d", "c", request, "Synthetic dropped selection", crowded,
                com.coach.domain.scope.VisibleScope.learner()).str("text").contains("无法确认"))
            assertEquals(0, h.stub.requests, "Refuse before any model or retry")
        }
    }

    @Test fun cancellationIsDeviceScopedAndAlsoWorksBeforeTheRequestArrives() = runBlocking {
        Harness().use { h ->
            h.reader.cancel("d", "c", "aa")
            assertEquals("追问已取消。", h.reader.explain("d", "c", json("requestId" to "aa", "kind" to "explain"), "Synthetic", pack.pages, com.coach.domain.scope.VisibleScope.learner()).str("text"))
            assertEquals(0, h.stub.requests)
            h.stub.stream(200, "{\"paragraphs\":[{\"text\":\"", *Array(30) { "Partial synthetic paragraph " }, StubTutor.terminal("complete"), StubTutor.DONE)
            val pending = async(Dispatchers.Default) {
                h.reader.explain("d", "c", json("requestId" to "ab", "kind" to "explain"), "Synthetic", pack.pages, com.coach.domain.scope.VisibleScope.learner())
            }
            withTimeout(5_000) { while (h.stub.framesWritten == 0) delay(10) }
            h.reader.cancel("other-device", "c", "ab")
            assertTrue(pending.isActive)
            h.reader.cancel("d", "c", "ab")
            assertEquals("追问已取消。", withTimeout(5_000) { pending.await() }.str("text"))
            withTimeout(5_000) { while (!h.stub.aborted) delay(10) }
        }
    }

    @Test fun haikuCitationFailuresGetTwoAttemptsThenOneSonnetAttempt() = runBlocking {
        Harness().use { h ->
            val haiku = StubTutor.terminal("complete").replace("claude-sonnet-5-5", "claude-haiku-5-5")
            repeat(2) { h.stub.stream(1, payload("不接受虚构引用。", "S9"), haiku, StubTutor.DONE) }
            h.stub.stream(1, payload("最后一次有依据的解释。"), StubTutor.terminal("complete"), StubTutor.DONE)
            val answer = h.reader.explain("d", "c", json("requestId" to "ad", "kind" to "explain"), "Synthetic pears", pack.pages, com.coach.domain.scope.VisibleScope.learner())
            assertTrue(answer.str("text").contains("最后一次"))
            assertEquals(3, h.stub.requests)
            assertEquals(4, answer["sources"]!!.jsonArray.single().jsonObject.num("pdfPage"))
        }
    }

    @Test fun sonnetFormatFailureGetsExactlyOneMoreAttempt() = runBlocking {
        Harness().use { h ->
            h.stub.stream(1, payload("不接受虚构引用。", "S9"), StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.stream(1, payload("重试后有依据的解释。"), StubTutor.terminal("complete"), StubTutor.DONE)
            val answer = h.reader.explain("d", "c", json("requestId" to "a1", "kind" to "explain"), "Synthetic pears", pack.pages, com.coach.domain.scope.VisibleScope.learner())
            assertTrue(answer.str("text").contains("重试后"))
            assertEquals(2, h.stub.requests)
            repeat(2) { h.stub.stream(1, payload("不接受虚构引用。", "S9"), StubTutor.terminal("complete"), StubTutor.DONE) }
            val failed = h.reader.explain("d", "c", json("requestId" to "a2", "kind" to "explain"), "Synthetic pears", pack.pages, com.coach.domain.scope.VisibleScope.learner())
            assertTrue(failed.str("text").contains("无法确认"))
            assertEquals(4, h.stub.requests)
        }
    }

    @Test fun checkedGuideAndStructureValidateBlockIdsAndStrictMonotonicOrder() {
        val three = SourcePack(listOf(
            SourcePage("a".repeat(64) + ":p1:0", 1, "First paragraph on page one."),
            SourcePage("a".repeat(64) + ":p2:0", 2, "Second paragraph on page two."),
            SourcePage("a".repeat(64) + ":p3:0", 3, "Third paragraph on page three."),
        ))
        // Legacy guide payload (without hardPoints/summary) remains accepted and derives fallback summary
        val legacyGuide = """{"brief":["第一行","第二行"],"recap":"提要","paragraphs":[{"text":"解释。","anchors":["S1"]}]}"""
        val parsedLegacy = assertNotNull(checkedGuidePayload(legacyGuide, three))
        assertEquals(listOf("第一行", "第二行"), parsedLegacy.summary)
        assertTrue(parsedLegacy.hardPoints.isEmpty())

        // hardPoints strips non-existent IDs and fabricated quotes
        val mixedHpGuide = """{"brief":["要点"],"recap":"提要","summary":["一","二","三"],"hardPoints":[{"blockId":"S2","label":"难点","explanation":"这里解释第二段。"},{"blockId":"S9","label":"不存在","explanation":"假段"},{"blockId":"S1","label":"假引文","explanation":"“not in source”在这里。"}],"paragraphs":[{"text":"解释。","anchors":["S1"]}]}"""
        val parsedHp = assertNotNull(checkedGuidePayload(mixedHpGuide, three))
        assertEquals(1, parsedHp.hardPoints.size)
        assertEquals("a".repeat(64) + ":p2:0", parsedHp.hardPoints.single().blockId)
        assertEquals(listOf("一", "二", "三"), parsedHp.summary)

        // Structure validation: monotonic succeeds, non-monotonic / duplicate / unknown rejected
        val okStruct = checkedStructurePayload("""{"sections":[{"startBlockId":"S1","title":"节一"},{"startBlockId":"S3","title":"节二"}]}""", three)
        assertNotNull(okStruct)
        assertEquals(listOf(1, 3), okStruct.map { it.pdfPage })
        assertEquals(emptyList<CheckedStructureBoundary>(), checkedStructurePayload("""{"sections":[]}""", three))
        for (bad in listOf(
            """{"sections":[{"startBlockId":"S2","title":"乱序1"},{"startBlockId":"S1","title":"乱序2"}]}""",
            """{"sections":[{"startBlockId":"S2","title":"重复1"},{"startBlockId":"S2","title":"重复2"}]}""",
            """{"sections":[{"startBlockId":"S4","title":"越界"}]}""",
            """{"sections":[{"startBlockId":"S1","title":"PDF page 1"}]}""",
        )) {
            val reasons = mutableListOf<ReaderFormatReason>()
            assertNull(checkedStructurePayload(bad, three, reasons::add), bad)
            assertEquals(1, reasons.size)
        }
    }

    @Test fun friendGuideUsesHaikuMinimalEffortWhileOwnerAndSelectionKeepMedium(): Unit = runBlocking {
        Harness().use { h ->
            val pages = (1..5).map { n ->
                SourcePage("${"a".repeat(64)}:p32:${n * 100}", 32, "Synthetic section block $n with economic reasoning.")
            }
            val haikuTerminal = StubTutor.terminal("complete").replace("claude-sonnet-5-5", "claude-haiku-5-5")
            val guideReply = json(
                "brief" to JsonArray(listOf(JsonPrimitive("一"), JsonPrimitive("二"), JsonPrimitive("三"))),
                "recap" to JsonPrimitive("本节总结。"),
                "summary" to JsonArray(listOf(JsonPrimitive("结一"), JsonPrimitive("结二"))),
                "hardPoints" to JsonArray(listOf(json("blockId" to "S1", "label" to "核心", "explanation" to "首段给出主线。"))),
                "paragraphs" to JsonArray(listOf(
                    json("text" to "前半部分说明基础概念。", "anchors" to JsonArray(listOf(JsonPrimitive("S1"), JsonPrimitive("S2")))),
                    json("text" to "后半部分展开机制与结论。", "anchors" to JsonArray(listOf(JsonPrimitive("S3"), JsonPrimitive("S4"), JsonPrimitive("S5")))),
                )),
            ).toString()

            // 1) Friend guide -> Haiku + minimal effort, preserving 5/5 section citations.
            h.stub.stream(1, guideReply, haikuTerminal, StubTutor.DONE)
            val friendGuide = h.reader.explainLesson(
                "dev-1",
                json("requestId" to "aa11", "kind" to "guide"),
                pages,
                com.coach.domain.scope.VisibleScope.learner(),
                friend = "b".repeat(64),
                sourcesCurrent = { true },
            )
            assertEquals(5, friendGuide.getValue("sources").jsonArray.size)
            assertEquals(pages.map { it.docId }, friendGuide.getValue("sources").jsonArray.map { it.jsonObject.str("docId") })

            // 2) Owner guide -> default model + medium effort (never minimal).
            h.stub.stream(1, guideReply, StubTutor.terminal("complete"), StubTutor.DONE)
            val ownerGuide = h.reader.explainLesson(
                "dev-1",
                json("requestId" to "aa12", "kind" to "guide"),
                pages,
                com.coach.domain.scope.VisibleScope.learner(),
                friend = null,
                sourcesCurrent = { true },
            )
            assertEquals(5, ownerGuide.getValue("sources").jsonArray.size)

            // 3) Friend selection explain -> default model + medium effort.
            h.stub.stream(1, payload("这一段说明核心概念。", "S1"), StubTutor.terminal("complete"), StubTutor.DONE)
            val friendExplain = h.reader.explain(
                "dev-1",
                "library",
                json("requestId" to "aa13", "kind" to "explain"),
                "Synthetic section block 1",
                pages,
                com.coach.domain.scope.VisibleScope.learner(),
                friend = "b".repeat(64),
                sourcesCurrent = { true },
            )
            assertEquals(1, friendExplain.getValue("sources").jsonArray.size)

            assertEquals(listOf("minimal", "medium", "medium"), h.stub.requestEfforts.toList())
            val models = h.stub.requestBodies.map { Json.parseToJsonElement(it).jsonObject.str("model") }
            assertEquals(listOf(BridgeClient.HAIKU, BridgeClient.CLAUDE, BridgeClient.CLAUDE), models)
        }
    }
}
