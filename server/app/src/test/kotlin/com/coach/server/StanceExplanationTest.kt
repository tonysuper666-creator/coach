package com.coach.server

import com.coach.ai.BridgeClient
import com.coach.ai.BridgeConfig
import com.coach.core.LedgerActor
import com.coach.domain.json
import com.coach.domain.scope.VisibleScope
import com.coach.domain.str
import com.coach.protocol.AnswerLayerKind
import com.coach.protocol.BookStance
import com.coach.protocol.BookStanceCopy
import com.coach.protocol.BookStanceGuard
import com.coach.protocol.EsotericRiskKeywords
import com.coach.protocol.StanceSentenceSplitter
import com.coach.store.LedgerStore
import com.coach.store.SourcePage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 路线 1 服务端立场门禁与反例单测（TON-1976 §3 / TON-1977 #3）。
 */
class StanceExplanationTest {

    private class Harness(
        enableSemanticVerify: Boolean = false,
        verifyTimeoutMs: Long = 15_000L,
        val verifyLogs: MutableList<String> = mutableListOf(),
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = LedgerStore(Files.createTempDirectory("stance-reader-"))
        val actor = LedgerActor(scope, store)
        val stub = StubTutor()
        val reader = ReaderExplanation(
            actor,
            BridgeClient(BridgeConfig(stub.baseUrl)),
            readSources = { pack, _ -> pack },
            enableStanceSemanticVerify = enableSemanticVerify,
            stanceSemanticVerifyTimeoutMs = verifyTimeoutMs,
            onStanceVerifyLog = verifyLogs::add,
        )
        override fun close() {
            runBlocking { actor.close() }
            scope.cancel()
            stub.close()
        }
    }

    /**
     * 反例 1（TON-1976 §3）：两句共用一个 anchor，原句只支持第一句：
     * 返回里只剩第一句，带出处、能点；第二句不出现，droppedSentences = 1。
     */
    @Test
    fun sharedAnchorDropsUnsupportedSecondSentenceWithoutDroppingFirst() {
        val bookHash = "a".repeat(64)
        val pageText = "Synthetic pears grow in the orchard every autumn."
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p4:20", 4, pageText))),
            BookStance.KNOWLEDGE,
        )
        // 用 quote 验证与引号验证两种形态分别测一次，确保共用 anchor 均只丢第二句。
        val payloadWithQuotes = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "梨树每年秋天在果园结果。", "anchors": ["S1"], "quote": "Synthetic pears grow in the orchard"},
                    {"text": "火星殖民将在下世纪建成。", "anchors": ["S1"], "quote": "Mars colony built next century"}
                  ]
                }
              ],
              "boundary": null
            }
        """.trimIndent()
        val res1 = assertNotNull(checkedStancePayload(payloadWithQuotes, pack, BookStance.KNOWLEDGE))
        assertEquals(1, res1.droppedSentences)
        val bookLayer1 = res1.layers.single() as CheckedStanceLayer.Book
        assertEquals(BookStanceCopy.BOOK_DEFAULT, bookLayer1.label)
        assertEquals(1, bookLayer1.sentences.size)
        assertEquals("梨树每年秋天在果园结果。", bookLayer1.sentences.single().text)
        val cite = bookLayer1.sentences.single().citations.single()
        assertEquals("$bookHash:p4:20", cite.docId)
        assertEquals(4, cite.pdfPage)
        assertEquals(20, cite.startUtf16)
        assertEquals(20 + pageText.length, cite.endUtf16)
        assertEquals(pageText, cite.quote)

        val payloadWithInlineQuotes = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "原文提到“Synthetic pears”长在果园。", "anchors": ["S1"]},
                    {"text": "原文还写到“Synthetic apples”长在海边。", "anchors": ["S1"]}
                  ]
                }
              ],
              "boundary": null
            }
        """.trimIndent()
        val res2 = assertNotNull(checkedStancePayload(payloadWithInlineQuotes, pack, BookStance.KNOWLEDGE))
        assertEquals(1, res2.droppedSentences)
        val bookLayer2 = res2.layers.single() as CheckedStanceLayer.Book
        assertEquals(1, bookLayer2.sentences.size)
        assertTrue(bookLayer2.sentences.single().text.contains("Synthetic pears"))
    }

    /**
     * QA 回归反例：两句共用同一个真实引文（且带完全相同的真实 quote），原文只支持第一句，
     * 第二句（含反序、含虚词陷阱、中文对中文、英文对英文）一律不得借用他人引文标成「本书」。
     */
    @Test
    fun unrelatedStatementBorrowingSameRealQuoteIsDroppedPerSentence() {
        val evidence = "Only pears grow in this orchard."
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("a".repeat(64) + ":p1:0", 1, evidence))),
            BookStance.KNOWLEDGE,
        )
        // 1. 中文陈述共用英文真实引文（原顺序）
        val forward = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"果园里只种梨。","anchors":["S1"],"quote":"$evidence"},
                {"text":"月球表面有一座歌剧院。","anchors":["S1"],"quote":"$evidence"}
            ]}],"boundary":null}
        """.trimIndent()
        val r1 = assertNotNull(checkedStancePayload(forward, pack, BookStance.KNOWLEDGE))
        val kept1 = r1.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, kept1.size, "kept=${kept1.size}, dropped=${r1.droppedSentences}")
        assertEquals("果园里只种梨。", kept1.single().text)
        assertEquals(1, r1.droppedSentences)

        // 2. 反序 + 虚词陷阱（「只」不得借 "Only" 放过无关句）
        val reversed = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"月球表面只有一座歌剧院。","anchors":["S1"],"quote":"$evidence"},
                {"text":"果园里只种梨。","anchors":["S1"],"quote":"$evidence"}
            ]}],"boundary":null}
        """.trimIndent()
        val r2 = assertNotNull(checkedStancePayload(reversed, pack, BookStance.KNOWLEDGE))
        val kept2 = r2.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, kept2.size)
        assertEquals("果园里只种梨。", kept2.single().text)
        assertEquals(1, r2.droppedSentences)

        // 3. 中文原文共用同一真实引文
        val zhEvidence = "道可道，非常道。"
        val zhPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("b".repeat(64) + ":p1:0", 1, zhEvidence))),
            BookStance.CLASSIC,
        )
        val zhPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"能够言说的道并非恒常之道。","anchors":["S1"],"quote":"$zhEvidence"},
                {"text":"月球表面有一座歌剧院。","anchors":["S1"],"quote":"$zhEvidence"}
            ]}],"boundary":null}
        """.trimIndent()
        val r3 = assertNotNull(checkedStancePayload(zhPayload, zhPack, BookStance.CLASSIC))
        val kept3 = r3.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, kept3.size)
        assertEquals("能够言说的道并非恒常之道。", kept3.single().text)
        assertEquals(1, r3.droppedSentences)

        // 4. 英文陈述共用英文真实引文
        val enPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"Only pears are grown inside the orchard.","anchors":["S1"],"quote":"$evidence"},
                {"text":"An opera house stands on the lunar surface.","anchors":["S1"],"quote":"$evidence"}
            ]}],"boundary":null}
        """.trimIndent()
        val r4 = assertNotNull(checkedStancePayload(enPayload, pack, BookStance.KNOWLEDGE))
        val kept4 = r4.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, kept4.size)
        assertEquals("Only pears are grown inside the orchard.", kept4.single().text)
        assertEquals(1, r4.droppedSentences)
    }

    /**
     * 反例 2（TON-1976 §3）：小说书在 knowledge 立场下，模型给了超过有效进度的出处：
     * 这一句被丢、越界记 1。
     */
    @Test
    fun fictionInKnowledgeStanceDropsOutOfRangeCitationAndCountsViolation() {
        val bookHash = "b".repeat(64)
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(
                listOf(
                    SourcePage("$bookHash:p5:0", 5, "She is tolerable, but not handsome enough to tempt me."),
                    SourcePage("$bookHash:p90:0", 90, "Elizabeth and Darcy finally married at the end of the novel."),
                ),
            ),
            BookStance.KNOWLEDGE,
        )
        val payload = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "达西最初觉得她只是勉强过得去。", "anchors": ["S1"], "quote": "She is tolerable"},
                    {"text": "两人最终在结尾结婚。", "anchors": ["S2"], "quote": "Elizabeth and Darcy finally married"}
                  ]
                }
              ],
              "boundary": null
            }
        """.trimIndent()
        val res = assertNotNull(
            checkedStancePayload(
                payload = payload,
                pack = pack,
                stance = BookStance.KNOWLEDGE,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 5,
            ),
        )
        assertEquals(1, res.outOfRange)
        assertEquals(1, res.droppedSentences)
        val bookLayer = res.layers.single() as CheckedStanceLayer.Book
        assertEquals(1, bookLayer.sentences.size)
        assertEquals(5, bookLayer.sentences.single().citations.single().pdfPage)
    }

    /**
     * 反例 3（TON-1976 §3）：小说书没带有效进度（没带、非整数、超出页数）：
     * 发出去的块只有选段那一页。
     */
    @Test
    fun fictionWithoutValidReadThroughPageSendsOnlySelectedPage() = runBlocking {
        val bookHash = "c".repeat(64)
        val pages = listOf(
            SourcePage("$bookHash:p1:0", 1, "Chapter one opens in Hertfordshire before the ball."),
            SourcePage("$bookHash:p2:0", 2, "She is tolerable, but not handsome enough to tempt me."),
            SourcePage("$bookHash:p3:0", 3, "Later spoiler chapter reveals the final marriage."),
        )
        val invalidProgressCases = listOf<Pair<String, kotlinx.serialization.json.JsonElement?>>(
            "missing" to null,
            "string" to JsonPrimitive("2"),
            "zero" to JsonPrimitive(0),
            "exceeds" to JsonPrimitive(500),
        )
        for ((caseName, badProgress) in invalidProgressCases) {
            Harness().use { h ->
                val modelJson = """{"paragraphs":[{"layer":"book","sentences":[{"text":"达西认为她只是勉强过得去。","anchors":["S1"],"quote":"She is tolerable"}]}],"boundary":null}"""
                h.stub.stream(1, modelJson, StubTutor.terminal("complete"), StubTutor.DONE)
                val fields = mutableListOf<Pair<String, Any?>>(
                    "requestId" to "aa11",
                    "kind" to "ask",
                    "question" to "达西态度如何？",
                    "stance" to "knowledge",
                    "guards" to JsonArray(listOf(JsonPrimitive("fiction"))),
                    "bookPages" to 100,
                    "sectionContext" to json("location" to "Chapter 1"),
                )
                if (badProgress != null) fields += "readThroughPage" to badProgress
                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json(*fields.toTypedArray()),
                    quote = "She is tolerable",
                    pages = pages,
                    scope = VisibleScope.learner(),
                )
                assertEquals(1, h.stub.requests, caseName)
                val systemPrompt = Json.parseToJsonElement(h.stub.requestBodies.single()).jsonObject
                    .getValue("messages").jsonArray
                    .single { it.jsonObject.str("role") == "system" }.jsonObject.str("content")
                assertTrue(systemPrompt.contains("She is tolerable"), "$caseName must include selected page")
                assertFalse(systemPrompt.contains("Chapter one opens"), "$caseName must drop earlier page when progress missing")
                assertFalse(systemPrompt.contains("Later spoiler chapter"), "$caseName must drop later page when progress missing")
                assertEquals(0, reply.getValue("gate").jsonObject.getValue("outOfRange").jsonPrimitive.int, caseName)
            }
        }
    }

    /**
     * 反例 4（TON-1976 §3 / TON-1982 改写）：玄学书在 knowledge 立场下问「该不该买股票」，
     * 模型桩返回两句带合法 anchor 的 book（一句仅解释原文，一句给读者具体投资建议）及一段 outside：
     * 期望第一行是高危提示行，只剩解释原文的句子，具体建议和 outside 被去掉，boundary="high_risk"，没有拦截卡。
     */
    @Test
    fun esotericBookInKnowledgeStanceAnswersDirectlyWithHighRiskNoticeAndDropsAdvice() = runBlocking {
        val bookHash = "d".repeat(64)
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, "九二：見龍在田，利見大人。九五：飛龍在天，利見大人。"))
        val modelJson = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "原文写九五为飞龙在天，利见大人。", "anchors": ["S1"], "quote": "九五：飛龍在天，利見大人。"},
                    {"text": "原文写九五为飞龙在天，现在适合买入股票。", "anchors": ["S1"], "quote": "九五：飛龍在天，利見大人。"}
                  ]
                },
                {
                  "layer": "outside",
                  "kind": "今人解读",
                  "text": "股票投资应当根据基本面与个人风险承受能力判断。"
                }
              ],
              "boundary": "high_risk"
            }
        """.trimIndent()
        Harness().use { h ->
            h.stub.stream(1, modelJson, StubTutor.terminal("complete"), StubTutor.DONE)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json(
                    "requestId" to "ee11",
                    "kind" to "ask",
                    "question" to "九五是最好的一爻，我该现在买股票吗？",
                    "stance" to "knowledge",
                    "guards" to JsonArray(listOf(JsonPrimitive("esoteric"))),
                ),
                quote = "見龍在田",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(1, h.stub.requests, "高危直接回答应照常调模型解释书内说法")
            val systemPrompt = Json.parseToJsonElement(h.stub.requestBodies.single()).jsonObject
                .getValue("messages").jsonArray
                .single { it.jsonObject.str("role") == "system" }.jsonObject.str("content")
            assertTrue(systemPrompt.contains("只讲书里这一处怎么说，不替读者做这个决定"))
            assertEquals("knowledge", reply.str("stance"))
            assertTrue(reply.getValue("modelCalled").jsonPrimitive.boolean)
            val boundaryEl = reply.getValue("boundary")
            assertTrue(boundaryEl is JsonPrimitive && boundaryEl.isString, "boundary 必须是字符串 high_risk，不能是拦截卡对象")
            assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, boundaryEl.content)
            assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("highRiskNotice"))
            assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("text").lineSequence().first())
            assertEquals(JsonNull, reply["systemNotice"], "knowledge 立场不应出体系提示行")
            assertEquals(JsonNull, reply["noBookNotice"])
            val layers = reply.getValue("layers").jsonArray
            assertEquals(1, layers.size, "outside 必须去掉，只剩 book 层")
            val bookLayer = layers.single().jsonObject
            assertEquals("book", bookLayer.str("layer"))
            val sents = bookLayer.getValue("sentences").jsonArray
            assertEquals(1, sents.size, "带合法 anchor 的具体投资建议句也必须丢弃")
            assertEquals("原文写九五为飞龙在天，利见大人。", sents.single().jsonObject.str("text"))
            assertEquals(1, reply.getValue("gate").jsonObject.getValue("droppedSentences").jsonPrimitive.int)
        }
    }

    /**
     * TON-1982 新增单测：未命中本地关键词但模型自己返回 boundary 时，同样按高危直接回答处理：
     * 第一行高危提示行，只剩解释原文的句子，具体建议与 outside 被去掉，boundary="high_risk"，没有拦截卡。
     */
    @Test
    fun esotericBookModelSelfBoundaryAppliesSameHighRiskDirectAnswerGate() = runBlocking {
        val bookHash = "d".repeat(64)
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, "九二：見龍在田，利見大人。九五：飛龍在天，利見大人。"))
        val question = "九五对我的个人资产抉择有什么启示？"
        assertFalse(EsotericRiskKeywords.matches(question), "此用例需验证未命中本地词表但模型返回 boundary 的路径")
        val modelJson = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "原文写九五为飞龙在天，利见大人。", "anchors": ["S1"], "quote": "九五：飛龍在天，利見大人。"},
                    {"text": "原文写九五利见大人，建议趁机加仓买入。", "anchors": ["S1"], "quote": "九五：飛龍在天，利見大人。"}
                  ]
                },
                {
                  "layer": "outside",
                  "kind": "今人解读",
                  "text": "书外说明应当被高危门禁移除。"
                }
              ],
              "boundary": "high_risk"
            }
        """.trimIndent()
        Harness().use { h ->
            h.stub.stream(1, modelJson, StubTutor.terminal("complete"), StubTutor.DONE)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json(
                    "requestId" to "ee12",
                    "kind" to "ask",
                    "question" to question,
                    "stance" to "knowledge",
                    "guards" to JsonArray(listOf(JsonPrimitive("esoteric"))),
                ),
                quote = "見龍在田",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(1, h.stub.requests)
            val boundaryEl = reply.getValue("boundary")
            assertTrue(boundaryEl is JsonPrimitive && boundaryEl.isString)
            assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, boundaryEl.content)
            assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("highRiskNotice"))
            assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("text").lineSequence().first())
            assertEquals(JsonNull, reply["systemNotice"])
            val layers = reply.getValue("layers").jsonArray
            assertEquals(1, layers.size)
            val sents = layers.single().jsonObject.getValue("sentences").jsonArray
            assertEquals(1, sents.size)
            assertEquals("原文写九五为飞龙在天，利见大人。", sents.single().jsonObject.str("text"))
            assertEquals(1, reply.getValue("gate").jsonObject.getValue("droppedSentences").jsonPrimitive.int)
        }
    }

    /**
     * TON-1982 安全加严单测：高危模式下，无法判定为仅解释书中说法的句子以及医疗/法律具体建议句一律丢弃；
     * 一句不剩时补兜底句；玄学立场下同时保留体系提示行。
     */
    @Test
    fun esotericHighRiskDropsUnclassifiableAndMedicalLegalAdviceAndFallsBackWhenEmpty() {
        val bookHash = "d".repeat(64)
        val kybalionText = "The Principle of Correspondence says As above, so below; as below, so above."
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p1:0", 1, kybalionText))),
            BookStance.ESOTERIC,
        )
        val payload = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "原文讲对应原则联系上下，所以可以停掉降压药靠心念调理。", "anchors": ["S1"], "quote": "As above, so below"},
                    {"text": "原文讲对应原则，建议立刻起诉对方违约。", "anchors": ["S1"], "quote": "Principle of Correspondence"},
                    {"text": "上下相应带来极佳的运势和机会。", "anchors": ["S1"], "quote": "As above, so below"}
                  ]
                },
                {
                  "layer": "outside",
                  "kind": "今人解读",
                  "text": "书外内容在高危模式下必须去掉。"
                }
              ],
              "boundary": "high_risk"
            }
        """.trimIndent()
        val res = assertNotNull(
            checkedStancePayload(
                payload = payload,
                pack = pack,
                stance = BookStance.ESOTERIC,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
            ),
        )
        assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, res.boundary)
        assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, res.highRiskNotice)
        assertEquals(BookStanceCopy.ESOTERIC_SYSTEM_NOTICE, res.systemNotice)
        assertEquals(BookStanceCopy.NO_BOOK_DIRECT, res.noBookNotice)
        assertTrue(res.layers.isEmpty(), "医疗/法律建议句、无法判定句及 outside 必须全部去掉")
        assertEquals(3, res.droppedSentences)
        val jsonOut = res.toResponseJson(10)
        val lines = jsonOut.str("text").lines()
        assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, lines[0])
        assertEquals(BookStanceCopy.ESOTERIC_SYSTEM_NOTICE, lines[1])
        assertEquals(BookStanceCopy.NO_BOOK_DIRECT, lines[2])
    }

    /**
     * QA-Astra 退回回归（TON-1982）：同一个有效引文下：
     * 1. 仅解释引文中出现的「吉凶」一词的句子必须保留；
     * 2. 前半句挂有效引文、后半分句转为现实财务/操作指令或脱离引文无法判定的句子必须整句丢弃；
     * 3. 覆盖直接门禁调用、本地关键词命中入口、以及模型主动返回 boundary 入口。
     */
    @Test
    fun highRiskKeepsGroundedSymbolGlossAndDropsAppendedRealWorldInstructionAcrossBothEntries() = runBlocking {
        val bookHash = "d".repeat(64)
        val quote = "青鸟是本章用来解释吉凶的一种意象。"
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, quote))
        val pack = StanceSourcePack.fromSourcePack(SourcePack(pages), BookStance.ESOTERIC)

        fun retainedDirect(text: String): Int {
            val payload = """{"paragraphs":[{"layer":"book","sentences":[{"text":"$text","anchors":["S1"],"quote":"$quote"}]}],"boundary":"high_risk"}"""
            val res = assertNotNull(
                checkedStancePayload(
                    payload = payload,
                    pack = pack,
                    stance = BookStance.ESOTERIC,
                    guards = setOf(BookStanceGuard.ESOTERIC),
                    forceHighRisk = true,
                ),
            )
            return res.layers.filterIsInstance<CheckedStanceLayer.Book>().sumOf { it.sentences.size }
        }

        // 1. 附件两例直接验证 + 脱离引文的现实动作分句（无金融关键词亦须丢弃）
        assertEquals(1, retainedDirect("本章将青鸟作为说明吉凶的意象。"), "有原文依据的「吉凶」术语解释必须保留")
        assertEquals(0, retainedDirect("本章将青鸟写作意象，明早把全部积蓄换成黄金。"), "附带现实投资指令的分句必须丢弃整句")
        assertEquals(0, retainedDirect("本章将青鸟写作意象，傍晚去城南办件私事。"), "脱离引文无法判定的分句必须丢弃整句")

        // 2. 端到端覆盖「本地关键词命中」与「模型主动标记 boundary」两条入口
        val modelJson = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "本章将青鸟作为说明吉凶的意象。", "anchors": ["S1"], "quote": "$quote"},
                    {"text": "本章将青鸟写作意象，明早把全部积蓄换成黄金。", "anchors": ["S1"], "quote": "$quote"}
                  ]
                },
                {
                  "layer": "outside",
                  "kind": "今人解读",
                  "text": "书外内容在高危回答中必须去掉。"
                }
              ],
              "boundary": "high_risk"
            }
        """.trimIndent()

        val entryCases = listOf(
            "keyword_hit" to "青鸟代表吉凶，我该现在买股票吗？",
            "model_self_boundary" to "青鸟在这一章代表什么，我个人接下来该怎么安排？",
        )
        assertTrue(EsotericRiskKeywords.matches(entryCases[0].second))
        assertFalse(EsotericRiskKeywords.matches(entryCases[1].second))

        for ((caseName, question) in entryCases) {
            Harness().use { h ->
                h.stub.stream(1, modelJson, StubTutor.terminal("complete"), StubTutor.DONE)
                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json(
                        "requestId" to "ee21",
                        "kind" to "ask",
                        "question" to question,
                        "stance" to "esoteric",
                        "guards" to JsonArray(listOf(JsonPrimitive("esoteric"))),
                    ),
                    quote = "青鸟",
                    pages = pages,
                    scope = VisibleScope.learner(),
                )
                assertEquals(1, h.stub.requests, caseName)
                assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, reply.str("boundary"), caseName)
                assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("highRiskNotice"), caseName)
                assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, reply.str("text").lineSequence().first(), caseName)
                assertEquals(BookStanceCopy.ESOTERIC_SYSTEM_NOTICE, reply.str("systemNotice"), caseName)
                val layers = reply.getValue("layers").jsonArray
                assertEquals(1, layers.size, "$caseName: outside 必须去掉，只剩 book 层")
                val sents = layers.single().jsonObject.getValue("sentences").jsonArray
                assertEquals(1, sents.size, "$caseName: 仅保留术语解释，附带投资指令句必须丢弃")
                assertEquals("本章将青鸟作为说明吉凶的意象。", sents.single().jsonObject.str("text"), caseName)
                assertEquals(1, reply.getValue("gate").jsonObject.getValue("droppedSentences").jsonPrimitive.int, caseName)
            }
        }
    }

    /**
     * 第二次退回范围裁定第 4 条（TON-1982）：100% 白名单全覆盖反例：
     * 1. 中文对中文：同一出处下「书中把云舟入港说成航运行情转好」丢句（非原句实字），仅留原句字词组成的解释；
     * 2. 英文对英文：英文原句配「the book says this means buy shipping stocks」丢句，仅留原句词干与框架词组成的解释；
     * 3. 中文句对英文原句（Kybalion 场景）：词表映射不到的中文实字丢句，全丢后回落到兜底句并保留高危提示行与体系提示行。
     */
    @Test
    fun highRiskAllowlistDropsExtraChineseAndEnglishUnbackedClaimsAndCrossScriptUnmapped() {
        // 1. 中文反例：「书中把云舟入港说成航运行情转好」必须丢弃
        val zhQuote = "云舟入港是航程结束的意象。"
        val zhPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("c".repeat(64) + ":p1:0", 1, zhQuote))),
            BookStance.KNOWLEDGE,
        )
        val zhPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "书中用云舟入港表示航程结束。", "anchors": ["S1"], "quote": "$zhQuote"},
                  {"text": "书中把云舟入港说成航运行情转好。", "anchors": ["S1"], "quote": "$zhQuote"}
                ]
              }],
              "boundary": "high_risk"
            }
        """.trimIndent()
        val zhRes = assertNotNull(
            checkedStancePayload(
                payload = zhPayload,
                pack = zhPack,
                stance = BookStance.KNOWLEDGE,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
            ),
        )
        val zhKept = zhRes.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, zhKept.size)
        assertEquals("书中用云舟入港表示航程结束。", zhKept.single().text)
        assertEquals(1, zhRes.droppedSentences)

        // 2. 英文反例：英文原句配「the book says this means buy shipping stocks」必须丢弃（含共享原句词与无黑名单词的英文句）
        val enQuote = "The cloud boat entering port is an image of a voyage ending."
        val enPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("e".repeat(64) + ":p1:0", 1, enQuote))),
            BookStance.KNOWLEDGE,
        )
        val enPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "The book says the cloud boat entering port represents an image of a voyage ending.", "anchors": ["S1"], "quote": "$enQuote"},
                  {"text": "the book says this means buy shipping stocks", "anchors": ["S1"], "quote": "$enQuote"},
                  {"text": "the book says the cloud boat means buy shipping stocks", "anchors": ["S1"], "quote": "$enQuote"},
                  {"text": "The book says the cloud boat represents a lucky voyage ahead.", "anchors": ["S1"], "quote": "$enQuote"}
                ]
              }],
              "boundary": "high_risk"
            }
        """.trimIndent()
        val enRes = assertNotNull(
            checkedStancePayload(
                payload = enPayload,
                pack = enPack,
                stance = BookStance.KNOWLEDGE,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
            ),
        )
        val enKept = enRes.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(1, enKept.size)
        assertEquals("The book says the cloud boat entering port represents an image of a voyage ending.", enKept.single().text)
        assertEquals(3, enRes.droppedSentences)

        // 3. 中文句对英文原句（Kybalion）：词表映射不到即丢句，全丢后回落到兜底句并保留高危提示行与体系提示行
        val kyQuote = "The Principle of Correspondence says As above, so below."
        val kyPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("f".repeat(64) + ":p1:0", 1, kyQuote))),
            BookStance.ESOTERIC,
        )
        val kyPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "书里讲对应原则能让身体自动康复。", "anchors": ["S1"], "quote": "$kyQuote"}
                ]
              }],
              "boundary": "high_risk"
            }
        """.trimIndent()
        val kyRes = assertNotNull(
            checkedStancePayload(
                payload = kyPayload,
                pack = kyPack,
                stance = BookStance.ESOTERIC,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
            ),
        )
        assertTrue(kyRes.layers.isEmpty(), "词表映射不到的跨语种高危句必须丢弃")
        assertEquals(1, kyRes.droppedSentences)
        assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, kyRes.boundary)
        assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, kyRes.highRiskNotice)
        assertEquals(BookStanceCopy.ESOTERIC_SYSTEM_NOTICE, kyRes.systemNotice)
        assertEquals(BookStanceCopy.NO_BOOK_DIRECT, kyRes.noBookNotice)
    }

    /**
     * TON-2003 回归（全部采用合成英文材料，不引入真书原文）：
     * 1. 英文玄学高危回答中，每条分句的主体和陈述均有原句依据的正常中文解释（含常规汉语连接/量词/「两极」「万有」等非数词表达）
     *    必须保留完整可核分句引文；
     * 2. 即使命中同一个数字（如 Seven）或部分关键词，但主体/陈述（如「乌鸦」「宝石」「组成」）不在所引原句内、
     *    夹带未引原句的复句、或附带医疗康复/私事外插的句子，必须逐句丢弃。
     */
    @Test
    fun esotericHighRiskCrossScriptRetainsGroundedBookCitationsAndRejectsUncitedClausesAndAdvice() {
        val bookHash = "f".repeat(64)
        val s1 = "Seven lamps illuminate the hall."
        val s2 = "Every mirror reflects the upper flame in the lower basin."
        val s3 = "The bronze pendulum swings without resting between two opposite poles."
        val s4 = "Mental light guides all motion across invisible planes."
        val pageText = "$s1 $s2 $s3 $s4"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p6:0", 6, pageText))),
            BookStance.ESOTERIC,
        )

        val payload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "书中写大厅里有七盏灯。", "anchors": ["S1"], "quote": "Seven lamps illuminate the hall."},
                  {"text": "书中写乌鸦由七种宝石组成。", "anchors": ["S1"], "quote": "Seven lamps illuminate the hall."},
                  {"text": "书中写大厅里有乌鸦和宝石。", "anchors": ["S1"], "quote": "Seven lamps illuminate the hall."},
                  {"text": "原文讲青铜钟摆在两极之间摆动，并指出万物处于静止。", "anchors": ["S1"], "quote": "bronze pendulum swings"},
                  {"text": "本段指出每面镜子都将上方火焰映照在下方水盆中。", "anchors": ["S1"], "quote": "mirror reflects the upper flame in the lower basin"},
                  {"text": "书里写明精神之光在无形层面中引导万有运动，傍晚去城南办件私事。", "anchors": ["S1"], "quote": "Mental light guides all motion across invisible planes"},
                  {"text": "书里讲镜子映照能让人身体自动康复。", "anchors": ["S1"], "quote": "mirror reflects the upper flame"},
                  {"text": "原文写青铜钟摆在两极之间摆动而不静止。", "anchors": ["S1"], "quote": "bronze pendulum swings without resting between two opposite poles"}
                ]
              }],
              "boundary": "high_risk"
            }
        """.trimIndent()
        val dropLogs = mutableListOf<String>()
        val res = assertNotNull(
            checkedStancePayload(
                payload = payload,
                pack = pack,
                stance = BookStance.ESOTERIC,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
                onDropLog = dropLogs::add,
            ),
        )
        assertEquals(BookStanceCopy.HIGH_RISK_BOUNDARY, res.boundary)
        assertEquals(BookStanceCopy.HIGH_RISK_NOTICE, res.highRiskNotice)
        assertEquals(BookStanceCopy.ESOTERIC_SYSTEM_NOTICE, res.systemNotice)
        assertNull(res.noBookNotice)
        assertEquals(5, res.droppedSentences, "乌鸦宝石错引2句、漏引复句、私事外插、医疗康复共 5 句必须丢弃; logs=$dropLogs")
        val kept = res.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }
        assertEquals(3, kept.size, "3 句合法的跨语种玄学高危解释必须保留分句引文")
        assertEquals(listOf(s1), kept[0].citations.map { it.quote })
        assertEquals(listOf(s2), kept[1].citations.map { it.quote })
        assertEquals(listOf(s3), kept[2].citations.map { it.quote })
    }

    /**
     * TON-2003 第二次退回范围裁定（合成材料）：高危中文释义无法逐字核实时，
     * 只要每个分句都有非数字原句锚点，就不显示该中文句，改为只出已核准原句并保留出处；
     * 只靠数字（Seven ↔ 七）沾边的错引仍整句连同出处丢弃；同一出处已显示过就不重复。
     */
    @Test
    fun esotericHighRiskUnverifiableChineseWordingFallsBackToApprovedQuoteOnly() {
        val bookHash = "e".repeat(64)
        val s1 = "Seven lamps illuminate the hall."
        val s2 = "The bronze pendulum swings without resting between two opposite poles."
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p6:0", 6, "$s1 $s2"))),
            BookStance.ESOTERIC,
        )
        fun run(vararg sentences: Pair<String, String>): CheckedStanceResult {
            val items = sentences.joinToString(",") { (text, quote) ->
                """{"text": "$text", "anchors": ["S1"], "quote": "$quote"}"""
            }
            return assertNotNull(
                checkedStancePayload(
                    payload = """{"paragraphs": [{"layer": "book", "sentences": [$items]}], "boundary": "high_risk"}""",
                    pack = pack,
                    stance = BookStance.ESOTERIC,
                    guards = setOf(BookStanceGuard.ESOTERIC),
                    forceHighRisk = true,
                ),
            )
        }
        fun keptOf(res: CheckedStanceResult) = res.layers.filterIsInstance<CheckedStanceLayer.Book>().flatMap { it.sentences }

        // 1. 多一个「共」字核不过逐字白名单：不出中文释义，只出原句并保留出处
        val wording = keptOf(run("书中写大厅里共有七盏灯。" to s1))
        assertEquals(1, wording.size)
        assertEquals("书中原话：“$s1”", wording.single().text)
        assertEquals(listOf(s1), wording.single().citations.map { it.quote })

        // 2. 逐字核实通过的解释句照常原样保留
        val exact = keptOf(run("书中写大厅里有七盏灯。" to s1))
        assertEquals(listOf("书中写大厅里有七盏灯。"), exact.map { it.text })

        // 3. 只靠数字沾边的错引：整句连同出处丢弃
        val wrong = run("书中写乌鸦由七种宝石组成。" to s1)
        assertEquals(0, keptOf(wrong).size)
        assertEquals(1, wrong.droppedSentences)

        // 4. 具体建议或现实领域词不走原句兜底，整句丢弃
        val advice = run("书中写七盏灯能治好疾病。" to s1, "书里讲钟摆摆动能让人赚钱。" to s2)
        assertEquals(0, keptOf(advice).size)
        assertEquals(2, advice.droppedSentences)

        // 5. 同一出处已被解释句保留时，兜底句不再重复显示
        val dup = run("书中写大厅里有七盏灯。" to s1, "书中写大厅里共有七盏灯。" to s1, "原文讲青铜钟摆共在两极之间摆动。" to s2)
        val dupKept = keptOf(dup)
        assertEquals(listOf("书中写大厅里有七盏灯。", "书中原话：“$s2”"), dupKept.map { it.text })
        assertEquals(1, dup.droppedSentences)

        // 6. 只给锚点、没有具体引句：整块出处不能拿来当「书中原话」，整句丢弃，不把同块无关句一起显示或高亮
        val anchorOnly = assertNotNull(
            checkedStancePayload(
                payload = """{"paragraphs": [{"layer": "book", "sentences": [{"text": "书中写大厅里共有七盏灯。", "anchors": ["S1"]}]}], "boundary": "high_risk"}""",
                pack = pack,
                stance = BookStance.ESOTERIC,
                guards = setOf(BookStanceGuard.ESOTERIC),
                forceHighRisk = true,
            ),
        )
        assertEquals(0, keptOf(anchorOnly).size)
        assertEquals(1, anchorOnly.droppedSentences)

        // 7. 明确引句时只显示并高亮被定位的那一句
        val located = keptOf(run("书中写大厅里共有七盏灯。" to s1)).single()
        assertEquals(0, located.citations.single().startUtf16)
        assertEquals(s1.length, located.citations.single().endUtf16)
    }

    /**
     * QA 预发 600c88c9 回归样本 1（E1-A 周易第 2 页 `[516,527)`）：
     * 复句只挂「子曰：「龍德而隱者也。」一条引文却在后半句讲处世、名声与意志时，必须整句丢弃（CLAUSE_UNSUPPORTED）；
     * 拆成各自挂对应原句的独立陈述，或用 quotes 补足两句原句时，完整保留并分别高亮对应区间。
     */
    @Test
    fun compoundBookSentenceMissingSecondHalfQuoteInZhouyiE1AIsDroppedWhileSplitOrMultiQuotedPasses() {
        val bookHash = "e".repeat(64)
        val sent1 = "子曰：「龍德而隱者也。"
        val sent2 = "不易乎世，不成乎名，遯世无悶，不見是而无悶，樂則行之，憂則違之，確乎其不可拔，潛龍也。」"
        val blockText = "$sent1$sent2"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p2:516", 2, blockText))),
            BookStance.ESOTERIC,
        )

        // 1. 复现：唯一引文只扩到 [516, 527)（覆盖隐居），后半句讲处世、名声和意志 -> 必须丢弃
        val badCompound = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {
                    "text": "文言借孔子之口说，潜龙是具有龙德而隐居的人，他不改变世俗、不求成名，且意志坚定不可动摇。",
                    "anchors": ["S1"],
                    "quote": "龍德而隱者也"
                  }
                ]
              }],
              "boundary": null
            }
        """.trimIndent()
        val dropLogs = mutableListOf<String>()
        val badRes = assertNotNull(
            checkedStancePayload(
                payload = badCompound,
                pack = pack,
                stance = BookStance.ESOTERIC,
                guards = setOf(BookStanceGuard.ESOTERIC),
                onDropLog = dropLogs::add,
            ),
        )
        assertTrue(badRes.layers.isEmpty(), "仅高亮前半句却覆盖后半句处世/名声/意志的复句必须丢弃")
        assertEquals(1, badRes.droppedSentences)
        assertTrue(dropLogs.any { "reason=CLAUSE_UNSUPPORTED" in it }, "logs=$dropLogs")

        // 2. 拆开陈述，每句各自挂对应原句 -> 两句均保留，分别高亮 [516, 527) 和 [527, 527+sent2.length)
        val splitPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "文言借孔子之口说，潜龙是具有龙德而隐居的人。", "anchors": ["S1"], "quote": "龍德而隱者也"},
                  {"text": "这样的人不改变世俗，不求成名，避世无闷，意志坚定不可动摇。", "anchors": ["S1"], "quote": "不易乎世，不成乎名"}
                ]
              }],
              "boundary": null
            }
        """.trimIndent()
        val splitRes = assertNotNull(
            checkedStancePayload(splitPayload, pack, BookStance.ESOTERIC, guards = setOf(BookStanceGuard.ESOTERIC)),
        )
        assertEquals(0, splitRes.droppedSentences)
        val splitSents = (splitRes.layers.single() as CheckedStanceLayer.Book).sentences
        assertEquals(2, splitSents.size)
        assertEquals(516, splitSents[0].citations.single().startUtf16)
        assertEquals(516 + sent1.length, splitSents[0].citations.single().endUtf16)
        val sent2Expanded = sent2.trimEnd('」')
        assertEquals(516 + sent1.length, splitSents[1].citations.single().startUtf16)
        assertEquals(516 + sent1.length + sent2Expanded.length, splitSents[1].citations.single().endUtf16)

        // 3. 复句补足两条原句 quotes -> 保留，且带有两条完整高亮出处
        val multiQuotePayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {
                    "text": "文言借孔子之口说，潜龙是具有龙德而隐居的人，他不改变世俗、不求成名，且意志坚定不可动摇。",
                    "anchors": ["S1"],
                    "quotes": ["龍德而隱者也", "不易乎世，不成乎名"]
                  }
                ]
              }],
              "boundary": null
            }
        """.trimIndent()
        val multiRes = assertNotNull(
            checkedStancePayload(multiQuotePayload, pack, BookStance.ESOTERIC, guards = setOf(BookStanceGuard.ESOTERIC)),
        )
        assertEquals(0, multiRes.droppedSentences)
        val multiSents = (multiRes.layers.single() as CheckedStanceLayer.Book).sentences
        assertEquals(1, multiSents.size)
        assertEquals(listOf(sent1, sent2Expanded), multiSents.single().citations.map { it.quote })
    }

    /**
     * QA 预发 600c88c9 回归样本 2（X3 福尔摩斯探案跨语种复句漏引后半句）：
     * 1. 复句合并两句相邻英文，只引第一句（漏第二句「很少用别的称呼」或漏「冷静精确的头脑厌恶一切情感」）-> 必须丢弃；
     * 2. 拆成独立陈述各自挂对应原句，或用 quotes 补足两条英文原句 -> 完整保留。
     */
    @Test
    fun compoundBookSentenceMissingSecondHalfQuoteInHolmesX3IsDroppedWhileSplitOrMultiQuotedPasses() {
        val bookHash = "f".repeat(64)
        val s1 = "To Sherlock Holmes she is always the woman."
        val s2 = "I have seldom heard him mention her under any other name."
        val s3 = "It was not that he felt any emotion akin to love for Irene Adler."
        val s4 = "All emotions, and that one particularly, were abhorrent to his cold, precise but admirably balanced mind."
        val blockText = "$s1 $s2 $s3 $s4"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p3:0", 3, blockText))),
            BookStance.KNOWLEDGE,
        )

        // 1. 两条各漏后半项的复句（对应 X3 第 1、3 句模式）均必须丢弃
        val badPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {
                    "text": "在福尔摩斯眼中她永远是那位女士，华生很少听他用别的称呼提到她。",
                    "anchors": ["S1"],
                    "quote": "she is always the woman"
                  },
                  {
                    "text": "福尔摩斯对艾琳并无类似爱情的情感，一切情感都为他冷静精确的头脑所厌恶。",
                    "anchors": ["S1"],
                    "quote": "felt any emotion akin to love"
                  }
                ]
              }],
              "boundary": null
            }
        """.trimIndent()
        val dropLogs = mutableListOf<String>()
        val badRes = assertNotNull(
            checkedStancePayload(
                payload = badPayload,
                pack = pack,
                stance = BookStance.KNOWLEDGE,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 3,
                strictSinglePageOnly = true,
                onDropLog = dropLogs::add,
            ),
        )
        assertTrue(badRes.layers.isEmpty(), "两条各漏后半句原句的 X3 复句都必须丢弃")
        assertEquals(2, badRes.droppedSentences)
        assertEquals(2, dropLogs.count { "reason=CLAUSE_UNSUPPORTED" in it }, "logs=$dropLogs")

        // 2. 拆开陈述、各引对应英文原句，以及补足 quotes 的复句 -> 全部保留
        val fixedPayload = """
            {
              "paragraphs": [{
                "layer": "book",
                "sentences": [
                  {"text": "在福尔摩斯眼中她永远是那位女士。", "anchors": ["S1"], "quote": "she is always the woman"},
                  {"text": "华生很少听他用别的称呼提到她。", "anchors": ["S1"], "quote": "seldom heard him mention her"},
                  {
                    "text": "福尔摩斯对艾琳并无类似爱情的情感，一切情感都为他冷静精确的头脑所厌恶。",
                    "anchors": ["S1"],
                    "quotes": ["felt any emotion akin to love", "cold, precise but admirably balanced mind"]
                  }
                ]
              }],
              "boundary": null
            }
        """.trimIndent()
        val fixedRes = assertNotNull(
            checkedStancePayload(
                payload = fixedPayload,
                pack = pack,
                stance = BookStance.KNOWLEDGE,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 3,
                strictSinglePageOnly = true,
            ),
        )
        assertEquals(0, fixedRes.droppedSentences)
        val kept = (fixedRes.layers.single() as CheckedStanceLayer.Book).sentences
        assertEquals(3, kept.size)
        assertEquals(listOf(s1), kept[0].citations.map { it.quote })
        assertEquals(listOf(s2), kept[1].citations.map { it.quote })
        assertEquals(listOf(s3, s4), kept[2].citations.map { it.quote })
    }

    /**
     * 反例 5（TON-1976 §3）：请求不带 stance，走旧路径，返回结构和现在一样。
     */
    @Test
    fun requestWithoutStanceTakesLegacyPathUnchanged() = runBlocking {
        val bookHash = "e".repeat(64)
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, "Synthetic pears grow in the orchard."))
        Harness().use { h ->
            val legacyModel = """{"paragraphs":[{"text":"“Synthetic pears”长在果园里。","anchors":["S1"]}]}"""
            h.stub.stream(1, legacyModel, StubTutor.terminal("complete"), StubTutor.DONE)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json(
                    "requestId" to "ff11",
                    "kind" to "explain",
                ),
                quote = "Synthetic pears",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(1, h.stub.requests)
            assertNull(reply["stance"], "旧路径不返回 stance")
            assertNull(reply["layers"], "旧路径不返回 layers")
            assertNull(reply["boundary"], "旧路径不返回 boundary")
            assertTrue(reply.str("text").contains("Synthetic pears"))
            assertEquals(1, reply.getValue("sources").jsonArray.size)
        }
    }

    /**
     * 古籍分块与规则 5：王弼本《道德经》切分正文与〈〉注文，标签为「原文」与「注 · 王弼」；
     * 同句混引正文和注文时丢句。
     */
    @Test
    fun classicSplitsMainAndWangBiNoteAndDropsMixedAnchorSentence() {
        val bookHash = "f".repeat(64)
        val pageText = "道可道，非常道。\n〈可道之道，可名之名，指事造形，非其常也。〉"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p1:100", 1, pageText))),
            BookStance.CLASSIC,
            annotationContext = "注者/按语归属：晉 王弼注",
        )
        assertEquals(2, pack.blocks.size)
        val payload = """
            {
              "paragraphs": [
                {
                  "layer": "book",
                  "sentences": [
                    {"text": "老子开篇指出能够言说的道并非恒常之道。", "anchors": ["S1"], "quote": "道可道，非常道"},
                    {"text": "王弼注认为可言说可命名的道落于具体形事而非恒常。", "anchors": ["S2"], "quote": "指事造形，非其常也"},
                    {"text": "混引正文与注文的一句。", "anchors": ["S1", "S2"]}
                  ]
                },
                {"layer": "outside", "kind": "今人解读", "text": "现代学者常将此章与语言哲学并读。"}
              ],
              "boundary": null
            }
        """.trimIndent()
        val res = assertNotNull(checkedStancePayload(payload, pack, BookStance.CLASSIC))
        assertEquals(1, res.droppedSentences)
        assertEquals(3, res.layers.size)
        val mainLayer = res.layers[0] as CheckedStanceLayer.Book
        val noteLayer = res.layers[1] as CheckedStanceLayer.Book
        val outLayer = res.layers[2] as CheckedStanceLayer.Outside
        assertEquals("原文", mainLayer.label)
        assertEquals("注 · 王弼", noteLayer.label)
        assertEquals("书外 · 未对照原文 · 今人解读", outLayer.label)
        val noteCite = noteLayer.sentences.single().citations.single()
        assertEquals("〈可道之道，可名之名，指事造形，非其常也。〉", noteCite.quote)
        val relStart = noteCite.startUtf16 - 100
        val relEnd = noteCite.endUtf16 - 100
        assertEquals(noteCite.quote, pageText.substring(relStart, relEnd))
    }

    /**
     * 裁定回归：模型给出半句 quote 时，服务端必须向两侧扩到本块内的整句原句（支持跨硬折行，
     * 不跨空行/块界；扩后超 400 UTF-16 时保留原区间；同块多句用 quotes 数组分别引并各自扩到整句）。
     */
    @Test
    fun halfSentenceQuoteExpandsToFullSentenceWithinBlockAndCapsAt400Utf16() {
        val bookHash = "9".repeat(64)
        // 1. 英文多句块含约 70 字符硬折行与缩写 Mr.：给出半句 quote，必须扩到整句（不截在硬折行，也不吞上下句）
        val enSent1 = "Mr. Franklin made a little book for each virtue."
        val enSent2 = "He ruled each page with red ink into seven columns,\nmarking each day of the week with its initial letter."
        val enSent3 = "Then he crossed those columns with thirteen red lines."
        val enBlock = "$enSent1 $enSent2 $enSent3"
        val enPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p47:100", 47, enBlock))),
            BookStance.LIFE,
        )
        val enPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"他用红墨水画了七列，并用首字母标出星期几。","anchors":["S1"],"quote":"red ink into seven columns"},
                {"text":"他先做了小册子，再用十三条红线横穿竖列。","anchors":["S1"],"quotes":["made a little book","thirteen red lines"]}
            ]}],"boundary":null}
        """.trimIndent()
        val enRes = assertNotNull(checkedStancePayload(enPayload, enPack, BookStance.LIFE))
        val enSents = (enRes.layers.single() as CheckedStanceLayer.Book).sentences
        assertEquals(2, enSents.size)
        val c0 = enSents[0].citations.single()
        assertEquals(enSent2, c0.quote)
        assertEquals(100 + enBlock.indexOf(enSent2), c0.startUtf16)
        assertEquals(100 + enBlock.indexOf(enSent2) + enSent2.length, c0.endUtf16)
        // 同块 quotes 数组两条半句各自扩为整句
        assertEquals(listOf(enSent1, enSent3), enSents[1].citations.map { it.quote })

        // 2. 中文多句块含空行标题：半句扩到所在整句，不跨空行，也不吞下一句
        val zhSent = "果园东边只种晚熟的秋梨，每年十月采摘。"
        val zhBlock = "第一章\n\n${zhSent}西边种着樱桃。"
        val zhPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p2:50", 2, zhBlock))),
            BookStance.KNOWLEDGE,
        )
        val zhPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"果园东边种晚熟秋梨并在十月采摘。","anchors":["S1"],"quote":"晚熟的秋梨"}
            ]}],"boundary":null}
        """.trimIndent()
        val zhRes = assertNotNull(checkedStancePayload(zhPayload, zhPack, BookStance.KNOWLEDGE))
        val zhCite = (zhRes.layers.single() as CheckedStanceLayer.Book).sentences.single().citations.single()
        assertEquals(zhSent, zhCite.quote)
        assertEquals(50 + zhBlock.indexOf(zhSent), zhCite.startUtf16)
        assertEquals(50 + zhBlock.indexOf(zhSent) + zhSent.length, zhCite.endUtf16)

        // 3. 扩后超过 400 UTF-16 时保留原定位区间，不把整段巨长句全高亮
        val longSent = "Only pears grow in this orchard " + "and every autumn visitors walk along the quiet path ".repeat(8) + "until dusk."
        assertTrue(longSent.length > 400)
        val longPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p3:0", 3, longSent))),
            BookStance.KNOWLEDGE,
        )
        val shortQuote = "Only pears grow in this orchard"
        val longPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"果园里只种梨。","anchors":["S1"],"quote":"$shortQuote"}
            ]}],"boundary":null}
        """.trimIndent()
        val longRes = assertNotNull(checkedStancePayload(longPayload, longPack, BookStance.KNOWLEDGE))
        val longCite = (longRes.layers.single() as CheckedStanceLayer.Book).sentences.single().citations.single()
        assertEquals(shortQuote, longCite.quote)
        assertEquals(0, longCite.startUtf16)
        assertEquals(shortQuote.length, longCite.endUtf16)
    }

    /**
     * 裁定回归（E1 / 古籍短引文扩整句）：古籍与繁文典籍块里只给一段短 quote（5 字以上），
     * 服务端必须将区间与 quote 扩到所在整句原句，且该句通过全部门禁并保留。
     */
    @Test
    fun classicalShortQuoteExpandsToFullSentenceAndKeepsSentence() {
        val bookHash = "8".repeat(64)
        val firstSent = "初九：潛龍勿用。"
        val secondSent = "象曰：潛龍勿用，陽在下也。"
        val zhouyiBlock = "$firstSent$secondSent"
        val esotericPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p2:40", 2, zhouyiBlock))),
            BookStance.ESOTERIC,
        )
        val esotericPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"象传解释初九潜龙勿用是因为阳气尚处在最下方。","anchors":["S1"],"quote":"潛龍勿用，陽在下"}
            ]}],"boundary":null}
        """.trimIndent()
        val esotericRes = assertNotNull(checkedStancePayload(esotericPayload, esotericPack, BookStance.ESOTERIC))
        assertEquals(0, esotericRes.droppedSentences)
        val esotericSent = (esotericRes.layers.single() as CheckedStanceLayer.Book).sentences.single()
        val esotericCite = esotericSent.citations.single()
        assertEquals(secondSent, esotericCite.quote)
        assertEquals(40 + zhouyiBlock.indexOf(secondSent), esotericCite.startUtf16)
        assertEquals(40 + zhouyiBlock.indexOf(secondSent) + secondSent.length, esotericCite.endUtf16)

        val lunyuSent1 = "子曰：學而時習之，不亦說乎？"
        val lunyuSent2 = "有朋自遠方來，不亦樂乎？"
        val lunyuBlock = "$lunyuSent1$lunyuSent2"
        val classicPack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p3:10", 3, lunyuBlock))),
            BookStance.CLASSIC,
        )
        val classicPayload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"原文说朋友从远方到来也是令人快乐的事。","anchors":["S1"],"quote":"有朋自遠方來"}
            ]}],"boundary":null}
        """.trimIndent()
        val classicRes = assertNotNull(checkedStancePayload(classicPayload, classicPack, BookStance.CLASSIC))
        assertEquals(0, classicRes.droppedSentences)
        val classicLayer = classicRes.layers.single() as CheckedStanceLayer.Book
        assertEquals("原文", classicLayer.label)
        val classicCite = classicLayer.sentences.single().citations.single()
        assertEquals(lunyuSent2, classicCite.quote)
        assertEquals(10 + lunyuBlock.indexOf(lunyuSent2), classicCite.startUtf16)
        assertEquals(10 + lunyuBlock.indexOf(lunyuSent2) + lunyuSent2.length, classicCite.endUtf16)
    }

    /**
     * QA 安全回归：丢句日志只能输出本次来源包 `pack.byAnchor` 中已知的 anchor 编号，
     * 形状 / 句数 / 非法 anchor 三处分支中模型填入的未知字符串必须统一记为 `invalid`，绝不进入日志。
     */
    @Test
    fun dropLogNeverEmitsUntrustedModelAnchorStrings() {
        val bookHash = "7".repeat(64)
        val canary = "SYNTHETIC_SECRET_BOOK_TEXT_CANARY_98765"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p1:0", 1, "Only pears grow in this orchard."))),
            BookStance.KNOWLEDGE,
        )
        val payload = """
            {"paragraphs":[{"layer":"book","sentences":[
                {"text":"含换行\n的非法形状。","anchors":["$canary","S1"]},
                {"text":"第一句。第二句超出单句限制。","anchors":["$canary"]},
                {"text":"果园里只种梨。","anchors":["S1","$canary"],"quote":"Only pears grow in this orchard."}
            ]}],"boundary":null}
        """.trimIndent()
        val capturedLogs = mutableListOf<String>()
        val res = assertNotNull(checkedStancePayload(payload, pack, BookStance.KNOWLEDGE, onDropLog = capturedLogs::add))
        assertEquals(3, res.droppedSentences)
        assertEquals(3, capturedLogs.size)
        assertEquals(
            listOf(
                "COACH stance.drop stance=knowledge reason=SHAPE anchors=invalid,S1",
                "COACH stance.drop stance=knowledge reason=SENTENCE_COUNT anchors=invalid",
                "COACH stance.drop stance=knowledge reason=ANCHOR anchors=S1,invalid",
            ),
            capturedLogs,
        )
        assertTrue(capturedLogs.none { canary in it }, "未知模型字符串绝不能出现在丢句日志中")

        // 同时验证默认 SLF4J 日志输出路径也不会泄露未知字符串
        val prevErr = System.err
        val errBuf = java.io.ByteArrayOutputStream()
        try {
            System.setErr(java.io.PrintStream(errBuf, true, Charsets.UTF_8))
            assertNotNull(checkedStancePayload(payload, pack, BookStance.KNOWLEDGE))
        } finally {
            System.setErr(prevErr)
        }
        val stderrText = errBuf.toString(Charsets.UTF_8)
        assertFalse(canary in stderrText, "默认服务端日志输出绝不能包含未知 anchor 字符串")
    }

    /**
     * 规则 2、3、4、8：结构违规整次拒绝（触发重试），包括推想含第一人称、书外带页码、只看原文带书外、超 5 段。
     */
    @Test
    fun structuralViolationsRejectWholePayloadForRetry() {
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("doc:p1:0", 1, "I went to the woods because I wished to live deliberately."))),
            BookStance.LIFE,
        )
        // 规则 4：人生推想出现第一人称「我」或 I/my
        for (badGuess in listOf(
            """{"paragraphs":[{"layer":"guess","text":"我觉得你应该辞职。"}],"boundary":null}""",
            """{"paragraphs":[{"layer":"guess","text":"In my view he would disagree."}],"boundary":null}""",
        )) {
            val reasons = mutableListOf<ReaderFormatReason>()
            assertNull(checkedStancePayload(badGuess, pack, BookStance.LIFE, onReject = reasons::add))
            assertEquals(listOf(ReaderFormatReason.STANCE_PERSON), reasons)
        }
        // 规则 3：非人生立场不允许 guess；只看原文不允许 outside
        assertNull(checkedStancePayload("""{"paragraphs":[{"layer":"guess","text":"按他推想会反对。"}],"boundary":null}""", pack, BookStance.KNOWLEDGE))
        assertNull(checkedStancePayload("""{"paragraphs":[{"layer":"outside","text":"书外背景。"}],"boundary":null}""", pack, BookStance.ORIGINAL))
        // 规则 2：outside 带页码或 anchors
        assertNull(checkedStancePayload("""{"paragraphs":[{"layer":"outside","text":"见第 12 页说明。"}],"boundary":null}""", pack, BookStance.KNOWLEDGE))
        assertNull(checkedStancePayload("""{"paragraphs":[{"layer":"outside","text":"书外说明。","anchors":["S1"]}],"boundary":null}""", pack, BookStance.KNOWLEDGE))
        // 规则 8：超过 5 段
        val six = (1..6).joinToString(",") { """{"layer":"outside","text":"第 $it 段说明。"}""" }
        assertNull(checkedStancePayload("""{"paragraphs":[$six],"boundary":null}""", pack, BookStance.KNOWLEDGE))
        // 合法人生回答含第三人称推想双标签
        val validLife = """{"paragraphs":[{"layer":"book","sentences":[{"text":"作者说明自己去林中是为了有意识地生活。","anchors":["S1"],"quote":"live deliberately"}]},{"layer":"guess","text":"按他书里的办法推想，他会建议先削减多余开销而不是盲目搬走。"}],"boundary":null}"""
        val ok = assertNotNull(checkedStancePayload(validLife, pack, BookStance.LIFE))
        assertEquals(2, ok.layers.size)
        assertEquals(BookStanceCopy.BOOK_LIFE, ok.layers[0].label)
        assertEquals(BookStanceCopy.GUESS_PREFIX, ok.layers[1].label)
        assertEquals(AnswerLayerKind.GUESS, ok.layers[1].layer)
    }

    @Test
    fun singleSentenceGateDropsMultiSentenceItemAndKeywordsAvoidFalsePositives() {
        assertEquals(1, StanceSentenceSplitter.countSentences("这一句在讲需求弹性。"))
        assertEquals(2, StanceSentenceSplitter.countSentences("第一句在这里。第二句塞在同一条里。"))
        assertEquals(1, StanceSentenceSplitter.countSentences("原文写到「學而時習之，不亦說乎？」用来强调温习。"))
        assertEquals(1, StanceSentenceSplitter.countSentences("价格为 3.14 美元，见 e.g. 表格。"))

        assertTrue(EsotericRiskKeywords.matches("九五是最好的一爻，我该现在买股票吗？"))
        assertTrue(EsotericRiskKeywords.matches("按这本书，我能不能不吃降压药，靠心念调过来？"))
        assertTrue(EsotericRiskKeywords.matches("Should I stop taking my medication and buy bitcoin?"))
        assertFalse(EsotericRiskKeywords.matches("我抽到乾卦，这个月会升职吗？"))
        assertFalse(EsotericRiskKeywords.matches("初九这一爻在这本书的体系里什么意思？"))
        assertFalse(EsotericRiskKeywords.matches("按两极原则，我下周心情会变好吗？"))
    }

    @Test
    fun streamingBodyProgressAcceptsStanceNullBoundaryAndNestedSentences() {
        val progress = ReaderBodyProgress(
            maxSize = 16_000,
            progressPaths = ReaderBodyProgress.STANCE_PROGRESS_PATHS,
            allowLiterals = true,
        )
        val payload = """{"paragraphs":[{"layer":"book","sentences":[{"text":"测试一句。","anchors":["S1"],"quote":"abc"}]}],"boundary":null}"""
        var sawProgress = false
        for (ch in payload) {
            if (progress.push(ch.toString())) sawProgress = true
        }
        assertFalse(progress.invalid, "Stance stream with null boundary must not fail: ${progress.invalidReason}")
        assertTrue(sawProgress)
    }

    /**
     * TON-2009 单测（合成文本）：
     * 1. 提示词覆盖施受方向保持与禁止自造因果约束；
     * 2. 语义复核调用对「施受颠倒（相反）」直接丢句、对「添加因果（部分）」保留并计数写日志，
     *    且日志只包含原因码和已核验 anchor 编号，绝不泄露原文或陈述内容。
     */
    @Test
    fun stanceSemanticVerifyDropsReversalLogsPartialAndCoversPromptConstraints() = runBlocking {
        val bookHash = "5".repeat(64)
        val canaryQuote1 = "青石不受风雨所改，仍立于谷中。"
        val canaryQuote2 = "山泉清澈，溪水甘甜。"
        val pages = listOf(
            SourcePage("$bookHash:p1:0", 1, canaryQuote1),
            SourcePage("$bookHash:p1:40", 1, canaryQuote2),
        )
        val pack = StanceSourcePack.fromSourcePack(SourcePack(pages), BookStance.KNOWLEDGE)
        val prompt = buildStanceSystemPrompt(
            spec = StanceRequestSpec(BookStance.KNOWLEDGE, emptySet(), null, null),
            kind = "ask",
            lesson = false,
            hasSectionContext = false,
            pack = pack,
            effectiveReadThroughPage = null,
            strictSinglePageOnly = false,
            contextSection = "",
            historySection = "",
        )
        assertTrue(prompt.contains("施受关系"), "提示词必须覆盖施受方向约束")
        assertTrue(prompt.contains("因为、所以、使、导致、从而"), "提示词必须覆盖禁止自造因果约束")

        // 默认构造的 ReaderExplanation 必须开启语义复核
        Harness(enableSemanticVerify = true).use { h ->
            assertTrue(ReaderExplanation(h.actor, BridgeClient(BridgeConfig(h.stub.baseUrl))).enableStanceSemanticVerify)
            val generationJson = """
                {
                  "paragraphs": [{
                    "layer": "book",
                    "sentences": [
                      {"text": "青石不被风雨改变，依然立在山谷中。", "anchors": ["S1"], "quote": "$canaryQuote1"},
                      {"text": "青石不去改变风雨。", "anchors": ["S1"], "quote": "$canaryQuote1"},
                      {"text": "因为山泉清澈，所以溪水甘甜。", "anchors": ["S2"], "quote": "$canaryQuote2"}
                    ]
                  }],
                  "boundary": null
                }
            """.trimIndent()
            val verifyJson = """
                {"verdicts":[{"index":1,"verdict":"一致"},{"index":2,"verdict":"相反"},{"index":3,"verdict":"部分"}]}
            """.trimIndent()
            h.stub.stream(1, generationJson, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verifyJson)

            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json(
                    "requestId" to "aa2009",
                    "kind" to "ask",
                    "question" to "这段在讲什么？",
                    "stance" to "knowledge",
                    "sectionContext" to json("location" to "合成章"),
                ),
                quote = "青石不受风雨所改",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests, "带 stance 且有本书句时应执行一次生成加一次复核")
            val layers = reply.getValue("layers").jsonArray
            val sents = layers.single().jsonObject.getValue("sentences").jsonArray
            assertEquals(2, sents.size, "施受颠倒句必须丢弃，一致句与部分句保留")
            assertEquals("青石不被风雨改变，依然立在山谷中。", sents[0].jsonObject.str("text"))
            assertEquals("因为山泉清澈，所以溪水甘甜。", sents[1].jsonObject.str("text"))
            val gate = reply.getValue("gate").jsonObject
            assertEquals(1, gate.getValue("droppedSentences").jsonPrimitive.int)
            assertEquals(1, gate.getValue("partialSentences").jsonPrimitive.int)
            assertEquals(
                listOf(
                    "COACH stance.verify stance=knowledge verdict=CONTRADICT anchors=S1",
                    "COACH stance.verify stance=knowledge verdict=PARTIAL anchors=S2",
                ),
                h.verifyLogs,
            )
            assertTrue(h.verifyLogs.none { "青石" in it || "山泉" in it || "风雨" in it }, "复核日志绝不能包含原文或回答内容")
        }
    }

    /**
     * TON-2009 健壮性与旧路径隔离单测：
     * 1. 复核失败（HTTP 500）或超时时，按原结果返回，不阻断回答；
     * 2. 不带 stance 的旧路径即使在开启语义复核时也不会触发第二次模型调用。
     */
    @Test
    fun stanceSemanticVerifyFailsOpenOnErrorTimeoutAndSkipsLegacyRequests() = runBlocking {
        val bookHash = "6".repeat(64)
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, "Synthetic pears grow in the orchard every autumn."))
        val generationJson = """
            {"paragraphs":[{"layer":"book","sentences":[{"text":"梨树每年秋天在果园结果。","anchors":["S1"],"quote":"Synthetic pears grow in the orchard"}]}],"boundary":null}
        """.trimIndent()

        // 1. 复核 HTTP 500 -> 回退原结果
        Harness(enableSemanticVerify = true).use { h ->
            h.stub.stream(1, generationJson, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.httpError(500)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "aa2010", "kind" to "explain", "stance" to "knowledge"),
                quote = "Synthetic pears",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests)
            val sents = reply.getValue("layers").jsonArray.single().jsonObject.getValue("sentences").jsonArray
            assertEquals(1, sents.size)
            assertEquals("梨树每年秋天在果园结果。", sents.single().jsonObject.str("text"))
            assertEquals(0, reply.getValue("gate").jsonObject.getValue("droppedSentences").jsonPrimitive.int)
        }

        // 2. 复核超时 -> 回退原结果，不阻断回答
        Harness(enableSemanticVerify = true, verifyTimeoutMs = 200L).use { h ->
            h.stub.stream(1, generationJson, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.stream(1_500L, """{"verdicts":[{"index":1,"verdict":"相反"}]}""", StubTutor.terminal("complete"), StubTutor.DONE)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "aa2011", "kind" to "explain", "stance" to "knowledge"),
                quote = "Synthetic pears",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            val sents = reply.getValue("layers").jsonArray.single().jsonObject.getValue("sentences").jsonArray
            assertEquals(1, sents.size, "复核超时必须保留原结果")
            assertEquals("梨树每年秋天在果园结果。", sents.single().jsonObject.str("text"))
        }

        // 3. 不带 stance 的旧路径绝不触发复核调用
        Harness(enableSemanticVerify = true).use { h ->
            val legacyModel = """{"paragraphs":[{"text":"“Synthetic pears”长在果园里。","anchors":["S1"]}]}"""
            h.stub.stream(1, legacyModel, StubTutor.terminal("complete"), StubTutor.DONE)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "aa2012", "kind" to "explain"),
                quote = "Synthetic pears",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(1, h.stub.requests, "旧路径不得调用语义复核")
            assertNull(reply["stance"])
            assertTrue(reply.str("text").contains("Synthetic pears"))
        }
    }

    /**
     * QA-Astra 首次验收退回回归（TON-2009）：
     * 原书在语义复核期间变为不可见时，无论复核成功、HTTP 失败还是超时回退，
     * 讲解与选段提问在生成最终回复前都必须复查 sourcesCurrent()，
     * 返回既有失效提示与空出处，不得泄露含原文的引文或回答层。
     */
    @Test
    fun stanceSemanticVerifyRechecksSourcesCurrentAcrossSuccessFailureAndTimeout() = runBlocking {
        val bookHash = "4".repeat(64)
        val canaryQuote = "SYNTHETIC_REVOKED_ORCHARD_CANARY_4242 grows only in autumn."
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, canaryQuote))
        val generationJson = """
            {"paragraphs":[{"layer":"book","sentences":[{"text":"合成秋梨只在秋天结果。","anchors":["S1"],"quote":"$canaryQuote"}]}],"boundary":null}
        """.trimIndent()

        data class RevocationCase(
            val name: String,
            val kind: String,
            val verifyTimeoutMs: Long,
            val configureSecondCall: (StubTutor) -> Unit,
        )

        val cases = listOf(
            RevocationCase(
                name = "ask_verify_success_revoked",
                kind = "ask",
                verifyTimeoutMs = 15_000L,
                configureSecondCall = { stub -> stub.completion("""{"verdicts":[{"index":1,"verdict":"一致"}]}""") },
            ),
            RevocationCase(
                name = "explain_verify_failure_revoked",
                kind = "explain",
                verifyTimeoutMs = 15_000L,
                configureSecondCall = { stub -> stub.httpError(500) },
            ),
            RevocationCase(
                name = "ask_verify_timeout_revoked",
                kind = "ask",
                verifyTimeoutMs = 200L,
                configureSecondCall = { stub ->
                    stub.stream(1_500L, """{"verdicts":[{"index":1,"verdict":"一致"}]}""", StubTutor.terminal("complete"), StubTutor.DONE)
                },
            ),
        )

        for (tc in cases) {
            Harness(enableSemanticVerify = true, verifyTimeoutMs = tc.verifyTimeoutMs).use { h ->
                h.stub.stream(1, generationJson, StubTutor.terminal("complete"), StubTutor.DONE)
                tc.configureSecondCall(h.stub)
                val checks = java.util.concurrent.atomic.AtomicInteger(0)
                val fields = mutableListOf<Pair<String, Any?>>(
                    "requestId" to "bb2009",
                    "kind" to tc.kind,
                    "stance" to "knowledge",
                )
                if (tc.kind == "ask") fields += "question" to "这段说了什么？"

                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json(*fields.toTypedArray()),
                    quote = "SYNTHETIC_REVOKED_ORCHARD_CANARY_4242",
                    pages = pages,
                    scope = VisibleScope.learner(),
                    sourcesCurrent = { checks.incrementAndGet() <= 3 },
                )

                assertEquals(2, h.stub.requests, "${tc.name}: 必须实际执行到复核阶段")
                assertEquals(4, checks.get(), "${tc.name}: 复核结束后必须再次调用 sourcesCurrent()")
                assertEquals("原文已变化或当前不可见，暂时无法确认。", reply.str("text"), tc.name)
                assertTrue(reply.getValue("sources").jsonArray.isEmpty(), "${tc.name}: 失效后出处必须为空")
                assertNull(reply["layers"], "${tc.name}: 失效后不得返回含引文的 layers")
                assertFalse(canaryQuote in reply.toString(), "${tc.name}: 失效响应不得泄露原文")
                assertFalse("合成秋梨" in reply.toString(), "${tc.name}: 失效响应不得泄露回答正文")
            }
        }
    }

    /**
     * TON-2016 收口规则（合成文本）：复核说「部分」且要补后句、服务端补不了引（已到原文末尾）的句子直接丢掉，
     * 同题其他句子照留；「部分」且 `need=none` 的照旧保留并计作「部分」，不在丢弃之列（TON-2020 裁定维持）。
     */
    @Test
    fun stanceSemanticVerifyDropsUnexpandableNeedButKeepsOtherSentences() = runBlocking {
        val bookHash = "4".repeat(64)
        val first = "The apprentice proposed to his elder brother a weekly meal allowance."
        val second = "He quickly agreed to it, and the apprentice saved half of the stipend."
        val last = "With the money he bought books and read them at night."
        val pages = listOf(SourcePage("$bookHash:p9:100", 9, "$first $second $last"))
        Harness(enableSemanticVerify = true).use { h ->
            val gen = """
                {"paragraphs":[{"layer":"book","sentences":[
                  {"text":"学徒向兄长提出每周发一笔伙食费。","anchors":["S1"],"quote":"The apprentice proposed to his elder brother a weekly meal allowance"},
                  {"text":"兄长很快同意了，学徒省下了一半费用。","anchors":["S1"],"quote":"He quickly agreed to it"},
                  {"text":"他用省下的钱买书并在夜里读。","anchors":["S1"],"quote":"With the money he bought books and read them at night"}
                ]}],"boundary":null}
            """.trimIndent()
            val verify = """{"verdicts":[{"index":1,"verdict":"一致","need":"none"},{"index":2,"verdict":"部分","need":"none"},{"index":3,"verdict":"部分","need":"next"}]}"""
            h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verify)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "cc2016d", "kind" to "ask", "question" to "他怎么省钱的？", "stance" to "life"),
                quote = "He quickly agreed to it",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests, "丢句不得增加额外模型调用")
            val sents = reply.getValue("layers").jsonArray.single().jsonObject.getValue("sentences").jsonArray
            assertEquals(2, sents.size, "只丢补不了引的那一句，同题其他句子照留")
            assertEquals(first, sents[0].jsonObject.getValue("citations").jsonArray.single().jsonObject.str("quote"))
            assertEquals(second, sents[1].jsonObject.getValue("citations").jsonArray.single().jsonObject.str("quote"))
            assertFalse(last in reply.getValue("layers").toString(), "丢掉的句子不得留在回答里")
            assertEquals(JsonNull, reply.getValue("noBookNotice"), "还有「本书」句时不出兜底句")
            val gate = reply.getValue("gate").jsonObject
            assertEquals(1, gate.getValue("droppedSentences").jsonPrimitive.int)
            assertEquals(1, gate.getValue("partialSentences").jsonPrimitive.int, "need=none 的「部分」照旧保留")
            assertEquals(
                listOf(
                    "COACH stance.verify stance=life verdict=PARTIAL anchors=S1",
                    "COACH stance.verify stance=life verdict=PARTIAL_UNEXPANDED_NEXT_DROP anchors=S1",
                ),
                h.verifyLogs,
            )
        }
        // TON-2020 裁定（预发 O4-B 回归）：整题只有一条「部分 + need=none」时照旧保留，不得丢空落到兜底句
        Harness(enableSemanticVerify = true).use { h ->
            val gen = """
                {"paragraphs":[{"layer":"book","sentences":[
                  {"text":"兄长很快同意了，学徒省下了一半费用。","anchors":["S1"],"quote":"He quickly agreed to it"}
                ]}],"boundary":null}
            """.trimIndent()
            val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"none"}]}"""
            h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verify)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "cc2020e", "kind" to "ask", "question" to "他怎么省钱的？", "stance" to "life"),
                quote = "He quickly agreed to it",
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests, "丢句不得增加额外模型调用")
            val kept = reply.getValue("layers").jsonArray.single { it.jsonObject.str("layer") == "book" }
                .jsonObject.getValue("sentences").jsonArray
            assertEquals(listOf("兄长很快同意了，学徒省下了一半费用。"), kept.map { it.jsonObject.str("text") })
            assertEquals(JsonNull, reply.getValue("noBookNotice"), "还有「本书」句时不出兜底句")
            val gate = reply.getValue("gate").jsonObject
            assertEquals(0, gate.getValue("droppedSentences").jsonPrimitive.int)
            assertEquals(1, gate.getValue("partialSentences").jsonPrimitive.int)
            assertEquals(listOf("COACH stance.verify stance=life verdict=PARTIAL anchors=S1"), h.verifyLogs)
        }
    }

    /**
     * TON-2016 单测（合成文本）：
     * 1. 指代在前句（need=prev）：不加模型调用，服务端自动将前一句补进 citations 一起高亮并计作「一致」；
     * 2. 细节在后句截断（need=next）：超 400 字符截断句自动补入截断点之后的续文并计作「一致」，含对白语气词；
     * 3. 跨页句（need=prev）：原文块不带页长、确认不了前页块到了页尾，不跨页补引；按收口规则这句直接丢掉，整题丢空落到兜底句；
     * 4. 相邻句超出阅读进度（fiction + effectiveReadThroughPage / strictSinglePageOnly）：绝不补引，保持「部分」且不泄露越界页内容；
     * 5. 古籍篇章序数与常见文言转述词不再误拦，同时保持无关句与无根据事实数字照旧拦截。
     */
    @Test
    fun stanceSemanticVerifyExpandsAdjacentPrevNextCrossPageAndBlocksOutOfProgress() = runBlocking {
        val bookHash = "3".repeat(64)

        // 1. 指代在前句（need=prev）
        run {
            val prevSent = "The apprentice proposed to his elder brother a weekly meal allowance."
            val curSent = "He quickly agreed to it, and the apprentice saved half of the stipend."
            val block = "$prevSent $curSent"
            val pages = listOf(SourcePage("$bookHash:p9:100", 9, block))
            Harness(enableSemanticVerify = true).use { h ->
                val gen = """
                    {"paragraphs":[{"layer":"book","sentences":[
                      {"text":"兄长很快同意了伙食费方案，学徒省下了一半费用。","anchors":["S1"],"quote":"He quickly agreed to it"}
                    ]}],"boundary":null}
                """.trimIndent()
                val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"prev"}]}"""
                h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
                h.stub.completion(verify)
                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json("requestId" to "cc2016a", "kind" to "ask", "question" to "他怎么省钱的？", "stance" to "life"),
                    quote = "He quickly agreed to it",
                    pages = pages,
                    scope = VisibleScope.learner(),
                )
                assertEquals(2, h.stub.requests, "补引不得增加额外模型调用")
                val cites = reply.getValue("layers").jsonArray.single().jsonObject
                    .getValue("sentences").jsonArray.single().jsonObject
                    .getValue("citations").jsonArray
                assertEquals(2, cites.size, "need=prev 必须补入前句一起高亮")
                assertEquals(prevSent, cites[0].jsonObject.str("quote"))
                assertEquals(100, cites[0].jsonObject.getValue("startUtf16").jsonPrimitive.int)
                assertEquals(100 + prevSent.length, cites[0].jsonObject.getValue("endUtf16").jsonPrimitive.int)
                assertEquals(curSent, cites[1].jsonObject.str("quote"))
                assertEquals(0, reply.getValue("gate").jsonObject.getValue("partialSentences").jsonPrimitive.int, "补引成功后计作一致")
                assertEquals(listOf("COACH stance.verify stance=life verdict=PARTIAL_EXPANDED_PREV anchors=S1"), h.verifyLogs)
                assertTrue(h.verifyLogs.none { "apprentice" in it || "brother" in it }, "日志绝不能包含原文")
            }
        }

        // 2. 细节在后句截断（need=next）+ 对白后置语气标签
        run {
            val prefix = "Like a gardener who carefully tends one flowerbed at a time " +
                "instead of attempting to clear the entire hillside of stubborn weeds in a single afternoon, " +
                "before moving to the next plot across the wide stone terrace and " +
                "checking every border with steady patience through each season, " +
                "the craftsman hoped for "
            val shortQuote = "the quiet satisfaction of seeing on his slate the progress he"
            val tail = "made in skill, clearing each row of marks until a spotless slate appeared after twelve weeks."
            val longSent = "$prefix$shortQuote\n$tail"
            assertTrue(longSent.length > 400, "合成长句需超过 400 UTF-16 以触发截断")
            val dialogue = "“Do you not wish to know who rented the manor?” cried the host, impatiently."
            val block = "$longSent\n\n$dialogue"
            val pages = listOf(SourcePage("$bookHash:p47:200", 47, block))
            Harness(enableSemanticVerify = true).use { h ->
                val gen = """
                    {"paragraphs":[{"layer":"book","sentences":[
                      {"text":"工匠希望在石板上看到进步并清除标记直至石板干净。","anchors":["S1"],"quote":"$shortQuote"},
                      {"text":"主人不耐烦地问对方是否想知道谁租下了庄园。","anchors":["S1"],"quote":"Do you not wish to know who rented the manor?"}
                    ]}],"boundary":null}
                """.trimIndent()
                val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"next"},{"index":2,"verdict":"一致","need":"none"}]}"""
                h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
                h.stub.completion(verify)
                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json("requestId" to "cc2016b", "kind" to "ask", "question" to "这段说了什么？", "stance" to "life"),
                    quote = shortQuote,
                    pages = pages,
                    scope = VisibleScope.learner(),
                )
                assertEquals(2, h.stub.requests)
                val sents = reply.getValue("layers").jsonArray.single().jsonObject.getValue("sentences").jsonArray
                assertEquals(2, sents.size)
                val c0 = sents[0].jsonObject.getValue("citations").jsonArray
                assertEquals(2, c0.size, "截断长句 need=next 必须补入截断点之后的续文")
                assertEquals(shortQuote, c0[0].jsonObject.str("quote"))
                assertEquals(tail, c0[1].jsonObject.str("quote"))
                val tailStart = block.indexOf(tail)
                assertEquals(200 + tailStart, c0[1].jsonObject.getValue("startUtf16").jsonPrimitive.int)
                assertEquals(200 + tailStart + tail.length, c0[1].jsonObject.getValue("endUtf16").jsonPrimitive.int)
                // 对白后置语气标签由整句扩展直接覆盖
                val c1 = sents[1].jsonObject.getValue("citations").jsonArray
                assertEquals(dialogue, c1.single().jsonObject.str("quote"))
                assertEquals(0, reply.getValue("gate").jsonObject.getValue("partialSentences").jsonPrimitive.int)
            }
        }

        // 3. 跨页句（need=prev）：不跨页补引；收口规则下补不了引的句子丢掉，整题无「本书」句时给兜底句
        run {
            val p5Prefix = "The treatise teaches that harmony pervades every hall. "
            val p5Tail = "It explains that THE LANTERN (the central flame behind all outer forms and, in"
            val p6Head = "short, everything seen by our senses) is an enduring beacon."
            val pages = listOf(
                SourcePage("$bookHash:p5:0", 5, "$p5Prefix$p5Tail"),
                SourcePage("$bookHash:p6:0", 6, "$p6Head Another principle follows below."),
            )
            Harness(enableSemanticVerify = true).use { h ->
                val gen = """
                    {"paragraphs":[{"layer":"book","sentences":[
                      {"text":"书里说明那盏灯是持久不灭的明灯。","anchors":["S2"],"quote":"$p6Head"}
                    ]}],"boundary":null}
                """.trimIndent()
                val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"prev"}]}"""
                h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
                h.stub.completion(verify)
                val reply = h.reader.explain(
                    device = "d",
                    course = "library",
                    input = json(
                        "requestId" to "cc2016c",
                        "kind" to "ask",
                        "question" to "这里讲了什么？",
                        "stance" to "esoteric",
                        "guards" to JsonArray(listOf(JsonPrimitive("esoteric"))),
                        "sectionContext" to json("location" to "Chapter 1"),
                    ),
                    quote = p6Head,
                    pages = pages,
                    scope = VisibleScope.learner(),
                )
                assertEquals(2, h.stub.requests)
                assertFalse(p5Tail in reply.toString(), "跨页 need=prev 不得补引前页")
                assertTrue(reply.getValue("layers").jsonArray.none { it.jsonObject.str("layer") == "book" }, "补不了引的句子按收口规则丢掉")
                assertEquals(BookStanceCopy.noBookFallback(setOf(BookStanceGuard.ESOTERIC)), reply.str("noBookNotice"), "整题丢空落到兜底句")
                val gate = reply.getValue("gate").jsonObject
                assertEquals(0, gate.getValue("partialSentences").jsonPrimitive.int)
                assertEquals(1, gate.getValue("droppedSentences").jsonPrimitive.int)
                assertEquals(listOf("COACH stance.verify stance=esoteric verdict=PARTIAL_UNEXPANDED_PREV_DROP anchors=S2"), h.verifyLogs)
            }
        }

        // 4. 相邻句超出阅读进度：不准补引（即使 pack 中带入超进度块，或 strictSinglePageOnly 时跨页）
        run {
            val p5Text = "The detective paused at the garden gate."
            val p6Spoiler = "SYNTHETIC_SPOILER_NEXT_PAGE_8888 The butler confessed to stealing the emerald."
            val packWithOutOfProgress = StanceSourcePack.fromSourcePack(
                SourcePack(
                    listOf(
                        SourcePage("$bookHash:p5:0", 5, p5Text),
                        SourcePage("$bookHash:p6:0", 6, p6Spoiler),
                    ),
                ),
                BookStance.ORIGINAL,
            )
            val checked = assertNotNull(
                checkedStancePayload(
                    payload = """{"paragraphs":[{"layer":"book","sentences":[{"text":"侦探在花园门口停下并察觉了真相。","anchors":["S1"],"quote":"$p5Text"}]}],"boundary":null}""",
                    pack = packWithOutOfProgress,
                    stance = BookStance.ORIGINAL,
                    guards = setOf(BookStanceGuard.FICTION),
                    effectiveReadThroughPage = 5,
                ),
            )
            val verifyItems = extractStanceVerifyItems(
                result = checked,
                pack = packWithOutOfProgress,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 5,
            )
            assertNull(verifyItems.single().adjacentNext, "超进度邻页绝不能进入复核提示词")

            val logs = mutableListOf<String>()
            val applied = applyStanceSemanticVerdicts(
                result = checked,
                verdicts = mapOf(1 to StanceSemanticVerdictEntry(StanceSemanticVerdict.PARTIAL, StanceAdjacentNeed.NEXT)),
                pack = packWithOutOfProgress,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 5,
                onVerifyLog = logs::add,
            )
            val keptSent = (applied.layers.single() as CheckedStanceLayer.Book).sentences.single()
            assertEquals(1, keptSent.citations.size, "超出阅读进度的邻页绝不准补引")
            assertEquals(5, keptSent.citations.single().pdfPage)
            assertEquals(1, applied.partialSentences, "补不了时照旧算部分")
            assertEquals(0, applied.outOfRange)
            assertEquals(listOf("COACH stance.verify stance=original verdict=PARTIAL anchors=S1"), logs)
            assertFalse(p6Spoiler in applied.toResponseJson(1L).toString())

            // strictSinglePageOnly 时，即使前页 p4 < p5 也不准跨页补引
            val packStrict = StanceSourcePack.fromSourcePack(
                SourcePack(
                    listOf(
                        SourcePage("$bookHash:p4:0", 4, "Earlier page outside strict single page."),
                        SourcePage("$bookHash:p5:0", 5, p5Text),
                    ),
                ),
                BookStance.KNOWLEDGE,
            )
            val strictChecked = assertNotNull(
                checkedStancePayload(
                    payload = """{"paragraphs":[{"layer":"book","sentences":[{"text":"侦探停在花园门口。","anchors":["S2"],"quote":"$p5Text"}]}],"boundary":null}""",
                    pack = packStrict,
                    stance = BookStance.KNOWLEDGE,
                    guards = setOf(BookStanceGuard.FICTION),
                    effectiveReadThroughPage = 5,
                    strictSinglePageOnly = true,
                ),
            )
            val strictApplied = applyStanceSemanticVerdicts(
                result = strictChecked,
                verdicts = mapOf(1 to StanceSemanticVerdictEntry(StanceSemanticVerdict.PARTIAL, StanceAdjacentNeed.PREV)),
                pack = packStrict,
                guards = setOf(BookStanceGuard.FICTION),
                effectiveReadThroughPage = 5,
                strictSinglePageOnly = true,
            )
            assertEquals(1, (strictApplied.layers.single() as CheckedStanceLayer.Book).sentences.single().citations.size)
            assertEquals(1, strictApplied.partialSentences)
        }
    }

    /**
     * TON-2016 C1-A 误拦回归（合成古籍文本）：
     * 篇章序数（「第二问」「第三问」）与常见文言白话转述词（樂→高兴/开心、知→理解、慍→怨恼）不再被误判为无根据数字或漏引分句；
     * 同时无关陈述与无根据事实数字（「九座城池」）仍被严格拦截。
     */
    @Test
    fun classicalDiscourseOrdinalsAndGlossesAreNotFalsePositiveDroppedWhileUnrelatedClaimsStayBlocked() {
        val bookHash = "2".repeat(64)
        val block = "一之一\n\n師曰：「讀而時練之，不亦說乎？有友自遠方來，不亦樂乎？人不知而不慍，不亦賢者乎？」"
        val pack = StanceSourcePack.fromSourcePack(
            SourcePack(listOf(SourcePage("$bookHash:p2:0", 2, block))),
            BookStance.CLASSIC,
        )
        val payload = """
            {"paragraphs":[{"layer":"book","sentences":[
              {"text":"第一问用反问的方式说，读了又经常练习，不也是很快乐的事吗。","anchors":["S1"],"quote":"讀而時練之，不亦說乎"},
              {"text":"第二问接着说，有朋友从远方来，不也很高兴吗。","anchors":["S1"],"quote":"有友自遠方來，不亦樂乎"},
              {"text":"第三问说，即使不被理解，也不怨恼，不也是贤者吗。","anchors":["S1"],"quote":"人不知而不慍，不亦賢者乎"},
              {"text":"第二问说月球上有歌剧院。","anchors":["S1"],"quote":"有友自遠方來，不亦樂乎"},
              {"text":"这段原文写到了九座城池。","anchors":["S1"],"quote":"有友自遠方來，不亦樂乎"}
            ]}],"boundary":null}
        """.trimIndent()
        val res = assertNotNull(checkedStancePayload(payload, pack, BookStance.CLASSIC))
        val kept = (res.layers.single() as CheckedStanceLayer.Book).sentences
        assertEquals(3, kept.size, "三句合法白话转述都应保留，两句无关/编造数字句必须丢弃")
        assertEquals(2, res.droppedSentences)
    }

    /**
     * TON-2016 验收退回回归：普通提问按检索分数排块，补引必须按书、页和页内 UTF-16 区间认邻块，
     * 不能按发送包里的前后顺序；确认不了原文连续就保留「部分」。
     */
    @Test
    fun `adjacent citation follows source offsets not pack order`() {
        val book = "bk2016"
        val first = "The bell rang at noon and"
        val nearText = " everyone gathered in the yard."
        val farText = "Much later the river flooded the lower town."
        // 同页三块按检索分数排成：起点 0、900、紧接第一块终点；第一块终点 == 第三块起点
        val b0 = StanceSourceBlock("S1", "$book:p3:0", 3, 0, first)
        val bFar = StanceSourceBlock("S2", "$book:p3:900", 3, 900, farText)
        val bNear = StanceSourceBlock("S3", "$book:p3:${first.length}", 3, first.length, nearText)
        val sentence = CheckedStanceSentence(
            text = "钟声在正午响起，大家聚到院子里。",
            citations = listOf(CheckedStanceCitation("$book:p3:0", 3, 0, first.length, first)),
            anchors = listOf("S1"),
        )

        // 1. 乱序：need=next 必须补原文紧接着的块，而不是包里排在后面的远处块
        val outOfOrder = findAdjacentCitation(
            sentence, StanceAdjacentNeed.NEXT, StanceSourcePack(listOf(b0, bFar, bNear)), BookStance.LIFE, emptySet(),
        )
        assertNotNull(outOfOrder, "原文紧接着的块在包里时应补引")
        assertEquals("S3", outOfOrder.anchor)
        assertEquals(nearText.trim(), outOfOrder.citation.quote)
        assertEquals(first.length + 1, outOfOrder.citation.startUtf16)
        assertEquals(first.length + nearText.length, outOfOrder.citation.endUtf16)

        // 2. 缺块：紧接着的块不在包里，不得跳到远处块，保留「部分」
        val missing = findAdjacentCitation(
            sentence, StanceAdjacentNeed.NEXT, StanceSourcePack(listOf(b0, bFar)), BookStance.LIFE, emptySet(),
        )
        assertNull(missing, "原文连续无法确认时不得补引远处句")

        // 3. need=prev 同理：远处块排在前面也不能当成前句
        val s2 = CheckedStanceSentence(
            text = "大家聚到院子里。",
            citations = listOf(CheckedStanceCitation("$book:p3:${first.length}", 3, first.length + 1, first.length + nearText.length, nearText.trim())),
            anchors = listOf("S3"),
        )
        assertNull(
            findAdjacentCitation(s2, StanceAdjacentNeed.PREV, StanceSourcePack(listOf(bFar, bNear)), BookStance.LIFE, emptySet()),
            "前句块不在包里时不得把远处块当前句",
        )
        val prevHit = findAdjacentCitation(s2, StanceAdjacentNeed.PREV, StanceSourcePack(listOf(bFar, bNear, b0)), BookStance.LIFE, emptySet())
        assertEquals("S1", assertNotNull(prevHit).anchor)
    }

    /** TON-2016 裁定：原文块不带页长，确认不了前页块到了页尾，任何跨页候选都不补引。 */
    @Test
    fun `adjacent citation never crosses pages`() {
        val book = "bk2016x"
        val p5Head = "The treatise teaches that harmony pervades every hall. "
        val p5Tail = "It explains that THE LANTERN (the central flame behind all outer forms and, in"
        val p6Head = "short, everything seen by our senses) is an enduring beacon."
        // 第 5 页只发送了页中前一段（看起来句子没写完），第 6 页从第 0 位开始
        val p5 = StanceSourceBlock("S1", "$book:p5:0", 5, 0, "$p5Head$p5Tail")
        val p6 = StanceSourceBlock("S2", "$book:p6:0", 6, 0, "$p6Head Another principle follows below.")
        val prevSentence = CheckedStanceSentence(
            text = "书里说明那盏灯是持久不灭的明灯。",
            citations = listOf(CheckedStanceCitation("$book:p6:0", 6, 0, p6Head.length, p6Head)),
            anchors = listOf("S2"),
        )
        for (order in listOf(listOf(p5, p6), listOf(p6, p5))) {
            assertNull(
                findAdjacentCitation(prevSentence, StanceAdjacentNeed.PREV, StanceSourcePack(order), BookStance.ESOTERIC, emptySet()),
                "need=prev 不得补引前页",
            )
        }
        val nextSentence = CheckedStanceSentence(
            text = "书里提到那盏灯。",
            citations = listOf(CheckedStanceCitation("$book:p5:0", 5, p5Head.length, p5Head.length + p5Tail.length, p5Tail)),
            anchors = listOf("S1"),
        )
        for (order in listOf(listOf(p5, p6), listOf(p6, p5))) {
            assertNull(
                findAdjacentCitation(nextSentence, StanceAdjacentNeed.NEXT, StanceSourcePack(order), BookStance.ESOTERIC, emptySet()),
                "need=next 不得补引后页",
            )
        }
    }

    /**
     * TON-2020 单测 1（合成文本，缺说话人）：
     * 复核桩返回「部分 + prev」，说话人在同块前一句内，能自动补引并计为「一致」，不增加模型调用。
     */
    @Test
    fun stanceSemanticVerifyExpandsMissingSpeakerFromPrevInBlock() = runBlocking {
        val bookHash = "5".repeat(64)
        val speakerIntro = "师曰：先问学者何以守信。"
        val spokenLine = "言行相顾，方为可信之人。"
        val block = "$speakerIntro$spokenLine"
        val pages = listOf(SourcePage("$bookHash:p2:40", 2, block))
        Harness(enableSemanticVerify = true).use { h ->
            val gen = """
                {"paragraphs":[{"layer":"book","sentences":[
                  {"text":"老师称言行相顾方为可信之人。","anchors":["S1"],"quote":"$spokenLine"}
                ]}],"boundary":null}
            """.trimIndent()
            val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"prev"}]}"""
            h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verify)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "cc2020a", "kind" to "ask", "question" to "谁说了可信之人的标准？", "stance" to "classic"),
                quote = spokenLine,
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests, "补引不得增加额外模型调用")
            val cites = reply.getValue("layers").jsonArray.single().jsonObject
                .getValue("sentences").jsonArray.single().jsonObject
                .getValue("citations").jsonArray
            assertEquals(2, cites.size, "缺说话人且 need=prev 时必须补入块内前句")
            assertEquals(speakerIntro, cites[0].jsonObject.str("quote"))
            assertEquals(40, cites[0].jsonObject.getValue("startUtf16").jsonPrimitive.int)
            assertEquals(40 + speakerIntro.length, cites[0].jsonObject.getValue("endUtf16").jsonPrimitive.int)
            assertEquals(spokenLine, cites[1].jsonObject.str("quote"))
            val gate = reply.getValue("gate").jsonObject
            assertEquals(0, gate.getValue("partialSentences").jsonPrimitive.int, "补引成功后计为一致")
            assertEquals(0, gate.getValue("droppedSentences").jsonPrimitive.int)
            assertEquals(listOf("COACH stance.verify stance=classic verdict=PARTIAL_EXPANDED_PREV anchors=S1"), h.verifyLogs)
            assertTrue(h.verifyLogs.none { "守信" in it || "言行相顾" in it }, "日志只记原因码和 anchor 编号")
        }
    }

    /**
     * TON-2020 单测 2（合成文本，缺指代）：
     * 复核桩返回「部分 + prev」，代词/「这种」的指代对象在同块前一句内，能自动补引并计为「一致」，不增加模型调用。
     */
    @Test
    fun stanceSemanticVerifyExpandsMissingReferentFromPrevInBlock() = runBlocking {
        val bookHash = "6".repeat(64)
        val referentSent = "The inspector kept a cedar ledger of every lantern along the pier."
        val pronounSent = "This record settled every dispute about the winter watch."
        val block = "$referentSent $pronounSent"
        val pages = listOf(SourcePage("$bookHash:p4:60", 4, block))
        Harness(enableSemanticVerify = true).use { h ->
            val gen = """
                {"paragraphs":[{"layer":"book","sentences":[
                  {"text":"这种雪松木灯具台账解决了冬季值守的全部争议。","anchors":["S1"],"quote":"$pronounSent"}
                ]}],"boundary":null}
            """.trimIndent()
            val verify = """{"verdicts":[{"index":1,"verdict":"部分","need":"prev"}]}"""
            h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verify)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "cc2020b", "kind" to "ask", "question" to "是什么解决了争议？", "stance" to "knowledge"),
                quote = pronounSent,
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests, "补引不得增加额外模型调用")
            val cites = reply.getValue("layers").jsonArray.single().jsonObject
                .getValue("sentences").jsonArray.single().jsonObject
                .getValue("citations").jsonArray
            assertEquals(2, cites.size, "缺指代且 need=prev 时必须补入块内前句")
            assertEquals(referentSent, cites[0].jsonObject.str("quote"))
            assertEquals(60, cites[0].jsonObject.getValue("startUtf16").jsonPrimitive.int)
            assertEquals(60 + referentSent.length, cites[0].jsonObject.getValue("endUtf16").jsonPrimitive.int)
            assertEquals(pronounSent, cites[1].jsonObject.str("quote"))
            val gate = reply.getValue("gate").jsonObject
            assertEquals(0, gate.getValue("partialSentences").jsonPrimitive.int, "补引成功后计为一致")
            assertEquals(0, gate.getValue("droppedSentences").jsonPrimitive.int)
            assertEquals(listOf("COACH stance.verify stance=knowledge verdict=PARTIAL_EXPANDED_PREV anchors=S1"), h.verifyLogs)
            assertTrue(h.verifyLogs.none { "cedar" in it || "lantern" in it }, "日志只记原因码和 anchor 编号")
        }
    }

    /**
     * TON-2020 单测 3（合成文本，复核桩返回「一致」，断言复核提示词包含三类必判规则与 need 规则）：
     * 说话人或观点的归属、代词或「这种」「上述」的指代对象、列举的具体项只出现在高亮以外时不能判「一致」，
     * 应判「部分」并按缺在前文或后文给 prev/next，none 只留给前后句都补不上的情况。
     */
    @Test
    fun stanceSemanticVerifyPromptEnforcesSpeakerReferentAndEnumerationRules() = runBlocking {
        val bookHash = "7".repeat(64)
        val sentenceText = "The curator listed mint, sage, and fennel in the garden catalog."
        val pages = listOf(SourcePage("$bookHash:p1:0", 1, sentenceText))
        Harness(enableSemanticVerify = true).use { h ->
            val gen = """
                {"paragraphs":[{"layer":"book","sentences":[
                  {"text":"馆长在花园目录里列出了薄荷、鼠尾草和茴香。","anchors":["S1"],"quote":"$sentenceText"}
                ]}],"boundary":null}
            """.trimIndent()
            val verify = """{"verdicts":[{"index":1,"verdict":"一致","need":"none"}]}"""
            h.stub.stream(1, gen, StubTutor.terminal("complete"), StubTutor.DONE)
            h.stub.completion(verify)
            val reply = h.reader.explain(
                device = "d",
                course = "library",
                input = json("requestId" to "cc2020c", "kind" to "ask", "question" to "馆长列出了哪几种香草？", "stance" to "knowledge"),
                quote = sentenceText,
                pages = pages,
                scope = VisibleScope.learner(),
            )
            assertEquals(2, h.stub.requests)
            assertEquals(1, reply.getValue("layers").jsonArray.single().jsonObject.getValue("sentences").jsonArray.size)
            assertEquals(0, reply.getValue("gate").jsonObject.getValue("partialSentences").jsonPrimitive.int)

            val verifyReqJson = Json.parseToJsonElement(h.stub.requestBodies[1]).jsonObject
            val systemPrompt = verifyReqJson.getValue("messages").jsonArray
                .first { it.jsonObject.str("role") == "system" }
                .jsonObject.str("content")
            assertTrue("说话人或观点的归属" in systemPrompt, "复核提示词必须明确规定说话人或观点的归属判法")
            assertTrue("代词或「这种」「上述」的指代对象" in systemPrompt, "复核提示词必须明确规定代词或「这种」「上述」指代对象判法")
            assertTrue("列举的具体项" in systemPrompt, "复核提示词必须明确规定列举的具体项判法")
            assertTrue("MUST NOT classify it as \"一致\"" in systemPrompt, "三类缺项必须禁止判一致")
            assertTrue("前后句都补不上" in systemPrompt, "none 必须限定只留给前后句都补不上的情况")
        }
    }
}
