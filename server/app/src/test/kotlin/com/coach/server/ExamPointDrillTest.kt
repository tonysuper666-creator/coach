package com.coach.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExamPointDrillTest {
    private val quote = "Supply shifts when input costs fall."
    private val textbook = "Supply shifts when input costs fall. Demand slopes down."

    @Test
    fun essayEligibilityFollowsTechniqueAndFormat() {
        assertTrue(ExamPointDrillGate.essayEligible("", listOf("EXPLANATION")))
        assertTrue(ExamPointDrillGate.essayEligible("", listOf("comparison")))
        assertTrue(ExamPointDrillGate.essayEligible("", listOf("APPLICATION")))
        assertTrue(ExamPointDrillGate.essayEligible("含论述题", listOf("CALCULATION")))
        assertFalse(ExamPointDrillGate.essayEligible("", listOf("CALCULATION")))
        assertFalse(ExamPointDrillGate.essayEligible("", listOf("RECALL")))
        assertFalse(ExamPointDrillGate.essayEligible("只考选择题", emptyList()))
        assertFalse(ExamPointDrillGate.essayEligible("multiple choice", emptyList()))
        assertTrue(ExamPointDrillGate.essayEligible("", emptyList()))
        assertTrue(ExamPointDrillGate.essayEligible("short answer", emptyList()))
    }

    @Test
    fun agreeingCheckerStoresThreeChoicesAndHidesTheKeyFromTheChecker() = runBlocking {
        val gen = script(haiku) { call ->
            assertEquals(1, call)
            choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C"))
        }
        val check = script(gpt) { call ->
            assertEquals(1, call)
            votes(listOf("c1" to "A", "c2" to "B", "c3" to "C"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(3, body.arr("choices").size)
        assertEquals(0, body.int("missingChoices"))
        assertEquals(3, body.int("checked"))
        assertEquals(3, body.int("agreed"))
        assertFalse(body.bool("essayMissing"))
        assertTrue(body["essay"] !is kotlinx.serialization.json.JsonObject)
        assertEquals("A", option(body, 0, 0).str("letter"))
        // The key moves to a seeded position at admission, so find it instead of assuming A.
        val storedOptions = body.arr("choices")[0].jsonObject["options"] as JsonArray
        val key = storedOptions.map { it.jsonObject }.single { opt -> opt.bool("correct") }
        assertEquals("option A for c1", key.str("text"))
        assertEquals(listOf("A", "B", "C", "D"), storedOptions.map { it.jsonObject.str("letter") })
        assertTrue(check.prompts.single().contains(quote))
        assertFalse(check.prompts.single().contains("REASON_SENTINEL"))
        assertFalse(check.prompts.single().contains("\"correct\""))
        assertEquals(listOf("exam_point_check"), check.tasks)
        assertEquals(listOf("exam_point_drill"), gen.tasks)
    }

    @Test
    fun secondCheckerVoteAdmitsAndBothVotesCount() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A")) }
        val check = script(gpt) { call ->
            if (call == 1) votes(listOf("c1" to "B")) else votes(listOf("c1" to "A"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(1, body.arr("choices").size)
        assertEquals(2, body.int("missingChoices"))
        assertEquals(2, body.int("checked"))
        assertEquals(1, body.int("agreed"))
        assertEquals(2, check.prompts.size)
        assertTrue(check.keys[0].startsWith("drill-check-"))
        assertTrue(check.keys[1].startsWith("drill-recheck-"))
    }

    @Test
    fun twoMismatchesAreDiscarded() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A", "c2" to "B")) }
        val check = script(gpt) { call ->
            if (call == 1) votes(listOf("c1" to "C", "c2" to "B")) else votes(listOf("c1" to "D"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(1, body.arr("choices").size)
        assertEquals(2, body.int("missingChoices"))
        assertEquals(1, body.obj("discards").int("answer_mismatch"))
        assertEquals(3, body.int("checked"))
        assertEquals(1, body.int("agreed"))
    }

    @Test
    fun badCitationIsRewrittenOnceThenDropped() = runBlocking {
        val bad = choicesJson(listOf("c1" to "A"), quote = "not in the source")
        val gen = script(haiku) { bad }
        val check = script(gpt) { error("checker must not see a citation that failed locally") }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(0, body.arr("choices").size)
        assertEquals(3, body.int("missingChoices"))
        assertEquals(1, body.obj("discards").int("source_mismatch"))
        assertEquals(0, check.prompts.size)
        assertEquals(2, gen.prompts.size)
        assertTrue(gen.keys[0].startsWith("drill-gen-"))
        assertTrue(gen.keys[1].startsWith("drill-repair-"))
        assertFalse(gen.keys[0] == gen.keys[1])
    }

    @Test
    fun textbookRequiresTextbookCitationEvenWhenTheSlideHasTheSameSentence() = runBlocking {
        val gen = script(haiku) { call ->
            val book = if (call == 1) "slides" else "tb"
            choicesJson(listOf("c1" to "A"), bookId = book)
        }
        val check = script(gpt) { votes(listOf("c1" to "A")) }
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", textbook, "Textbook"))
            add(block("slides", "LECTURE_SLIDES", textbook, "Slides"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(1, body.arr("choices").size)
        val storedBook = option(body, 0, 0).obj("citation").str("bookId")
        assertEquals("tb", storedBook)
        assertEquals("CORE_TEXTBOOK", option(body, 0, 0).obj("citation").str("role"))
    }

    @Test
    fun slideCitationIsAllowedWhenNoTextbookIsPresent() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C"), bookId = "slides") }
        val check = script(gpt) { votes(listOf("c1" to "A", "c2" to "B", "c3" to "C"), bookId = "slides") }
        val blocks = buildJsonArray { add(block("slides", "LECTURE_SLIDES", textbook, "Slides")) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(3, body.arr("choices").size)
        assertEquals(0, body.int("missingChoices"))
    }

    @Test
    fun pastExamTextNeverReachesTheGenerator() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val check = script(gpt) { votes(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", textbook, "Textbook"))
            add(block("old", "PAST_EXAM", "PAST_ONLY_SECRET", "2020 真题"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(3, body.arr("choices").size)
        assertFalse(gen.prompts.single().contains("PAST_ONLY_SECRET"))
        assertFalse(gen.prompts.single().contains("2020 真题"))
        val onlyPast = ExamPointDrillPipeline(
            script(haiku) { error("no model") },
            script(gpt) { error("no model") },
        ).generate(input(choiceOnly = true, blocks = buildJsonArray {
            add(block("old", "PAST_EXAM", "PAST_ONLY_SECRET", "2020 真题"))
        }))
        assertEquals("只有往年题，不能进题库", onlyPast.str("emptyReason"))
        assertEquals(0, onlyPast.arr("choices").size)
        assertEquals(3, onlyPast.int("missingChoices"))
    }

    @Test
    fun noMaterialsExplainsTheGapWithoutAModelCall() = runBlocking {
        val body = ExamPointDrillPipeline(
            script(haiku) { error("no model") },
            script(gpt) { error("no model") },
        ).generate(input(choiceOnly = true, blocks = buildJsonArray {}))
        assertEquals("没有可引用的教材或讲义", body.str("emptyReason"))
        assertEquals(0, body.arr("choices").size)
    }

    @Test
    fun nonHaikuGeneratorIsNotAdmittedAndTheCheckerIsNotCalled() = runBlocking {
        val gen = script("gpt-6.2-sol") { choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val check = script(gpt) { error("checker must not run") }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(0, body.arr("choices").size)
        assertEquals(1, body.obj("discards").int("wrong_vendor"))
        assertEquals("出题模型不是 Haiku，整批未入库", body.str("emptyReason"))
        assertEquals(0, check.prompts.size)
    }

    @Test
    fun copiedStemIsDiscardedAsRecall() = runBlocking {
        val source = "供给曲线会向右移动因为成本下降。"
        val stem = "供给曲线会向右移动因为成这是理解题"
        val gen = script(haiku) {
            choicesJson(listOf("c1" to "A"), quote = "成本下降", stem = stem)
        }
        val check = script(gpt) { error("recall stem must not be checked") }
        val blocks = buildJsonArray { add(block("tb", "CORE_TEXTBOOK", source, "教材")) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(0, body.arr("choices").size)
        assertEquals(1, body.obj("discards").int("recall_stem"))
        assertEquals(0, check.prompts.size)
        assertEquals(2, gen.prompts.size)
    }

    @Test
    fun essayFailureKeepsTheChoicesAndASecondSupportedRoundStoresTheOutline() = runBlocking {
        val gen = script(haiku) { draftWithEssay() }
        val failing = script(gpt) {
            votes(listOf("c1" to "A", "c2" to "B", "c3" to "C"), essaySupported = listOf(false, false))
        }
        val failed = ExamPointDrillPipeline(gen, failing).generate(input(choiceOnly = false))
        assertEquals(3, failed.arr("choices").size)
        assertTrue(failed.bool("essayMissing"))
        assertTrue(failed["essay"] !is kotlinx.serialization.json.JsonObject)
        assertEquals(1, failed.obj("discards").int("essay_unsupported"))
        assertEquals(7, failed.int("checked"))
        assertEquals(3, failed.int("agreed"))

        val repairing = script(gpt) { call ->
            val supported = call == 2
            votes(listOf("c1" to "A", "c2" to "B", "c3" to "C"), essaySupported = listOf(supported, supported))
        }
        val stored = ExamPointDrillPipeline(script(haiku) { draftWithEssay() }, repairing).generate(input(choiceOnly = false))
        assertEquals(3, stored.arr("choices").size)
        assertFalse(stored.bool("essayMissing"))
        assertEquals(2, stored.obj("essay").arr("paragraphs").size)
        assertEquals(7, stored.int("checked"))
        assertEquals(5, stored.int("agreed"))
    }

    @Test
    fun checkerQuoteInTheTextbookIsKeptWhenTheBookIdIsWrong() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A"), bookId = "tb") }
        val check = script(gpt) { votes(listOf("c1" to "A"), bookId = "slides") }
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", textbook, "Textbook"))
            add(block("slides", "LECTURE_SLIDES", "A classroom example of a price ceiling.", "Slides"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(1, body.arr("choices").size)
        assertEquals(2, body.int("missingChoices"))
        assertEquals("tb", option(body, 0, 0).obj("citation").str("bookId"))
        assertEquals(1, check.prompts.size)
        assertFalse(body.toString().contains("A classroom example"))
    }

    @Test
    fun slideOnlyCheckerQuoteIsStillDiscarded() = runBlocking {
        val slide = "A classroom example of a price ceiling stays on the slide."
        val gen = script(haiku) { choicesJson(listOf("c1" to "A"), bookId = "tb") }
        val check = script(gpt) { votes(listOf("c1" to "A"), bookId = "slides", quote = slide) }
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", textbook, "Textbook"))
            add(block("slides", "LECTURE_SLIDES", slide, "Slides"))
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(0, body.arr("choices").size)
        assertEquals(1, body.obj("discards").int("source_mismatch"))
        assertEquals(2, check.prompts.size)
    }

    @Test
    fun malformedChoiceOnlyBatchIsRegeneratedOnceAndBlindChecked() = runBlocking {
        val keys = listOf("c1" to "A", "c2" to "B", "c3" to "C", "c4" to "D", "c5" to "A")
        val gen = script(haiku) { call -> if (call == 1) """{"choices":[""" else choicesJson(keys) }
        val check = script(gpt) { votes(keys) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(2, gen.keys.distinct().size)
        assertEquals(5, body.arr("choices").size)
        assertEquals(5, body.int("agreed"))
    }

    @Test
    fun longMultibyteBooksFitBothBridgeRequestsAndKeepOriginalCitationOffsets() = runBlocking {
        val filler = "旁边还有别的章节内容。".repeat(500)
        val text = "$filler\n$quote"
        val blocks = buildJsonArray {
            for (page in 1..24) add(block("tb", "CORE_TEXTBOOK", if (page == 24) text else filler, "Textbook", page))
        }
        val gen = script(haiku) { choicesJson(listOf("c1" to "A")) }
        val check = script(gpt) { votes(listOf("c1" to "A")) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        for (transport in listOf(gen, check)) {
            val bytes = (transport.systems.single() + transport.prompts.single()).toByteArray().size
            assertTrue(bytes + 4096 < 90_000)
        }
        val citation = option(body, 0, 0).obj("citation")
        assertEquals(24, citation.int("page"))
        assertEquals(text.indexOf(quote), citation.int("startUtf16"))
    }

    @Test
    fun thinEvidenceProducesOneSupportedQuestionWithoutAQuotaRetry() = runBlocking {
        val keys = listOf("c1" to "A")
        val gen = script(haiku) { choicesJson(keys) }
        val check = script(gpt) { votes(keys) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))

        val instructions = gen.systems.single()
        assertTrue(instructions.contains("最多 5 道"))
        assertTrue(instructions.contains("宁可少写"))
        assertTrue(instructions.contains("完整连续原句或子句"))
        assertEquals(1, body.arr("choices").size)
        assertEquals(1, body.int("agreed"))
        assertEquals(quote, option(body, 0, 0).obj("citation").str("quote"))
        assertEquals(2, body.int("missingChoices"))
    }

    @Test
    fun pagesThatFitTravelWholeEvenBeyondTheOldCutoffs() = runBlocking {
        val pages = (141..150).associateWith { page ->
            "Synthetic explanation for page $page. ".repeat(115) + "End of page $page."
        }
        val blocks = buildJsonArray {
            pages.forEach { (page, text) -> add(block("tb", "CORE_TEXTBOOK", text, "Textbook", page)) }
            add(block("slides", "LECTURE_SLIDES", "Review the model assumptions.", "Slides"))
        }
        val gen = script(haiku) { """{"choices":[],"essay":null}""" }
        ExamPointDrillPipeline(gen, script(gpt) { error("no questions") }).generate(input(true, blocks))
        val sent = Json.parseToJsonElement(gen.prompts.single()).jsonObject.arr("materials")
        assertEquals(pages, sent.map { it.jsonObject }.filter { it.str("bookId") == "tb" }
            .associate { it.int("page") to it.str("text") })
    }

    @Test
    fun overBudgetMaterialsKeepEveryPageAndRotatePassagesAcrossPoints() = runBlocking {
        val repeated = "Supply links costs to the response in this example."
        val pages = (131..150).associateWith { page ->
            val detail = if (page == 150) "This passage explains the cost model." else repeated
            (1..70).joinToString(" ") { i -> "合成第${page}页第${i}组，注明 \"条件\" 🧪。$detail" } +
                if (page == 150) " $quote" else ""
        }
        val blocks = buildJsonArray {
            pages.forEach { (page, text) -> add(block("tb", "CORE_TEXTBOOK", text, "Textbook", page)) }
            add(block("slides", "LECTURE_SLIDES", "A contextual reminder.", "Slides"))
        }
        suspend fun materials(point: String): JsonArray {
            // The only support for these options is at the very end of the last textbook page.
            val keys = listOf("c1" to "A")
            val gen = script(haiku) { choicesJson(keys, page = 150) }
            val check = script(gpt) { votes(keys, page = 150) }
            val request = buildJsonObject {
                input(true, blocks).forEach { (key, value) -> put(key, value) }
                put("topicId", point)
            }
            val body = ExamPointDrillPipeline(gen, check).generate(request)
            assertEquals(1, body.int("agreed"))
            val citation = option(body, 0, 0).obj("citation")
            assertEquals(150, citation.int("page"))
            assertEquals(quote, pages.getValue(150).substring(citation.int("startUtf16"), citation.int("endUtf16")))
            val seen = listOf(gen, check).map { transport ->
                val prompt = transport.prompts.single()
                assertTrue((transport.systems.single() + prompt).toByteArray().size + 4096 <= 90_000)
                Json.parseToJsonElement(prompt).jsonObject.arr("materials")
            }
            assertEquals(seen.first(), seen.last())
            val textbookRows = seen.first().map { it.jsonObject }.filter { it.str("bookId") == "tb" }
            assertEquals(pages.keys, textbookRows.map { it.int("page") }.toSet())
            textbookRows.forEach { row ->
                assertTrue(row.str("text").contains(if (row.int("page") == 150) quote else repeated))
                assertTrue(row.str("text") in pages.getValue(row.int("page")))
            }
            return seen.first()
        }
        val first = materials("point-one")
        assertEquals(first, materials("point-one"))
        assertFalse(first == materials("point-two"))
    }

    @Test
    fun fencedJsonStillParses() = runBlocking {
        val gen = script(haiku) { "```json\n${choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C"))}\n```" }
        val check = script(gpt) { votes(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true))
        assertEquals(3, body.arr("choices").size)
    }

    @Test
    fun tocOnlyBlocksReturnTruthfulEmptyReasonWithoutCallingModel() = runBlocking {
        val tocText = """
            Contents
            1.1 Why study orbital mechanics 3
            2.3 Measuring tidal forces 19
            10.3 Resonance in planetary rings 184
            14.2 Solar wind dynamics 290
        """.trimIndent()
        val blocks = buildJsonArray { add(block("tb", "CORE_TEXTBOOK", tocText, "Synthetic Textbook")) }
        val body = ExamPointDrillPipeline(
            script(haiku) { error("generator must not run on TOC-only blocks") },
            script(gpt) { error("checker must not run on TOC-only blocks") },
        ).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(0, body.arr("choices").size)
        assertEquals("材料只有目录页，无法出题", body.str("emptyReason"))
    }

    @Test
    fun endOfChapterExercisesAreStrippedAndCannotBeCitedAsFacts() = runBlocking {
        val bodyText = "Tidal locking occurs when a moon's rotation period matches its orbital period around a planet."
        val exerciseStatement = "Every moon in the outer system always experiences complete tidal locking within one year."
        val mixedPage = """
            $bodyText

            Exercises
            Determine whether each of the following statements is true, false, or unclear.
            1. $exerciseStatement
            2. Suppose a probe orbits at twice the radius. (a) Compute the period. (b) Explain your answer.
        """.trimIndent()
        val continuationPage = """
            3. Evaluate whether higher orbital eccentricity raises heating.
            4. Suppose a fictional ring has mass M. (a) Derive the torque. (b) Discuss stability.
            5. Explain why resonance zones shift over time?
        """.trimIndent()
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", mixedPage, "Synthetic Textbook", page = 40))
            add(block("tb", "CORE_TEXTBOOK", continuationPage, "Synthetic Textbook", page = 41))
        }
        val gen = script(haiku) {
            choicesJson(
                listOf("c1" to "A"),
                quote = exerciseStatement,
                stem = "What happens to tidal locking in outer moons?",
            )
        }
        val check = script(gpt) { error("exercise citation must fail locally before checker") }
        val mixedInput = buildJsonObject {
            put("topicId", "point-tidal")
            put("topicTitle", "Tidal locking")
            put("sourcesHash", "src-ex")
            put("examFormat", "只考选择题")
            put("blocks", blocks)
        }
        val mixedBody = ExamPointDrillPipeline(gen, check).generate(mixedInput)
        assertEquals(0, mixedBody.arr("choices").size)
        assertEquals(1, mixedBody.obj("discards").int("source_mismatch"))
        assertFalse(gen.prompts.first().contains(exerciseStatement))
        assertFalse(gen.prompts.first().contains("fictional ring"))

        val exerciseOnly = ExamPointDrillPipeline(
            script(haiku) { error("no model on exercise-only blocks") },
            script(gpt) { error("no model on exercise-only blocks") },
        ).generate(input(choiceOnly = true, blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", "Exercises\nTrue, False, or Unclear\n1. $exerciseStatement", "Synthetic Textbook", page = 42))
        }))
        assertEquals(0, exerciseOnly.arr("choices").size)
        assertEquals("材料只有章末习题，不能作为教材结论出题", exerciseOnly.str("emptyReason"))
    }

    @Test
    fun zeroQuestionEmptyReasonsReportModelEmptyAndCheckerRejectionTruthfully() = runBlocking {
        // Case 1: generator writes choices: [] and essay: null -> essay malformed discard must NOT hide empty choices reason
        val emptyGen = script(haiku) { """{"choices":[],"essay":null}""" }
        val noCheck = script(gpt) { error("checker must not run when generator produced nothing") }
        val emptyBody = ExamPointDrillPipeline(emptyGen, noCheck).generate(input(choiceOnly = false))
        assertEquals(0, emptyBody.arr("choices").size)
        assertEquals("模型没有写出可用的题", emptyBody.str("emptyReason"))

        // Case 2: generator writes valid choice, checker rejects both rounds with answer_mismatch
        val validGen = script(haiku) { choicesJson(listOf("c1" to "A")) }
        val rejectingCheck = script(gpt) { votes(listOf("c1" to "D")) }
        val rejectedBody = ExamPointDrillPipeline(validGen, rejectingCheck).generate(input(choiceOnly = true))
        assertEquals(0, rejectedBody.arr("choices").size)
        assertTrue(rejectedBody.str("emptyReason").contains("核对全部拒掉"))
        assertEquals(1, rejectedBody.obj("discards").int("answer_mismatch"))
    }

    @Test
    fun qualityGatesRejectTocStemsOffTopicDuplicatesAndWeakQuotes() = runBlocking {
        val richPage = """
            Solar wind dynamics: Charged particles stream outward from the stellar corona and compress planetary magnetospheres.
            Tidal locking: Synchronous rotation aligns one hemisphere toward the host body over long timescales.
            When solar wind pressure intensifies, the magnetopause moves inward toward the planet.
        """.trimIndent()
        val blocks = buildJsonArray { add(block("tb", "CORE_TEXTBOOK", richPage, "Synthetic Textbook")) }
        val topicInput = buildJsonObject {
            put("topicId", "point-sw")
            put("topicTitle", "Solar wind dynamics")
            put("sourcesHash", "src-sw")
            put("examFormat", "只考选择题")
            put("blocks", blocks)
        }
        val goodQuote = "Charged particles stream outward from the stellar corona and compress planetary magnetospheres."
        val secondQuote = "When solar wind pressure intensifies, the magnetopause moves inward toward the planet."
        val tidalQuote = "Synchronous rotation aligns one hemisphere toward the host body over long timescales."
        val mixedDrafts = buildJsonObject {
            put("choices", buildJsonArray {
                // c1: valid on-topic question
                add(choiceObj("c1", "How does stronger solar wind alter a planet's magnetosphere?", "A",
                    "It pushes the magnetopause closer to the planet.", secondQuote))
                // c2: TOC location stem -> toc_question
                add(choiceObj("c2", "Which section covers solar wind dynamics in this book?", "A",
                    "Section 14.2 covers solar wind.", goodQuote))
                // c3: off-topic (tests tidal locking on same page instead of solar wind) -> off_topic
                add(choiceObj("c3", "Why does synchronous rotation align one hemisphere toward a host body?", "A",
                    "Because tidal locking synchronizes rotation.", tidalQuote))
                // c4: duplicate of c1 (same concept and answer) -> duplicate_question
                add(choiceObj("c4", "How does stronger solar wind alter a planet's magnetosphere?", "A",
                    "It pushes the magnetopause closer to the planet.", secondQuote))
                // c5: weak 2-word distractor quote -> source_mismatch
                add(choiceObj("c5", "What streams outward during solar wind events?", "A",
                    "Charged particles from the corona.", goodQuote, distractorQuote = "solar wind"))
            })
            put("essay", kotlinx.serialization.json.JsonNull)
        }.toString()

        val gen = script(haiku) { mixedDrafts }
        val check = script(gpt) {
            buildJsonObject {
                put("answers", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "c1")
                        put("letter", "A")
                        put("onTopic", true)
                        put("support", cite("tb", secondQuote))
                    })
                    add(buildJsonObject {
                        put("id", "c3")
                        put("letter", "A")
                        put("onTopic", false)
                        put("support", cite("tb", tidalQuote))
                    })
                })
                put("essay", buildJsonArray {})
            }.toString()
        }
        val body = ExamPointDrillPipeline(gen, check).generate(topicInput)
        assertEquals(1, body.arr("choices").size)
        assertEquals("c1", body.arr("choices")[0].jsonObject.str("id"))
        val discards = body.obj("discards")
        assertEquals(1, discards.int("toc_question"))
        assertEquals(1, discards.int("off_topic"))
        assertEquals(1, discards.int("duplicate_question"))
        assertEquals(1, discards.int("source_mismatch"))
    }

    @Test
    fun chineseQuestionForEnglishTopicPassesLocallyAndIsJudgedSemanticallyByChecker() = runBlocking {
        // Quote describes the experiment's year-two outcome without repeating literal words "insurance" or "experiment".
        val bodyQuote = "Participants showed no statistically significant reduction in blood pressure or cholesterol after two years."
        val blocks = buildJsonArray {
            add(block("tb", "CORE_TEXTBOOK", bodyQuote, "Synthetic Textbook", page = 54))
        }
        val topicInput = buildJsonObject {
            put("topicId", "point-exp")
            put("topicTitle", "Synthetic Regional Coverage Experiment")
            put("sourcesHash", "src-zh")
            put("examFormat", "只考选择题")
            put("blocks", blocks)
        }
        val gen = script(haiku) {
            buildJsonObject {
                put("choices", buildJsonArray {
                    add(choiceObj(
                        "c1",
                        "在该地区覆盖试点满两年后，关于参与者的生理健康指标，哪项结论符合教材？",
                        "A",
                        "血压与胆固醇未出现统计学上显著的下降。",
                        bodyQuote,
                    ))
                })
                put("essay", kotlinx.serialization.json.JsonNull)
            }.toString()
        }
        val check = script(gpt) {
            buildJsonObject {
                put("answers", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "c1")
                        put("letter", "A")
                        put("onTopic", true)
                        put("support", cite("tb", bodyQuote))
                    })
                })
                put("essay", buildJsonArray {})
            }.toString()
        }
        val body = ExamPointDrillPipeline(gen, check).generate(topicInput)
        assertEquals(1, body.arr("choices").size)
        assertEquals(0, body.obj("discards").int("off_topic"))
        assertEquals(1, check.prompts.size)
    }

    @Test
    fun serverPrepareStopsExerciseTailAtNumericChapterHeading() {
        val blocks = listOf(
            CourseMaterialTextBlock("b1", "tb", "Book", "CORE_TEXTBOOK", 1, 55, 0,
                "2.6 Exercises\nDetermine whether each of the following statements is true, false, or unclear.\n1. False claim."),
            CourseMaterialTextBlock("b1b", "tb", "Book", "CORE_TEXTBOOK", 1, 56, 0,
                "Part IV\nInternational Grid Systems\n15 Regional Interconnectors\n16 The Nordic Grid Model"),
            CourseMaterialTextBlock("b2", "tb", "Book", "CORE_TEXTBOOK", 1, 57, 0,
                "3 Demand for energy: the thermal model\nThermal inertia slows indoor temperature swings during peak tariffs."),
        )
        val (kept, reason) = ExamPointDrillGate.prepare(blocks)
        assertNull(reason)
        assertEquals(listOf(57), kept.map { it.page })
    }

    @Test
    fun checkerSystemPromptExplicitlyInstructsCrossLanguageSemanticOnTopicJudgment() = runBlocking {
        val bodyQuote = "Participants showed no statistically significant reduction in blood pressure or cholesterol after two years."
        val blocks = buildJsonArray { add(block("tb", "CORE_TEXTBOOK", bodyQuote, "Synthetic Textbook", page = 54)) }
        val gen = script(haiku) {
            buildJsonObject {
                put("choices", buildJsonArray {
                    add(choiceObj("c1", "两年后参与者的指标变化符合哪项结论？", "A", "血压与胆固醇未显著下降。", bodyQuote))
                })
                put("essay", kotlinx.serialization.json.JsonNull)
            }.toString()
        }
        val check = script(gpt) { votes(listOf("c1" to "A"), quote = bodyQuote) }
        val topicInput = buildJsonObject {
            put("topicId", "point-exp")
            put("topicTitle", "Synthetic Coverage Experiment")
            put("sourcesHash", "src-zh-prompt")
            put("examFormat", "只考选择题")
            put("blocks", blocks)
        }
        ExamPointDrillPipeline(gen, check).generate(topicInput)
        assertTrue(check.systems.single().contains("中文题干对英文考点，按语义判断"))
    }

    @Test
    fun serverPrepareKeepsBodyPageWithFigureSubpanelsAndQuestionsWhenNotFollowingExercises() {
        val figureBodyPage = """
            2.4 Experimental Evidence on Usage
            Figure 2.5 Usage shifts across categories
            (a) Daytime usage increased sharply. (b) Nighttime usage rose slightly. (c) Peak load stayed flat.
            Why did daytime usage respond more strongly than peak demand?
            Randomized lottery assignment reveals substantial price sensitivity across households.
        """.trimIndent()
        val blocks = listOf(
            CourseMaterialTextBlock("b44", "tb", "Book", "CORE_TEXTBOOK", 1, 44, 0, figureBodyPage),
            CourseMaterialTextBlock("b45", "tb", "Book", "CORE_TEXTBOOK", 1, 45, 0,
                "Second-year follow-up confirms higher outpatient visits without significant changes in biomarkers."),
            CourseMaterialTextBlock("b54", "tb", "Book", "CORE_TEXTBOOK", 1, 54, 0,
                "2.6 Exercises\nDetermine whether each of the following statements is true, false, or unclear.\n1. False claim."),
            CourseMaterialTextBlock("b55", "tb", "Book", "CORE_TEXTBOOK", 1, 55, 0,
                "2. Suppose fees fall by half. (a) Compute volume. (b) Derive surplus. (c) Compare outcomes?"),
        )
        val (kept, reason) = ExamPointDrillGate.prepare(blocks)
        assertNull(reason)
        assertEquals(listOf(44, 45), kept.map { it.page })
    }

    @Test
    fun chineseOutputLanguagePromptsChineseAndRepairsStrayEnglishStems() = runBlocking {
        val bodyQuote = "Participants showed higher outpatient visits after coverage expansion."
        val blocks = buildJsonArray { add(block("tb", "CORE_TEXTBOOK", bodyQuote, "Synthetic Textbook", page = 45)) }
        val gen = script(haiku) { call ->
            if (call == 1) {
                buildJsonObject {
                    put("choices", buildJsonArray {
                        add(choiceObj("c1", "What happened to outpatient visits after coverage expanded?", "A", "Outpatient visits rose.", bodyQuote))
                    })
                    put("essay", kotlinx.serialization.json.JsonNull)
                }.toString()
            } else {
                buildJsonObject {
                    put("choices", buildJsonArray {
                        add(choiceObj("c1", "覆盖范围扩大后，门诊就诊量出现了什么变化？", "A", "门诊就诊量有所上升。", bodyQuote))
                    })
                    put("essay", kotlinx.serialization.json.JsonNull)
                }.toString()
            }
        }
        val check = script(gpt) { votes(listOf("c1" to "A"), quote = bodyQuote) }
        val topicInput = buildJsonObject {
            put("topicId", "point-lang")
            put("topicTitle", "Synthetic Coverage Experiment")
            put("sourcesHash", "src-lang")
            put("examFormat", "只考选择题")
            put("outputLanguage", "zh")
            put("blocks", blocks)
        }
        val body = ExamPointDrillPipeline(gen, check).generate(topicInput)
        assertTrue(gen.systems.first().contains("一律使用简体中文书写"))
        assertEquals(2, gen.prompts.size, "Stray English stem under outputLanguage=zh must trigger repair pass")
        assertTrue(gen.prompts[1].contains("wrong_language"))
        assertEquals(1, body.arr("choices").size)
        assertTrue(body.arr("choices")[0].jsonObject.str("stem").contains("门诊"))
    }

    @Test
    fun truncatedOrMalformedJsonOnFirstOrRepairPassRetriesAutomaticallyAndRecovers() = runBlocking {
        // Case 1: First draft has malformed JSON (broken closing brackets), retry succeeds,
        //         AND checker round-1 returns empty/broken JSON -> checker retries cleanly without polluting agreed/checked!
        val genFirstBroken = script(haiku) { call ->
            if (call == 1) """{"choices":[{"id":"c1","stem":"broken"}}],"essay":null}"""
            else choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C"))
        }
        val checkFirstBroken = script(gpt) { call ->
            if (call == 1) "oops"
            else votes(listOf("c1" to "A", "c2" to "B", "c3" to "C"))
        }
        val recoveredFirst = ExamPointDrillPipeline(genFirstBroken, checkFirstBroken).generate(input(choiceOnly = true))
        assertEquals(3, recoveredFirst.arr("choices").size, "Malformed first draft must retry and recover")
        assertEquals(2, genFirstBroken.prompts.size)
        assertTrue(genFirstBroken.keys[1].startsWith("drill-gen-retry-"))
        assertEquals(3, recoveredFirst.int("checked"), "Broken checker JSON retry must not inflate checked count")
        assertEquals(3, recoveredFirst.int("agreed"))
        assertTrue(checkFirstBroken.keys[1].startsWith("drill-check-retry-"))

        // Case 2: First draft has bad citation -> repair pass returns truncated JSON -> repair retries once and recovers!
        val genRepairBroken = script(haiku) { call ->
            when (call) {
                1 -> choicesJson(listOf("c1" to "A"), quote = "not in the source")
                2 -> """{"choices":[{"id":"c1","stem":"truncated..."""
                else -> choicesJson(listOf("c1" to "A"))
            }
        }
        val checkOk = script(gpt) { votes(listOf("c1" to "A")) }
        val recoveredRepair = ExamPointDrillPipeline(genRepairBroken, checkOk).generate(input(choiceOnly = true))
        assertEquals(1, recoveredRepair.arr("choices").size, "Malformed repair draft must retry once and recover")
        assertEquals(3, genRepairBroken.prompts.size)
        assertTrue(genRepairBroken.keys[1].startsWith("drill-repair-"))
        assertTrue(genRepairBroken.keys[2].startsWith("drill-repair-retry-"))
    }

    @Test
    fun sixBookCombinedCourseFansOutPerBookAndCoversAllSixWithUniqueIds() = runBlocking {
        val books = listOf(
            "723dec671a4da7bcd6f665c1504253f2d6f3ce162de9e80949f868c16cdb770e" to ("Biology" to "Cellular respiration converts glucose into adenosine triphosphate inside mitochondria."),
            "e4e91aa48b4e95ccdbac33ae938dae7e890bc0e123796635052bcafe53301671" to ("College Physics" to "Mechanical work equals the product of force along displacement and distance moved."),
            "c4fa1cf65f2d0c34cc46679cc3f5d7b988d3db89e53f6cf5d3c3bf5a1e628b10" to ("Sociology 2e" to "Socialization teaches individuals the shared norms and values of their society."),
            "7e9784728fa0bd41d1a4265babccd148b43a6ebad5c97ee3f3b1b3e42b178605" to ("Psychology" to "Classical conditioning pairs a neutral stimulus repeatedly with an unconditioned stimulus."),
            "6c8dc9a3942833cc9e9bff8937a025fd0184c3cf10ee7780270a3634e1ed175d" to ("Introductory Statistics" to "Standard deviation measures how far individual observations deviate from the sample mean."),
            "fb4dc24f2623ceea612ef040066f3d3d36f94be8959558dc864fb7c897b442d6" to ("Economics 2e" to "Opportunity cost measures the value of the next best alternative forgone in a choice."),
        )
        val blocks = buildJsonArray {
            for ((bookId, meta) in books) {
                val (title, sentence) = meta
                add(block(bookId, "CORE_TEXTBOOK", "$sentence Additional detailed explanation for $title.", title, page = 20))
                add(block(bookId, "CORE_TEXTBOOK", "Follow-up application context for $title concepts on the second page.", title, page = 21))
            }
        }
        val quoteByBook = books.associate { (id, meta) -> id to meta.second }
        val gen = object : BatchAiTransport {
            val keys = java.util.Collections.synchronizedList(mutableListOf<String>())
            override suspend fun generateSection(
                systemPrompt: String,
                userPrompt: String,
                task: String,
                batchKey: String,
                maxTokens: Int,
            ): BatchTransportReply {
                keys += batchKey
                assertTrue((systemPrompt + userPrompt).toByteArray().size + 4096 < 90_000)
                val materials = Json.parseToJsonElement(userPrompt).jsonObject.arr("materials")
                val bookIds = materials.map { it.jsonObject.str("bookId") }.distinct()
                assertEquals(1, bookIds.size, "Multi-book fan-out must isolate one textbook per call")
                val bid = bookIds.single()
                val q = quoteByBook.getValue(bid)
                val out = choicesJson(
                    listOf("c1" to "A", "c2" to "B"),
                    quote = q,
                    bookId = bid,
                    stem = "针对该教材核心机制，以下哪项理解正确（${bid.take(6)}）？",
                    page = 20,
                )
                return BatchTransportReply(out, CompanionRouteChannel.HAIKU_BATCH, haiku, 1, 1, 0, 1, 1)
            }
        }
        val check = object : BatchAiTransport {
            override suspend fun generateSection(
                systemPrompt: String,
                userPrompt: String,
                task: String,
                batchKey: String,
                maxTokens: Int,
            ): BatchTransportReply {
                val materials = Json.parseToJsonElement(userPrompt).jsonObject.arr("materials")
                val bid = materials.first().jsonObject.str("bookId")
                val q = quoteByBook.getValue(bid)
                val out = votes(listOf("c1" to "A", "c2" to "B"), bookId = bid, quote = q, page = 20)
                return BatchTransportReply(out, CompanionRouteChannel.HAIKU_BATCH, gpt, 1, 1, 0, 1, 1)
            }
        }
        val req = buildJsonObject {
            put("topicId", "point-combined-6")
            put("topicTitle", "六本 OpenStax 教材合课综合考点")
            put("examFormat", "只考选择题")
            put("blocks", blocks)
        }
        val body = ExamPointDrillPipeline(gen, check).generate(req)
        val choices = body.arr("choices")
        assertEquals(12, choices.size, "Expected 2 choices per book across 6 books")
        assertEquals(0, body.int("missingChoices"))
        assertNull((body["emptyReason"] as? JsonPrimitive)?.contentOrNull)
        val ids = choices.map { it.jsonObject.str("id") }
        assertEquals(ids.distinct().size, ids.size, "Merged choices must have unique ids")
        val representedBooks = choices.map {
            (it.jsonObject["options"] as JsonArray).first().jsonObject.obj("citation").str("bookId")
        }.toSet()
        assertEquals(books.map { it.first }.toSet(), representedBooks, "Every textbook must be represented in merged choices")
        val coverage = body.arr("bookCoverage")
        assertEquals(6, coverage.size)
        assertTrue(coverage.all { it.jsonObject.str("status") == "ok" && it.jsonObject.int("choices") == 2 })
        assertTrue(body["missingBooks"] == null || body.arr("missingBooks").isEmpty())
        assertEquals(6, gen.keys.distinct().size, "Each textbook slice must use a distinct batchKey")
    }

    @Test
    fun multiBookCombinedCourseReportsPartialMissingAndFilteredBooksExplicitly() = runBlocking {
        val okBooks = listOf(
            "book-bio" to ("Biology" to "Enzymes accelerate biochemical reactions by lowering activation energy barriers."),
            "book-phy" to ("Physics" to "Net force equals mass multiplied by acceleration in an inertial frame."),
            "book-eco" to ("Economics" to "Marginal benefit declines as additional units of a good are consumed."),
        )
        val blocks = buildJsonArray {
            for ((id, meta) in okBooks) add(block(id, "CORE_TEXTBOOK", meta.second, meta.first, page = 12))
            add(block("book-toc", "CORE_TEXTBOOK", "Contents\n1.1 Overview 3\n2.1 Theory 19\n3.1 Cases 45\n4.1 Review 78", "TOC Book", page = 2))
            add(block("book-empty", "CORE_TEXTBOOK", "Sociological imagination links personal biography with broader historical forces.", "Sociology", page = 15))
            add(block("book-fail", "CORE_TEXTBOOK", "Confidence intervals provide a range of plausible values for a population parameter.", "Statistics", page = 18))
        }
        val quoteByBook = okBooks.associate { (id, meta) -> id to meta.second }
        val gen = object : BatchAiTransport {
            override suspend fun generateSection(
                systemPrompt: String,
                userPrompt: String,
                task: String,
                batchKey: String,
                maxTokens: Int,
            ): BatchTransportReply {
                val bid = Json.parseToJsonElement(userPrompt).jsonObject.arr("materials").first().jsonObject.str("bookId")
                return when (bid) {
                    "book-empty" -> BatchTransportReply("""{"choices":[],"essay":null}""", CompanionRouteChannel.HAIKU_BATCH, haiku, 1, 1, 0, 1, 1)
                    "book-fail" -> throw MockError(io.ktor.http.HttpStatusCode.ServiceUnavailable, "上游分片超时")
                    else -> BatchTransportReply(
                        choicesJson(listOf("c1" to "A"), quote = quoteByBook.getValue(bid), bookId = bid, page = 12),
                        CompanionRouteChannel.HAIKU_BATCH, haiku, 1, 1, 0, 1, 1,
                    )
                }
            }
        }
        val check = object : BatchAiTransport {
            override suspend fun generateSection(
                systemPrompt: String,
                userPrompt: String,
                task: String,
                batchKey: String,
                maxTokens: Int,
            ): BatchTransportReply {
                val bid = Json.parseToJsonElement(userPrompt).jsonObject.arr("materials").first().jsonObject.str("bookId")
                return BatchTransportReply(
                    votes(listOf("c1" to "A"), bookId = bid, quote = quoteByBook.getValue(bid), page = 12),
                    CompanionRouteChannel.HAIKU_BATCH, gpt, 1, 1, 0, 1, 1,
                )
            }
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(3, body.arr("choices").size, "Successful books must still return valid choices")
        val coverageByBook = body.arr("bookCoverage").associate { it.jsonObject.str("bookId") to it.jsonObject }
        assertEquals(6, coverageByBook.size)
        assertEquals("ok", coverageByBook.getValue("book-bio").str("status"))
        assertEquals("ok", coverageByBook.getValue("book-phy").str("status"))
        assertEquals("ok", coverageByBook.getValue("book-eco").str("status"))
        assertEquals("filtered", coverageByBook.getValue("book-toc").str("status"))
        assertEquals("empty", coverageByBook.getValue("book-empty").str("status"))
        assertEquals("failed", coverageByBook.getValue("book-fail").str("status"))
        val missingByBook = body.arr("missingBooks").associate { it.jsonObject.str("bookId") to it.jsonObject }
        assertEquals(setOf("book-toc", "book-empty", "book-fail"), missingByBook.keys)
        assertTrue(missingByBook.getValue("book-toc").str("reason").contains("目录"))
        assertTrue(missingByBook.getValue("book-fail").str("reason").contains("超时"))
    }

    @Test
    fun multiBookAllFailedPropagatesErrorAndFreeGrant429NeverSwallowed() = runBlocking {
        val twoBooks = buildJsonArray {
            add(block("b1", "CORE_TEXTBOOK", textbook, "Book 1", page = 10))
            add(block("b2", "CORE_TEXTBOOK", "Demand curves slope downward when income effects are normal.", "Book 2", page = 11))
        }
        val allFailGen = object : BatchAiTransport {
            override suspend fun generateSection(
                systemPrompt: String, userPrompt: String, task: String, batchKey: String, maxTokens: Int,
            ): BatchTransportReply = throw MockError(io.ktor.http.HttpStatusCode.ServiceUnavailable, "全部下游不可用")
        }
        var caughtAllFail: MockError? = null
        try {
            ExamPointDrillPipeline(allFailGen, script(gpt) { error("unused") }).generate(input(choiceOnly = true, blocks = twoBooks))
        } catch (e: MockError) {
            caughtAllFail = e
        }
        assertEquals(io.ktor.http.HttpStatusCode.ServiceUnavailable, caughtAllFail?.status)

        val partial429Gen = object : BatchAiTransport {
            override suspend fun generateSection(
                systemPrompt: String, userPrompt: String, task: String, batchKey: String, maxTokens: Int,
            ): BatchTransportReply {
                val bid = Json.parseToJsonElement(userPrompt).jsonObject.arr("materials").first().jsonObject.str("bookId")
                if (bid == "b2") throw MockError(io.ktor.http.HttpStatusCode.TooManyRequests, "这个月的免费额度用完了")
                return BatchTransportReply(choicesJson(listOf("c1" to "A"), bookId = "b1", page = 10), CompanionRouteChannel.HAIKU_BATCH, haiku, 1, 1, 0, 1, 1)
            }
        }
        var caught429: MockError? = null
        try {
            ExamPointDrillPipeline(partial429Gen, script(gpt) { votes(listOf("c1" to "A"), bookId = "b1", page = 10) }).generate(input(choiceOnly = true, blocks = twoBooks))
        } catch (e: MockError) {
            caught429 = e
        }
        assertEquals(io.ktor.http.HttpStatusCode.TooManyRequests, caught429?.status)
    }

    @Test
    fun sha256BookIdTypoIsSalvagedAndRecheckBrokenJsonRetriesOnce() = runBlocking {
        val realSha = "fb4dc24f2623ceea612ef040066f3d3d36f94be8959558dc864fb7c897b442d6"
        val typoSha = "fb4dc24f2623ceea612ef040066f3d3d36f94be8959558dc864fb7c897b442d7"
        val blocks = buildJsonArray { add(block(realSha, "CORE_TEXTBOOK", textbook, "Economics 2e", page = 38)) }
        val gen = script(haiku) { choicesJson(listOf("c1" to "A"), bookId = typoSha, page = 38) }
        val check = script(gpt) { call ->
            when (call) {
                1 -> votes(listOf("c1" to "B"), bookId = realSha, page = 38)
                2 -> """{"answers":[{"id":"c1", broken"""
                else -> votes(listOf("c1" to "A"), bookId = realSha, page = 38)
            }
        }
        val body = ExamPointDrillPipeline(gen, check).generate(input(choiceOnly = true, blocks = blocks))
        assertEquals(1, body.arr("choices").size)
        assertEquals(realSha, option(body, 0, 0).obj("citation").str("bookId"))
        assertEquals(3, check.prompts.size)
        assertTrue(check.keys[2].startsWith("drill-recheck-retry-"))
    }

    private fun choiceObj(
        id: String,
        stem: String,
        correct: String,
        correctText: String,
        quote: String,
        distractorQuote: String = quote,
    ) = buildJsonObject {
        put("id", id)
        put("stem", stem)
        put("options", buildJsonArray {
            for (letter in listOf("A", "B", "C", "D")) {
                val isCorrect = letter == correct
                add(buildJsonObject {
                    put("letter", letter)
                    put("text", if (isCorrect) correctText else "Distractor $letter for $id")
                    put("correct", isCorrect)
                    put("reason", if (isCorrect) "Supported directly by textbook." else "Contradicted by textbook evidence.")
                    put("citation", cite("tb", if (isCorrect) quote else distractorQuote))
                })
            }
        })
    }

    private val haiku = ExamPointDrillLimits.GENERATOR_MODEL
    private val gpt = ExamPointDrillLimits.CHECKER_MODEL

    private fun input(choiceOnly: Boolean, blocks: JsonArray? = null) = buildJsonObject {
        put("topicId", "point-1")
        put("topicTitle", "supply")
        put("sourcesHash", "src-1")
        put("examFormat", if (choiceOnly) "只考选择题" else "")
        put("examTechniques", buildJsonArray {
            if (!choiceOnly) add(JsonPrimitive("EXPLANATION"))
        })
        put("blocks", blocks ?: buildJsonArray { add(block("tb", "CORE_TEXTBOOK", textbook, "Textbook")) })
    }

    private fun block(bookId: String, role: String, text: String, title: String, page: Int = 1) = buildJsonObject {
        put("bookId", bookId)
        put("bookTitle", title)
        put("role", role)
        put("page", page)
        put("text", text)
    }

    private fun cite(bookId: String, quote: String, page: Int = 1) = buildJsonObject {
        put("bookId", bookId)
        put("page", page)
        put("quote", quote)
    }

    private fun choicesJson(
        keys: List<Pair<String, String>>,
        quote: String = this.quote,
        bookId: String = "tb",
        stem: String = "Why does a lower input cost move the supply curve?",
        page: Int = 1,
    ) = buildJsonObject {
        put("choices", buildJsonArray {
            for ((id, correct) in keys) {
                add(buildJsonObject {
                    put("id", id)
                    put("stem", "$stem $id")
                    put("options", buildJsonArray {
                        for (letter in listOf("A", "B", "C", "D")) {
                            add(buildJsonObject {
                                put("letter", letter)
                                put("text", "option $letter for $id")
                                put("correct", letter == correct)
                                put("reason", "REASON_SENTINEL $letter")
                                put("citation", cite(bookId, quote, page))
                            })
                        }
                    })
                })
            }
        })
        put("essay", kotlinx.serialization.json.JsonNull)
    }.toString()

    private fun draftWithEssay(): String {
        val choices = Json.parseToJsonElement(choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C"))).jsonObject
        return buildJsonObject {
            put("choices", choices["choices"]!!)
            put("essay", buildJsonObject {
                put("thesis", "Cheaper inputs change the amount offered.")
                put("paragraphs", buildJsonArray {
                    add(buildJsonObject {
                        put("claim", "Firms offer more when an input gets cheaper.")
                        put("citation", cite("tb", quote))
                    })
                    add(buildJsonObject {
                        put("claim", "Buyers still want less at a higher price.")
                        put("citation", cite("tb", quote))
                    })
                })
            })
        }.toString()
    }

    @Test
    fun retryAttemptChangesBatchKeyWithoutAffectingDefaultKey() = runBlocking {
        val gen = script(haiku) { choicesJson(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val check = script(gpt) { votes(listOf("c1" to "A", "c2" to "B", "c3" to "C")) }
        val pipeline = ExamPointDrillPipeline(gen, check)
        val base = input(choiceOnly = true)

        pipeline.generate(base)
        pipeline.generate(kotlinx.serialization.json.JsonObject(base + ("retryAttempt" to JsonPrimitive(0))))
        pipeline.generate(kotlinx.serialization.json.JsonObject(base + ("retryAttempt" to JsonPrimitive(1))))
        pipeline.generate(kotlinx.serialization.json.JsonObject(base + ("retryAttempt" to JsonPrimitive(2))))

        assertEquals(4, gen.keys.size)
        assertEquals(gen.keys[0], gen.keys[1], "retryAttempt=0 must preserve the exact default batch key")
        assertTrue(gen.keys[2].contains("-r1-"), "retryAttempt=1 must suffix batch key: ${gen.keys[2]}")
        assertTrue(gen.keys[3].contains("-r2-"), "retryAttempt=2 must suffix batch key: ${gen.keys[3]}")
        assertFalse(gen.keys[0] == gen.keys[2])
        assertFalse(gen.keys[2] == gen.keys[3])
    }

    private fun votes(
        letters: List<Pair<String, String>>,
        bookId: String = "tb",
        essaySupported: List<Boolean>? = null,
        quote: String = this.quote,
        page: Int = 1,
    ) = buildJsonObject {
        put("answers", buildJsonArray {
            for ((id, letter) in letters) {
                add(buildJsonObject {
                    put("id", id)
                    put("letter", letter)
                    put("support", cite(bookId, quote, page))
                })
            }
        })
        put("essay", buildJsonArray {
            essaySupported.orEmpty().forEach { ok ->
                add(buildJsonObject {
                    put("supported", ok)
                    if (ok) put("support", cite(bookId, quote))
                })
            }
        })
    }.toString()

    private fun script(model: String, body: (call: Int) -> String) = object : BatchAiTransport {
        val systems = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        val tasks = mutableListOf<String>()
        val keys = mutableListOf<String>()
        override suspend fun generateSection(
            systemPrompt: String,
            userPrompt: String,
            task: String,
            batchKey: String,
            maxTokens: Int,
        ): BatchTransportReply {
            systems += systemPrompt
            prompts += userPrompt
            tasks += task
            keys += batchKey
            return BatchTransportReply(
                text = body(prompts.size),
                routeChannel = CompanionRouteChannel.HAIKU_BATCH,
                model = model,
                inputTokens = 1,
                outputTokens = 1,
                cachedTokens = 0,
                ttftMs = 1,
                elapsedMs = 1,
            )
        }
    }

    private fun option(body: kotlinx.serialization.json.JsonObject, choice: Int, index: Int): kotlinx.serialization.json.JsonObject {
        val choices = body["choices"] as JsonArray
        val options = choices[choice].jsonObject["options"] as JsonArray
        return options[index].jsonObject
    }

    private fun kotlinx.serialization.json.JsonObject.str(key: String) =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun kotlinx.serialization.json.JsonObject.int(key: String) =
        (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    private fun kotlinx.serialization.json.JsonObject.bool(key: String) =
        (this[key] as? JsonPrimitive)?.contentOrNull == "true"

    private fun kotlinx.serialization.json.JsonObject.arr(key: String) =
        this[key] as? JsonArray ?: JsonArray(emptyList())

    private fun kotlinx.serialization.json.JsonObject.obj(key: String) =
        this[key]?.jsonObject ?: buildJsonObject {}
}
