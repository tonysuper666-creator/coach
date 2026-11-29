package com.coach.desktop.books

import com.coach.domain.grade.ChapterOpenGate
import com.coach.domain.grade.ChapterOpenHistory
import com.coach.domain.grade.ChapterOpenJudgement
import java.text.BreakIterator
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class ChapterOpenPoint(
    val id: String,
    val claim: String,
    val blockId: String,
    val page: Int,
    val quoteAnchor: String,
    val startUtf16: Int,
    val endUtf16: Int,
)

// The grader may cite a different part of the sentence than the generation-time prefix.
internal fun ChapterOpenPoint.rereadAnchor(
    judgement: ChapterOpenJudgement,
    pageText: (Int) -> String?,
): BookCompanionAnchor? {
    val graded = judgement.evidenceQuote.isNotBlank()
    val target = if (graded) judgement.evidencePage else page
    val text = pageText(target) ?: return null
    val quote = if (graded) judgement.evidenceQuote else quoteAnchor
    if (quote.isBlank()) return null
    val sentences = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(text) }
    fun sentenceAt(start: Int, length: Int): IntRange {
        var left = sentences.preceding(start + 1)
        var right = sentences.following(start + length - 1)
        while (left < start && text[left].isWhitespace()) left++
        while (right > start + length && text[right - 1].isWhitespace()) right--
        return left until right
    }
    val original = if (target == page && text.startsWith(quoteAnchor, startUtf16) && quoteAnchor.isNotEmpty()) {
        sentenceAt(startUtf16, quoteAnchor.length)
    } else null
    val range = if (original != null && quote in text.substring(original)) {
        original
    } else {
        val at = text.indexOf(quote)
        if (at < 0 || text.indexOf(quote, at + 1) >= 0) return null
        sentenceAt(at, quote.length)
    }
    return BookCompanionAnchor(
        pdfPage = target,
        blockId = if (original == range) blockId else "",
        startUtf16 = range.first,
        endUtf16 = range.last + 1,
        quoteAnchor = text.substring(range),
    )
}

internal data class ChapterOpenQuestion(
    val stem: String,
    val points: List<ChapterOpenPoint>,
) {
    fun displayStem(language: ExplainLanguage): String =
        if (language == ExplainLanguage.ZH && stem.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
            "请用自己的话说说，这一章讲了哪些要点？这些要点之间有什么联系？"
        } else stem
}

internal data class ChapterOpenAttempt(
    val n: Int,
    val answer: String,
    val items: List<ChapterOpenJudgement>,
)

internal enum class ChapterQuestionStatus(val label: String) {
    UNANSWERED("未作答"), NEEDS_READING("待补读"), COMPLETE("已完成")
}

internal fun ChapterOpenQuestion.remainingPoints(attempts: List<ChapterOpenAttempt>): List<ChapterOpenPoint> {
    // A retry grades only the submitted subset. Retain the latest verdict for every other point.
    val latest = attempts.flatMap { it.items }.associateBy { it.id }
    return points.filter { latest[it.id]?.verdict != "FULL" }
}

internal fun ChapterPracticeDraft.questionStatus(): ChapterQuestionStatus? {
    val question = ChapterOpenJson.decodeQuestion(openQuestionJson) ?: return null
    val attempts = ChapterOpenJson.decodeAttempts(openAttemptsJson)
    return when {
        attempts.isEmpty() -> ChapterQuestionStatus.UNANSWERED
        question.remainingPoints(attempts).isEmpty() -> ChapterQuestionStatus.COMPLETE
        else -> ChapterQuestionStatus.NEEDS_READING
    }
}

internal object ChapterOpenJson {
    private val parser = Json { ignoreUnknownKeys = true }

    private fun JsonObject.s(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    fun decodeQuestion(raw: String): ChapterOpenQuestion? {
        if (raw.isBlank()) return null
        val obj = runCatching { parser.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val stem = obj.s("stem")
        val points = (obj["points"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.s("id")
            val claim = o.s("claim")
            val anchor = o.s("quoteAnchor")
            val start = (o["startUtf16"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val end = (o["endUtf16"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            if (id.isBlank() || claim.isBlank() || anchor.isBlank() || end <= start) return@mapNotNull null
            ChapterOpenPoint(
                id = id,
                claim = claim,
                blockId = o.s("blockId"),
                page = (o["page"] as? JsonPrimitive)?.intOrNull ?: 0,
                quoteAnchor = anchor,
                startUtf16 = start,
                endUtf16 = end,
            )
        }
        if (stem.isBlank() || points.size !in ChapterOpenGate.MIN_POINTS..ChapterOpenGate.MAX_POINTS) return null
        return ChapterOpenQuestion(stem, points)
    }

    // Earlier saved questions have block-relative offsets. Verify against the actual page
    // before using a range, including pages whose extracted line endings are CRLF.
    fun ChapterOpenQuestion.withPageOffsets(blocks: List<SourceBlock>, pageText: (Int) -> String?): ChapterOpenQuestion =
        copy(points = points.map { point ->
            val page = pageText(point.page) ?: return@map point
            val block = blocks.firstOrNull { it.id == point.blockId && it.page == point.page } ?: return@map point
            if (point.startUtf16 >= block.start && point.endUtf16 - point.startUtf16 == point.quoteAnchor.length &&
                page.startsWith(point.quoteAnchor, point.startUtf16)
            ) return@map point
            val local = block.text.indexOf(point.quoteAnchor)
            if (local < 0 || block.start !in page.indices) return@map point
            val offset = block.start + local
            val range = if (page.startsWith(point.quoteAnchor, offset)) {
                offset until offset + point.quoteAnchor.length
            } else {
                val pattern = point.quoteAnchor.split(Regex("""\s+""")).joinToString("""\s+""") { Regex.escape(it) }
                val found = Regex(pattern).find(page, block.start) ?: return@map point
                if (found.range.first > block.end + block.text.count { it == '\n' }) return@map point
                found.range
            }
            point.copy(startUtf16 = range.first, endUtf16 = range.last + 1, quoteAnchor = page.substring(range))
        })

    fun encodeQuestion(question: ChapterOpenQuestion): String = buildJsonObject {
        put("stem", question.stem)
        put("points", buildJsonArray {
            question.points.forEach { point ->
                add(buildJsonObject {
                    put("id", point.id)
                    put("claim", point.claim)
                    put("blockId", point.blockId)
                    put("page", point.page)
                    put("quoteAnchor", point.quoteAnchor)
                    put("startUtf16", point.startUtf16)
                    put("endUtf16", point.endUtf16)
                })
            }
        })
    }.toString()

    fun decodeAttempts(raw: String): List<ChapterOpenAttempt> {
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { parser.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val items = (o["items"] as? JsonArray).orEmpty().mapNotNull { itemEl ->
                val item = itemEl as? JsonObject ?: return@mapNotNull null
                val id = item.s("id")
                if (id.isBlank()) return@mapNotNull null
                ChapterOpenJudgement(
                    id = id,
                    verdict = item.s("verdict").ifBlank { "ZERO" },
                    reason = item.s("reason"),
                    missCause = item.s("missCause"),
                    evidencePage = (item["evidencePage"] as? JsonPrimitive)?.intOrNull ?: 0,
                    evidenceQuote = item.s("evidenceQuote"),
                )
            }
            ChapterOpenAttempt(
                n = (o["n"] as? JsonPrimitive)?.intOrNull ?: 0,
                answer = o.s("answer"),
                items = items,
            )
        }
    }

    fun encodeAttempts(attempts: List<ChapterOpenAttempt>): String = buildJsonArray {
        attempts.forEach { attempt ->
            add(buildJsonObject {
                put("n", attempt.n)
                put("answer", attempt.answer)
                put("items", buildJsonArray {
                    attempt.items.forEach { item ->
                        add(buildJsonObject {
                            put("id", item.id)
                            put("verdict", item.verdict)
                            put("reason", item.reason)
                            put("missCause", item.missCause)
                            if (item.evidenceQuote.isNotBlank()) {
                                put("evidencePage", item.evidencePage)
                                put("evidenceQuote", item.evidenceQuote)
                            }
                        })
                    }
                })
            })
        }
    }.toString()

    fun historyOf(attempts: List<ChapterOpenAttempt>): ChapterOpenHistory =
        attempts.fold(ChapterOpenHistory()) { history, attempt -> history.add(attempt.items) }

    fun buildGenerateRequest(
        bookId: String,
        chapterId: String,
        blocks: List<SourceBlock>,
        language: ExplainLanguage = ExplainLanguage.BILINGUAL,
        pageText: (Int) -> String?,
    ): JsonObject {
        val prose = blocks.filter { !it.heading && it.text.isNotBlank() }
        val count = minOf(12, prose.size)
        val chosen = if (count == prose.size) prose else List(count) { index ->
            prose[(index.toLong() * prose.lastIndex / (count - 1)).toInt()]
        }
        val limit = minOf(900, 8_000 / count.coerceAtLeast(1))
        return buildJsonObject {
            put("bookId", bookId)
            put("chapterId", chapterId)
            put("explainLang", language.name)
            put("blocks", buildJsonArray {
                chosen.forEach { block ->
                    val page = pageText(block.page) ?: return@forEach
                    val end = minOf(block.end, page.length)
                    if (block.start !in 0 until end) return@forEach
                    val excerpt = page.substring(block.start, block.start + minOf(limit, end - block.start))
                        .dropLastWhile { it.isHighSurrogate() }
                    add(buildJsonObject {
                        put("id", block.id)
                        put("page", block.page)
                        put("startUtf16", block.start)
                        put("text", excerpt)
                    })
                }
            })
        }
    }

    fun buildGradeRequest(
        bookId: String,
        chapterId: String,
        question: ChapterOpenQuestion,
        answer: String,
        retryIds: List<String>,
        pageText: (Int) -> String?,
    ): JsonObject {
        val wanted = retryIds.toSet()
        val points = if (wanted.isEmpty()) question.points else question.points.filter { it.id in wanted }
        val sentences = points.associateWith { point ->
            val page = pageText(point.page).orEmpty()
            ChapterOpenGate.sentenceAround(page, point.quoteAnchor, point.startUtf16)
        }
        return buildJsonObject {
            put("mode", "CHAPTER_OPEN")
            put("bookId", bookId)
            put("chapterId", chapterId)
            put("questionId", chapterId)
            put("questionStem", question.stem)
            put("studentAnswer", answer)
            put("generateVariant", false)
            if (wanted.isNotEmpty()) {
                put("retryPointIds", buildJsonArray { wanted.forEach { add(JsonPrimitive(it)) } })
            }
            put("rubricCriteria", buildJsonArray {
                points.forEach { point ->
                    val sentence = sentences.getValue(point)
                    add(buildJsonObject {
                        put("cid", point.id)
                        put("slotLabel", point.claim)
                        put("maxMarks", 1)
                        put("pdfPage", point.page)
                        put("quoteAnchor", point.quoteAnchor)
                        if (sentence.isNotBlank()) put("sourceExcerpt", sentence)
                    })
                }
            })
            put("sourcePages", buildJsonArray {
                sentences.forEach { (point, sentence) ->
                    if (sentence.isNotBlank()) add(buildJsonObject {
                        put("pdfPage", point.page)
                        put("text", sentence)
                        put("authorityRank", 1)
                    })
                }
            })
        }
    }

    fun judgementsFrom(response: PracticeGradeDiagnoseResponse): List<ChapterOpenJudgement> =
        response.rubricItems.map { item ->
            val verified = item.anchorVerified && item.pdfPage > 0 && item.quoteAnchor.isNotBlank()
            ChapterOpenJudgement(
                id = item.cid,
                verdict = item.verdict.ifBlank { "ZERO" },
                reason = item.feedbackNoteZh,
                missCause = item.missCause,
                evidencePage = if (verified) item.pdfPage else 0,
                evidenceQuote = if (verified) item.quoteAnchor else "",
            )
        }
}
