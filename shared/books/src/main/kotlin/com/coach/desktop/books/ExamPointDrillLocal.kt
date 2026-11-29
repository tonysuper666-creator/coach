package com.coach.desktop.books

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

internal data class TeachingChoiceOption(
    val letter: String,
    val text: String,
    val correct: Boolean,
    val reason: String,
    val citation: CourseCitationRef,
)

internal data class TeachingChoice(
    val id: String,
    val stem: String,
    val options: List<TeachingChoiceOption>,
)

internal data class EssayOutlineParagraph(
    val claim: String,
    val citation: CourseCitationRef,
)

internal data class EssayOutline(
    val thesis: String,
    val paragraphs: List<EssayOutlineParagraph>,
)

internal data class ExamPointMissingBookLocal(
    val bookId: String,
    val bookTitle: String,
    val status: String,
    val reason: String,
)

internal data class ExamPointDrill(
    val choices: List<TeachingChoice>,
    val essay: EssayOutline?,
    val missingChoices: Int,
    val essayMissing: Boolean,
    val discards: Map<String, Int>,
    val checked: Int,
    val agreed: Int,
    val emptyReason: String?,
    val generatorModel: String = "",
    val checkerModel: String = "",
    val generationVersion: Int = 1,
    val missingBooks: List<ExamPointMissingBookLocal> = emptyList(),
    val lastError: String? = null,
    val retryCount: Int = 0,
)

internal enum class ExamPointQuestionState {
    /** 已有通过独立核对的可练题（单选或论述提纲）。 */
    HAS_QUESTIONS,
    /** 从未为该考点生成过题。 */
    NEVER_GENERATED,
    /** 生成后无题通过核对、材料不可出题，或出题调用失败。 */
    DROPPED_OR_FAILED,
    /** 旧数据缺少状态字段或无法判断原因，统一显示「暂无题」。 */
    UNKNOWN_LEGACY,
}

internal data class ExamPointQuestionDisplay(
    val state: ExamPointQuestionState,
    val statusText: String,
    val actionLabel: String?,
    val showReadFirst: Boolean,
    val verifiedChoiceCount: Int,
    val hasVerifiedEssay: Boolean,
)

internal data class ExamPointDrillReport(
    val pointCount: Int,
    val questionsPerPoint: List<Int>,
    val checked: Int,
    val agreed: Int,
    val discards: Map<String, Int>,
    val zeroNotes: List<String>,
    val neverGenerated: Int = 0,
    val droppedByCheck: Int = 0,
) {
    fun summary(): String {
        val rate = "$agreed/$checked"
        val dropped = discards.values.sum()
        val histogram = if (discards.isEmpty()) "无" else discards.entries.joinToString(",") { "${it.key}:${it.value}" }
        val zeros = if (zeroNotes.isEmpty()) "0" else zeroNotes.joinToString("；")
        val counts = if (questionsPerPoint.isEmpty()) "无" else questionsPerPoint.joinToString("/")
        return "考点${pointCount}个，每考点题数$counts，一致$rate，未入库$dropped（$histogram），从未生成$neverGenerated，核对丢掉$droppedByCheck，零题：$zeros"
    }
}

/** Local copy of an admitted drill. Citations are checked again against the pages on this computer. */
internal object ExamPointDrillLocal {
    fun missingBooksSummary(missingBooks: List<ExamPointMissingBookLocal>): String? {
        if (missingBooks.isEmpty()) return null
        val details = missingBooks.joinToString("；") { item ->
            val title = item.bookTitle.ifBlank { item.bookId }
            val reason = item.reason.ifBlank { item.status.ifBlank { "未出题" } }
            "《$title》：$reason"
        }
        return "未出题教材（${missingBooks.size} 本）：$details"
    }

    fun statusLine(drill: ExamPointDrill?): String? {
        drill ?: return null
        val essayPart = when {
            drill.essay != null -> "有论述提纲"
            drill.essayMissing -> "论述提纲未通过核对"
            else -> null
        }
        val missingBookPart = missingBooksSummary(drill.missingBooks)
        if (drill.choices.isEmpty()) {
            val why = drill.emptyReason ?: "这个考点还没有可用的题"
            val gap = if (drill.missingChoices > 0) "$why · 缺 ${drill.missingChoices} 题" else why
            return listOfNotNull(gap, essayPart, missingBookPart).joinToString(" · ")
        }
        val choicePart = if (drill.missingChoices > 0) "缺 ${drill.missingChoices} 题" else "${drill.choices.size} 道单选"
        return listOfNotNull(choicePart, essayPart, missingBookPart).joinToString(" · ")
    }

    fun isCompleted(point: CourseTopicEntry): Boolean {
        val pack = point.pack ?: return false
        val drill = pack.drill ?: return false
        if (!point.packSourcesHash.isNullOrBlank() && pack.generatedFromHash.isNotBlank() &&
            pack.generatedFromHash != point.packSourcesHash
        ) return false
        // A point whose last request failed without any verified questions stays pending for retry/resume.
        if (drill.choices.isEmpty() && drill.essay == null && !drill.lastError.isNullOrBlank()) return false
        // Re-run old zero-choice batches once with the bounded context and format repair.
        if (drill.generationVersion < 2 && drill.choices.isEmpty() && drill.essay == null) return false
        return drill.choices.isNotEmpty() || !drill.emptyReason.isNullOrBlank() || drill.checked > 0 || drill.discards.isNotEmpty()
    }

    fun classifyQuestionState(
        point: CourseTopicEntry,
        transientError: String? = null,
    ): ExamPointQuestionDisplay {
        val drill = point.pack?.drill
        if (drill != null && (drill.choices.isNotEmpty() || drill.essay != null)) {
            val choicePart = when {
                drill.choices.isNotEmpty() && drill.missingChoices > 0 -> "${drill.choices.size} 道单选 · 缺 ${drill.missingChoices} 题"
                drill.choices.isNotEmpty() -> "${drill.choices.size} 道单选"
                drill.missingChoices > 0 -> "缺 ${drill.missingChoices} 道单选"
                else -> null
            }
            val essayPart = when {
                drill.essay != null -> "有论述提纲"
                drill.essayMissing -> "论述提纲未通过核对"
                else -> null
            }
            val missingBookPart = missingBooksSummary(drill.missingBooks)
            val statusText = listOfNotNull(choicePart, essayPart, missingBookPart).joinToString(" · ")
            return ExamPointQuestionDisplay(
                state = ExamPointQuestionState.HAS_QUESTIONS,
                statusText = statusText,
                actionLabel = null,
                showReadFirst = false,
                verifiedChoiceCount = drill.choices.size,
                hasVerifiedEssay = drill.essay != null,
            )
        }
        val errorText = transientError?.trim()?.takeIf { it.isNotEmpty() }
            ?: drill?.lastError?.trim()?.takeIf { it.isNotEmpty() }
        if (errorText != null) {
            val statusText = if (errorText.startsWith("出题失败")) errorText else "出题失败：$errorText"
            return ExamPointQuestionDisplay(
                state = ExamPointQuestionState.DROPPED_OR_FAILED,
                statusText = statusText,
                actionLabel = "重试出题",
                showReadFirst = true,
                verifiedChoiceCount = 0,
                hasVerifiedEssay = false,
            )
        }
        if (drill != null) {
            val attempted = drill.checked > 0 ||
                drill.discards.isNotEmpty() ||
                !drill.emptyReason.isNullOrBlank() ||
                drill.missingBooks.isNotEmpty() ||
                drill.essayMissing
            if (attempted) {
                val reason = drill.emptyReason?.trim()?.takeIf { it.isNotEmpty() }
                val main = when {
                    reason != null && ("核对" in reason || "拒掉" in reason || "丢" in reason) -> reason
                    reason != null && drill.checked > 0 -> "核对未通过：$reason"
                    reason != null -> "出题未通过：$reason"
                    drill.checked > 0 -> "题被核对丢掉，无可用题"
                    drill.discards.isNotEmpty() -> "出题未通过核对，无可用题"
                    drill.missingBooks.isNotEmpty() -> "出题未通过"
                    else -> "出题未通过，无可用题"
                }
                val missingBookPart = missingBooksSummary(drill.missingBooks)
                    ?.takeIf { summary -> reason == null || !reason.contains(drill.missingBooks.first().bookTitle) }
                return ExamPointQuestionDisplay(
                    state = ExamPointQuestionState.DROPPED_OR_FAILED,
                    statusText = listOfNotNull(main, missingBookPart).joinToString(" · "),
                    actionLabel = "重试出题",
                    showReadFirst = true,
                    verifiedChoiceCount = 0,
                    hasVerifiedEssay = false,
                )
            }
            // A drill object exists with zero questions and zero audit metadata: legacy/indeterminate record.
            return ExamPointQuestionDisplay(
                state = ExamPointQuestionState.UNKNOWN_LEGACY,
                statusText = "暂无题",
                actionLabel = "生成题目",
                showReadFirst = true,
                verifiedChoiceCount = 0,
                hasVerifiedEssay = false,
            )
        }
        if (point.hasUnreadableLegacyPack || point.pack?.drillHistoryUnknown == true) {
            return ExamPointQuestionDisplay(
                state = ExamPointQuestionState.UNKNOWN_LEGACY,
                statusText = "暂无题",
                actionLabel = "生成题目",
                showReadFirst = true,
                verifiedChoiceCount = 0,
                hasVerifiedEssay = false,
            )
        }
        return ExamPointQuestionDisplay(
            state = ExamPointQuestionState.NEVER_GENERATED,
            statusText = "还没出题",
            actionLabel = "生成题目",
            showReadFirst = true,
            verifiedChoiceCount = 0,
            hasVerifiedEssay = false,
        )
    }

    /**
     * Merges a newly verified drill with an existing drill so verified questions never decrease.
     */
    fun mergePreservingExistingQuestions(
        incoming: ExamPointDrill,
        existing: ExamPointDrill?,
    ): ExamPointDrill {
        if (existing == null || (existing.choices.isEmpty() && existing.essay == null)) {
            return incoming
        }
        val keepExistingChoices = incoming.choices.size < existing.choices.size
        val keptChoices = if (keepExistingChoices) existing.choices else incoming.choices
        val keptEssay = incoming.essay ?: existing.essay
        val keptEssayMissing = if (keptEssay != null) false else incoming.essayMissing
        val keptMissingChoices = if (keepExistingChoices) {
            (3 - keptChoices.size).coerceAtLeast(0)
        } else {
            incoming.missingChoices
        }
        val hasAnyQuestion = keptChoices.isNotEmpty() || keptEssay != null
        return incoming.copy(
            choices = keptChoices,
            essay = keptEssay,
            missingChoices = keptMissingChoices,
            essayMissing = keptEssayMissing,
            discards = if (keepExistingChoices) existing.discards else incoming.discards,
            checked = if (keepExistingChoices) maxOf(existing.checked, incoming.checked) else incoming.checked,
            agreed = if (keepExistingChoices) maxOf(existing.agreed, incoming.agreed) else incoming.agreed,
            emptyReason = if (hasAnyQuestion) null else incoming.emptyReason,
            lastError = if (hasAnyQuestion) null else incoming.lastError,
            retryCount = maxOf(existing.retryCount, incoming.retryCount),
        )
    }

    fun preserve(next: CourseTopicPack, previous: CourseTopicPack?): CourseTopicPack {
        val mergedDrill = when {
            next.drill != null && previous?.drill != null -> mergePreservingExistingQuestions(next.drill, previous.drill)
            next.drill != null -> next.drill
            else -> previous?.drill
        }
        val preserveUnknown = mergedDrill == null && (next.drillHistoryUnknown || previous?.drillHistoryUnknown == true)
        return next.copy(drill = mergedDrill, drillHistoryUnknown = preserveUnknown)
    }

    fun verify(drill: ExamPointDrill, pagesByBook: Map<String, List<BookPage>>): ExamPointDrill {
        var droppedChoices = 0
        var droppedEssay = 0
        val kept = drill.choices.mapNotNull { choice ->
            val verified = choice.options.map { opt ->
                CourseClientGates.verifySingleCitation(opt.citation, pagesByBook[opt.citation.bookId].orEmpty())
            }
            if (verified.all { it != null }) {
                choice.copy(options = choice.options.zip(verified) { opt, citation -> opt.copy(citation = citation!!) })
            } else {
                droppedChoices += 1
                null
            }
        }
        var essay = drill.essay
        var essayMissing = drill.essayMissing
        if (essay != null) {
            val verified = essay.paragraphs.map { paragraph ->
                CourseClientGates.verifySingleCitation(paragraph.citation, pagesByBook[paragraph.citation.bookId].orEmpty())
            }
            if (verified.all { it != null }) {
                essay = essay.copy(paragraphs = essay.paragraphs.zip(verified) { paragraph, citation ->
                    paragraph.copy(citation = citation!!)
                })
            } else {
                essay = null
                essayMissing = true
                droppedEssay += 1
            }
        }
        val dropped = droppedChoices + droppedEssay
        val discards = if (dropped == 0) {
            drill.discards
        } else {
            drill.discards + ("source_mismatch" to ((drill.discards["source_mismatch"] ?: 0) + dropped))
        }
        val missing = (3 - kept.size).coerceAtLeast(0)
        val emptyReason = when {
            kept.isNotEmpty() -> null
            !drill.emptyReason.isNullOrBlank() -> drill.emptyReason
            droppedChoices > 0 -> "引用对不上原文，这些题没有留下"
            drill.checked > 0 -> "核对全部拒掉"
            else -> "模型没有写出可用的题"
        }
        return drill.copy(
            choices = kept,
            essay = essay,
            missingChoices = missing,
            essayMissing = essayMissing,
            discards = discards,
            emptyReason = emptyReason,
        )
    }

    fun report(points: List<CourseTopicEntry>): ExamPointDrillReport {
        val examPoints = points.filter { it.weekLabel == CourseExamPoints.LABEL }
        val counts = examPoints.map { it.pack?.drill?.choices?.size ?: 0 }
        val drills = examPoints.mapNotNull { it.pack?.drill }
        val discards = linkedMapOf<String, Int>()
        drills.forEach { drill ->
            drill.discards.forEach { (reason, count) -> discards[reason] = (discards[reason] ?: 0) + count }
        }
        var neverGenerated = 0
        var droppedByCheck = 0
        val zeros = examPoints.mapIndexedNotNull { index, point ->
            val drill = point.pack?.drill
            if (drill != null && drill.choices.isNotEmpty()) return@mapIndexedNotNull null
            val attempted = drill != null && (
                drill.checked > 0 || drill.discards.isNotEmpty() || !drill.emptyReason.isNullOrBlank()
            )
            if (attempted) droppedByCheck += 1 else neverGenerated += 1
            val why = drill?.emptyReason?.takeIf { it.isNotBlank() } ?: "还没出题"
            "第${index + 1}个：$why"
        }
        return ExamPointDrillReport(
            pointCount = examPoints.size,
            questionsPerPoint = counts,
            checked = drills.sumOf { it.checked },
            agreed = drills.sumOf { it.agreed },
            discards = discards,
            zeroNotes = zeros,
            neverGenerated = neverGenerated,
            droppedByCheck = droppedByCheck,
        )
    }

    fun encode(drill: ExamPointDrill): JsonObject = buildJsonObject {
        put("generationVersion", drill.generationVersion)
        put("choices", buildJsonArray {
            for (choice in drill.choices) {
                add(buildJsonObject {
                    put("id", choice.id)
                    put("stem", choice.stem)
                    put("options", buildJsonArray {
                        for (opt in choice.options) {
                            add(buildJsonObject {
                                put("letter", opt.letter)
                                put("text", opt.text)
                                put("correct", opt.correct)
                                put("reason", opt.reason)
                                put("citation", citationJson(opt.citation))
                            })
                        }
                    })
                })
            }
        })
        if (drill.essay != null) {
            put("essay", buildJsonObject {
                put("thesis", drill.essay.thesis)
                put("paragraphs", buildJsonArray {
                    for (paragraph in drill.essay.paragraphs) {
                        add(buildJsonObject {
                            put("claim", paragraph.claim)
                            put("citation", citationJson(paragraph.citation))
                        })
                    }
                })
            })
        }
        put("missingChoices", drill.missingChoices)
        put("essayMissing", drill.essayMissing)
        put("discards", buildJsonObject { drill.discards.forEach { (reason, count) -> put(reason, count) } })
        put("checked", drill.checked)
        put("agreed", drill.agreed)
        drill.emptyReason?.let { put("emptyReason", it) }
        put("generatorModel", drill.generatorModel)
        put("checkerModel", drill.checkerModel)
        if (drill.missingBooks.isNotEmpty()) {
            put("missingBooks", buildJsonArray {
                for (item in drill.missingBooks) {
                    add(buildJsonObject {
                        put("bookId", item.bookId)
                        put("bookTitle", item.bookTitle)
                        put("status", item.status)
                        put("reason", item.reason)
                    })
                }
            })
        }
        drill.lastError?.takeIf { it.isNotBlank() }?.let { put("lastError", it) }
        if (drill.retryCount > 0) put("retryCount", drill.retryCount)
    }

    fun decode(body: JsonObject): ExamPointDrill? {
        if (body["choices"] !is JsonArray &&
            body["missingChoices"] == null &&
            body["emptyReason"] == null &&
            body["missingBooks"] !is JsonArray &&
            body["lastError"] == null
        ) return null
        val choices = (body["choices"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val options = (obj["options"] as? JsonArray).orEmpty().mapNotNull { optEl ->
                val opt = optEl as? JsonObject ?: return@mapNotNull null
                val citation = decodeCitation(opt["citation"] as? JsonObject) ?: return@mapNotNull null
                TeachingChoiceOption(
                    letter = opt.str("letter").trim().uppercase(),
                    text = opt.str("text").trim(),
                    correct = (opt["correct"] as? JsonPrimitive)?.contentOrNull == "true",
                    reason = opt.str("reason").trim(),
                    citation = citation,
                )
            }
            if (options.size != 4) return@mapNotNull null
            TeachingChoice(id = obj.str("id"), stem = obj.str("stem").trim(), options = options)
        }
        val essayObj = body["essay"] as? JsonObject
        val paragraphs = (essayObj?.get("paragraphs") as? JsonArray).orEmpty().mapNotNull { el ->
            val row = el as? JsonObject ?: return@mapNotNull null
            val citation = decodeCitation(row["citation"] as? JsonObject) ?: return@mapNotNull null
            EssayOutlineParagraph(claim = row.str("claim").trim(), citation = citation)
        }
        val thesis = essayObj?.str("thesis").orEmpty().trim()
        val essay = if (essayObj != null && thesis.isNotBlank() && paragraphs.size in 2..6 &&
            paragraphs.size == ((essayObj["paragraphs"] as? JsonArray)?.size ?: 0)
        ) {
            EssayOutline(thesis, paragraphs)
        } else {
            null
        }
        val serverMissing = body.int("missingChoices")
        val missing = maxOf(serverMissing, (3 - choices.size).coerceAtLeast(0))
        val essayMissing = body.bool("essayMissing") || (essayObj != null && essay == null)
        val missingBooks = (body["missingBooks"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val bookId = obj.str("bookId").trim()
            val bookTitle = obj.str("bookTitle").trim()
            val status = obj.str("status").trim()
            val reason = obj.str("reason").trim()
            if (bookId.isBlank() && bookTitle.isBlank()) return@mapNotNull null
            ExamPointMissingBookLocal(
                bookId = bookId,
                bookTitle = bookTitle.ifBlank { bookId },
                status = status,
                reason = reason.ifBlank { status.ifBlank { "未产出可用题目" } },
            )
        }
        return ExamPointDrill(
            choices = choices,
            essay = essay,
            missingChoices = missing,
            essayMissing = essayMissing,
            discards = (body["discards"] as? JsonObject)?.entries?.mapNotNull { (key, value) ->
                val count = (value as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                key to count
            }?.toMap().orEmpty(),
            checked = body.int("checked"),
            agreed = body.int("agreed"),
            emptyReason = (body["emptyReason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            generatorModel = body.str("generatorModel"),
            checkerModel = body.str("checkerModel"),
            generationVersion = body.int("generationVersion").coerceAtLeast(1),
            missingBooks = missingBooks,
            lastError = (body["lastError"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            retryCount = body.int("retryCount").coerceAtLeast(0),
        )
    }

    private fun citationJson(citation: CourseCitationRef): JsonObject =
        CourseJson.encodeCitations(listOf(citation)).first().jsonObject

    private fun decodeCitation(raw: JsonObject?): CourseCitationRef? {
        if (raw == null) return null
        return CourseJson.decodeCitations(buildJsonArray { add(raw) }).firstOrNull()
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.contentOrNull == "true"
}
