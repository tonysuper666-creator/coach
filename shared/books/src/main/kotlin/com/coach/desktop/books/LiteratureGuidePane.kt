package com.coach.desktop.books

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.coach.ui.v7.PaperButton
import com.coach.ui.v7.PrimaryButton
import com.coach.ui.v7.V7TextButton
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private class QuizBatchException(
    message: String,
    val retryableBatchFailure: Boolean = false,
    val keepPending: Boolean = false,
) : IllegalStateException(message)

@Composable
internal fun LiteratureGuidePane(
    detail: CourseDetailSnapshot,
    library: TextbookLibrary,
    explainer: BookExplainer,
    onBack: () -> Unit,
    onOpenLiteratureFollow: (() -> Unit)? = null,
    onSource: (GuideExcerpt) -> Unit,
) {
    val materials = detail.materials.filter { LiteraturePassages.supportsMaterialFormat(it.format) }
    val scope = rememberCoroutineScope()
    var selected by remember(detail.courseId) { mutableStateOf(materials.takeIf { it.size in 3..5 }?.map { it.bookId }.orEmpty()) }
    val paperMetas = remember(detail.courseId) { mutableStateMapOf<String, LiteraturePaperMeta>() }
    var questions by remember(detail.courseId) { mutableStateOf("") }
    var guide by remember(detail.courseId) { mutableStateOf<LiteratureGuide?>(null) }
    var failures by remember(detail.courseId) { mutableStateOf<List<GuideItemFailure>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    var activeGuideIds by remember(detail.courseId) { mutableStateOf<List<String>>(emptyList()) }
    var activeGuidePrompts by remember(detail.courseId) { mutableStateOf<List<String>>(emptyList()) }
    var activeGuideMetas by remember(detail.courseId) { mutableStateOf<Map<String, LiteraturePaperMeta>>(emptyMap()) }
    var quiz by remember(detail.courseId) { mutableStateOf<LiteratureQuizSet?>(null) }
    var quizGaps by remember(detail.courseId) { mutableStateOf<List<String>>(emptyList()) }
    var quizNotice by remember(detail.courseId) { mutableStateOf("") }
    var quizBusy by remember { mutableStateOf(false) }
    var quizRetryLabel by remember(detail.courseId) { mutableStateOf("重新生成选择题") }
    var quizJob by remember(detail.courseId) { mutableStateOf<Job?>(null) }
    val enabled = LocalReadingAiExplain.current
    val currentEnabled by rememberUpdatedState(enabled)
    val allowBookExplain = LocalAllowBookExplain.current
    val consent = remember(library) { ExplainConsent(library.directory) }
    var pendingConsentRetry by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingQuizConsentRetry by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(enabled) {
        if (enabled) {
            if (pendingConsentRetry != null) {
                pendingConsentRetry = null
                notice = ""
            }
            if (pendingQuizConsentRetry != null) {
                pendingQuizConsentRetry = null
                quizNotice = ""
            }
        }
    }

    fun isRetryableQuizBatchFailure(response: CourseServerCallResult): Boolean {
        if (response.trouble == ExplainTrouble.Unpaired ||
            response.trouble == ExplainTrouble.Revoked ||
            response.trouble == ExplainTrouble.ConsentRequired ||
            response.trouble == ExplainTrouble.Unreachable
        ) return false
        val err = response.error.orEmpty()
        return "批处理未完成" in err && "提交状态未明" !in err && "额度" !in err
    }

    suspend fun pollModel(submission: JsonObject, ids: List<String>, paired: Any?): JsonObject {
        while (true) {
            check(explainer.identity == paired) { "连接已更换，请重新打开导读。" }
            if (!ids.all(consent::allowed)) throw GuideExplainDisabledException(GUIDE_EXPLAIN_DISABLED)
            val response = explainer.courseTopicPack(submission)
            val result = response.body ?: error(response.error ?: "连接失败，请重试。")
            if ((result["pending"] as? JsonPrimitive)?.booleanOrNull != true) return result
            notice = "批处理正在生成。可以离开，回来后用同一组材料接着查看。"
            delay((result["retryAfterMs"] as? JsonPrimitive)?.longOrNull?.coerceIn(1000, 60000) ?: 60000)
        }
    }

    suspend fun openQuiz(
        ids: List<String>,
        prompts: List<String>,
        metaSnapshot: Map<String, LiteraturePaperMeta>,
        generate: Boolean,
        forceRetry: Boolean = false,
        unlocked: Boolean = false,
    ) {
        quizBusy = true
        quizNotice = ""
        quizGaps = emptyList()
        pendingQuizConsentRetry = null
        var currentKey: String? = null
        var activeRevision = 0
        try {
            val books = withContext(Dispatchers.IO) { ids.map(library::literatureBook) }
            val input = withContext(Dispatchers.Default) { LiteratureInput(books, prompts, metaSnapshot) }
            val key = LiteratureGuideStore.digest(input.request())
            currentKey = key
            val cached = withContext(Dispatchers.IO) {
                library.withCourseDatabase { LiteratureQuizStore.cached(it, detail.courseId, key) }
            }
            if (cached != null) {
                val restored = LiteratureQuiz.restore(cached, books, prompts, key)
                if (restored != null) {
                    quiz = restored
                    return
                }
            }
            val priorJob = withContext(Dispatchers.IO) {
                library.withCourseDatabase { LiteratureQuizStore.jobState(it, detail.courseId, key) }
            }
            val resumePending = !generate && priorJob?.status == LiteratureQuizStore.STATUS_PENDING
            if (!generate && !resumePending) {
                quiz = null
                if (priorJob != null) {
                    quizGaps = priorJob.gaps
                    quizNotice = priorJob.notice
                    quizRetryLabel = "重新生成选择题"
                } else {
                    quizNotice = ""
                    quizRetryLabel = "生成选择题"
                }
                return
            }
            activeRevision = when {
                priorJob?.status == LiteratureQuizStore.STATUS_PENDING -> priorJob.revision
                forceRetry && priorJob != null -> priorJob.revision + 1
                generate && priorJob != null -> priorJob.revision + 1
                else -> 0
            }
            if (!((currentEnabled || unlocked) && ids.all(consent::allowed))) {
                throw GuideExplainDisabledException(QUIZ_EXPLAIN_DISABLED)
            }
            explainer.load()
            val paired = explainer.identity
            val ocr = guideOcrVerifier(library)

            suspend fun persistPending(revision: Int, pendingNotice: String) {
                withContext(Dispatchers.IO) {
                    library.withCourseDatabase {
                        LiteratureQuizStore.saveJobState(
                            db = it,
                            course = detail.courseId,
                            digest = key,
                            status = LiteratureQuizStore.STATUS_PENDING,
                            revision = revision,
                            notice = pendingNotice,
                        )
                    }
                }
            }
            suspend fun poll(submission: JsonObject): JsonObject {
                var sawPending = resumePending
                var transientErrors = 0
                while (true) {
                    check(explainer.identity == paired) { "连接已更换，请重新打开导读。" }
                    if (!ids.all(consent::allowed)) throw GuideExplainDisabledException(QUIZ_EXPLAIN_DISABLED)
                    val response = explainer.literatureQuiz(submission)
                    val result = response.body
                    if (result == null) {
                        if (sawPending && response.trouble == ExplainTrouble.Unreachable && transientErrors < 2) {
                            transientErrors++
                            quizNotice = "连接暂时中断，正在重新查询选择题批处理进度…"
                            delay(3000L * transientErrors)
                            continue
                        }
                        throw QuizBatchException(
                            message = response.error ?: "连接失败，请重试。",
                            retryableBatchFailure = isRetryableQuizBatchFailure(response),
                            keepPending = sawPending && response.trouble == ExplainTrouble.Unreachable,
                        )
                    }
                    transientErrors = 0
                    if ((result["pending"] as? JsonPrimitive)?.booleanOrNull != true) return result
                    sawPending = true
                    quizNotice = "选择题正在批处理。可以离开，回来后接着查看。"
                    delay((result["retryAfterMs"] as? JsonPrimitive)?.longOrNull?.coerceIn(1000, 60000) ?: 60000)
                }
            }

            var autoRetried = false
            lateinit var resolution: QuizResolution
            var calls = 0
            while (true) {
                persistPending(activeRevision, "选择题正在批处理。可以离开，回来后接着查看。")
                quizNotice = when {
                    autoRetried -> "上次选择题批处理中断，正在自动重试一次…"
                    resumePending -> "正在恢复选择题批处理进度…"
                    else -> "正在生成选择题…"
                }
                try {
                    val initial = withContext(Dispatchers.Default) { LiteratureQuiz.request(input, revision = activeRevision) }
                    val firstReply = poll(initial.json)
                    quizNotice = "正在用本地 OCR 核对选择题出处…"
                    val first = withContext(Dispatchers.IO) { LiteratureQuiz.verify(initial.pool, firstReply, ocr) }
                    resolution = LiteratureQuiz.resolve(input, first, null)
                    calls = 1
                    if (resolution.saved == null) {
                        val repair = withContext(Dispatchers.Default) {
                            LiteratureQuiz.repairRequest(input, first, revision = activeRevision)
                        }
                        if (repair != null) {
                            quizNotice = "有的思考题还不足两道，正在补问一次…"
                            val repairReply = poll(repair.json)
                            val second = withContext(Dispatchers.IO) {
                                LiteratureQuiz.verify(repair.pool, repairReply, ocr, repair.slots)
                            }
                            resolution = LiteratureQuiz.resolve(input, first, second)
                            calls = 2
                        }
                    }
                    break
                } catch (e: QuizBatchException) {
                    if (e.retryableBatchFailure && !autoRetried) {
                        autoRetried = true
                        activeRevision += 1
                        continue
                    }
                    throw e
                }
            }

            val saved = resolution.saved
            withContext(Dispatchers.IO) {
                LiteratureQuizDiagnostics.write(
                    library.directory, detail.courseId, key, calls, saved != null, resolution.gaps,
                )
                library.withCourseDatabase { db ->
                    if (saved != null) {
                        LiteratureQuizStore.save(db, detail.courseId, saved)
                    } else {
                        LiteratureQuizStore.saveJobState(
                            db = db,
                            course = detail.courseId,
                            digest = key,
                            status = LiteratureQuizStore.STATUS_INCOMPLETE,
                            revision = activeRevision,
                            notice = "",
                            gaps = resolution.gaps,
                        )
                    }
                }
            }
            quiz = saved
            quizGaps = if (saved == null) resolution.gaps else emptyList()
            quizNotice = ""
            quizRetryLabel = "重新生成选择题"
        } catch (e: CancellationException) {
            throw e
        } catch (e: GuideExplainDisabledException) {
            quiz = null
            quizNotice = e.message ?: QUIZ_EXPLAIN_DISABLED
            pendingQuizConsentRetry = {
                ReadingSettings(library.directory).chooseAiExplain(true)
                ids.forEach(consent::allow)
                ids.firstOrNull()?.let { allowBookExplain?.invoke(it) }
                quizJob?.cancel()
                quizJob = scope.launch {
                    openQuiz(ids, prompts, metaSnapshot, generate = true, forceRetry = forceRetry, unlocked = true)
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: "选择题没有生成。"
            val keepPending = (e as? QuizBatchException)?.keepPending == true
            val keyToSave = currentKey
            if (keyToSave != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        library.withCourseDatabase { db ->
                            LiteratureQuizStore.saveJobState(
                                db = db,
                                course = detail.courseId,
                                digest = keyToSave,
                                status = if (keepPending) LiteratureQuizStore.STATUS_PENDING else LiteratureQuizStore.STATUS_FAILED,
                                revision = activeRevision,
                                notice = msg,
                                gaps = emptyList(),
                            )
                        }
                    }
                }
            }
            quiz = null
            quizNotice = msg
            quizRetryLabel = if (keepPending) "继续获取选择题" else "重新生成选择题"
        } finally {
            quizBusy = false
        }
    }

    fun launchQuiz(
        ids: List<String>,
        prompts: List<String>,
        metaSnapshot: Map<String, LiteraturePaperMeta>,
        generate: Boolean,
        forceRetry: Boolean = false,
        unlocked: Boolean = false,
    ) {
        quizJob?.cancel()
        quizJob = scope.launch {
            openQuiz(ids, prompts, metaSnapshot, generate = generate, forceRetry = forceRetry, unlocked = unlocked)
        }
    }

    suspend fun open(
        ids: List<String>,
        prompts: List<String>,
        metaSnapshot: Map<String, LiteraturePaperMeta>,
        generate: Boolean,
        unlocked: Boolean = false,
    ) {
        pendingConsentRetry = null
        try {
            failures = emptyList()
            val books = withContext(Dispatchers.IO) { ids.map(library::literatureBook) }
            val input = withContext(Dispatchers.Default) { LiteratureInput(books, prompts, metaSnapshot) }
            val key = LiteratureGuideStore.digest(input.request())
            val cached = withContext(Dispatchers.IO) {
                library.withCourseDatabase { LiteratureGuideStore.cached(it, detail.courseId, key) }
            }
            if (cached != null) {
                val restored = LiteratureInput.restoreStored(cached, books, prompts)
                if (restored != null) {
                    guide = restored
                    activeGuideIds = ids
                    activeGuidePrompts = prompts
                    activeGuideMetas = metaSnapshot
                    notice = ""
                    launchQuiz(ids, prompts, metaSnapshot, generate = generate, unlocked = unlocked)
                    return
                }
            }
            if (!generate) return
            if (!((currentEnabled || unlocked) && ids.all(consent::allowed))) {
                throw GuideExplainDisabledException(GUIDE_EXPLAIN_DISABLED)
            }
            explainer.load()
            val paired = explainer.identity
            withContext(Dispatchers.IO) {
                library.withCourseDatabase { LiteratureGuideStore.saveSelection(it, detail.courseId, key, input) }
            }

            val ocr = guideOcrVerifier(library)
            val passes = mutableListOf<GuidePassDiagnostic>()

            val firstReq = input.request()
            notice = "正在生成一页纸…"
            val firstReply = pollModel(firstReq, ids, paired)
            notice = "正在用本地 OCR 独立核对引文…"
            val firstCheck = withContext(Dispatchers.IO) { input.verify(firstReply, ocr) }
            passes += GuidePassDiagnostic(
                pass = 1,
                mode = "initial",
                requestBytes = firstReq.toString().toByteArray().size,
                candidateCount = input.excerpts.size,
                rawReply = firstReply,
                verification = firstCheck,
            )

            var finalCheck = firstCheck
            var completed = firstCheck.toComplete(books, prompts)
            if (completed == null) {
                val repairInput = withContext(Dispatchers.Default) { input.buildRepair(firstCheck, repairPass = 1) }
                val repairReq = repairInput.request()
                notice = "有 ${firstCheck.failures.size} 项未通过核验，正在定向补问（最多 1 次）…"
                val repairReply = pollModel(repairReq, ids, paired)
                notice = "正在用本地 OCR 复核补问引文…"
                val (pass2Check, merged) = withContext(Dispatchers.IO) {
                    repairInput.verifyAndMerge(firstCheck, repairReply, ocr)
                }
                passes += GuidePassDiagnostic(
                    pass = 2,
                    mode = "repair",
                    requestBytes = repairReq.toString().toByteArray().size,
                    candidateCount = repairInput.excerpts.size,
                    rawReply = repairReply,
                    verification = pass2Check,
                )
                finalCheck = merged
                completed = merged.toComplete(books, prompts)
            }
            if (completed == null &&
                finalCheck.failures.isNotEmpty() &&
                finalCheck.failures.all { it.rule == "ocr_similarity_low" } &&
                finalCheck.rejectedQuotes.size > firstCheck.rejectedQuotes.size
            ) {
                val ocrRepairInput = withContext(Dispatchers.Default) { input.buildRepair(finalCheck, repairPass = 2) }
                if (ocrRepairInput.excerpts.isNotEmpty()) {
                    val ocrRepairReq = ocrRepairInput.request()
                    notice = "有 ${finalCheck.failures.size} 句引文 OCR 核验偏差，正在更换候选用句补核一次…"
                    val ocrRepairReply = pollModel(ocrRepairReq, ids, paired)
                    notice = "正在用本地 OCR 复核更换后的引文…"
                    val (pass3Check, merged3) = withContext(Dispatchers.IO) {
                        ocrRepairInput.verifyAndMerge(finalCheck, ocrRepairReply, ocr)
                    }
                    passes += GuidePassDiagnostic(
                        pass = 3,
                        mode = "ocr_repair",
                        requestBytes = ocrRepairReq.toString().toByteArray().size,
                        candidateCount = ocrRepairInput.excerpts.size,
                        rawReply = ocrRepairReply,
                        verification = pass3Check,
                    )
                    finalCheck = merged3
                    completed = merged3.toComplete(books, prompts)
                }
            }

            withContext(Dispatchers.IO) {
                LiteratureDiagnostics.write(
                    libraryDir = library.directory,
                    courseId = detail.courseId,
                    digest = key,
                    passes = passes,
                    finalVerification = finalCheck,
                    complete = completed != null,
                )
            }

            if (completed != null) {
                val stored = LiteratureInput.toStoredJson(completed)
                withContext(Dispatchers.IO) {
                    library.withCourseDatabase { LiteratureGuideStore.saveComplete(it, detail.courseId, key, input, stored) }
                }
                guide = completed
                activeGuideIds = ids
                activeGuidePrompts = prompts
                activeGuideMetas = metaSnapshot
                failures = emptyList()
                notice = ""
                launchQuiz(ids, prompts, metaSnapshot, generate = true, unlocked = unlocked)
            } else {
                guide = null
                failures = finalCheck.failures
                notice = "补问后仍有 ${finalCheck.failures.size} 项未通过核验，未存成完成的一页纸。诊断记录已写入本机。"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GuideExplainDisabledException) {
            notice = e.message ?: GUIDE_EXPLAIN_DISABLED
            pendingConsentRetry = {
                val activeIds = selected.takeIf { it.size in 3..5 } ?: ids
                val activePrompts = questions.lines().map(String::trim).filter(String::isNotEmpty)
                    .takeIf { it.size in 1..7 && it.all { q -> q.length <= 400 } } ?: prompts
                val activeSnapshot = paperMetas.toMap().ifEmpty { metaSnapshot }
                ReadingSettings(library.directory).chooseAiExplain(true)
                activeIds.forEach(consent::allow)
                activeIds.firstOrNull()?.let { allowBookExplain?.invoke(it) }
                busy = true
                notice = "正在核对材料…"
                scope.launch { open(activeIds, activePrompts, activeSnapshot, generate = true, unlocked = true) }
            }
        } catch (e: Exception) {
            notice = e.message ?: "导读暂未完成，请重试。"
        } finally {
            busy = false
        }
    }

    LaunchedEffect(detail.courseId, materials.map { it.bookId }) {
        try {
            val prefilled = withContext(Dispatchers.IO) {
                materials.associate { m -> m.bookId to library.literaturePaperMeta(m.bookId) }
            }
            prefilled.forEach { (id, meta) -> if (id !in paperMetas) paperMetas[id] = meta }
            val last = withContext(Dispatchers.IO) {
                library.withCourseDatabase { LiteratureGuideStore.latest(it, detail.courseId) }
            }
            if (last != null && last.books.all { id -> materials.any { it.bookId == id } }) {
                selected = last.books
                questions = last.questions.joinToString("\n")
                last.metas.forEach { (id, meta) -> paperMetas[id] = meta }
                open(last.books, last.questions, paperMetas.toMap(), generate = false)
            } else if (last != null) {
                // Some of the chosen files left the course; keep what the user wrote and the files still here.
                if (questions.isBlank()) questions = last.questions.joinToString("\n")
                last.books.filter { id -> materials.any { it.bookId == id } }.takeIf { it.isNotEmpty() }?.let { selected = it }
                last.metas.forEach { (id, meta) -> paperMetas[id] = meta }
            }
        } finally {
            busy = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val columns = if (maxWidth >= 800.dp) 2 else 1
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                V7TextButton(onBack) { Text("← 课程") }
                if (onOpenLiteratureFollow != null) {
                    PaperButton(onOpenLiteratureFollow, modifier = Modifier.testTag("guide-station-follow")) {
                        Text("逐站跟读")
                    }
                }
                if (guide != null) {
                    V7TextButton({
                        quizJob?.cancel()
                        quizJob = null
                        quizBusy = false
                        guide = null
                        failures = emptyList()
                        notice = ""
                        quiz = null
                        quizGaps = emptyList()
                        quizNotice = ""
                        pendingConsentRetry = null
                        pendingQuizConsentRetry = null
                    }) { Text("换一组材料") }
                }
            }
            val current = guide
            if (current == null) {
                Text("本周文献一页纸", style = MaterialTheme.typography.headlineSmall)
                Text("选 3–5 份 PDF、EPUB 或 TXT，核对作者、年份与标题后生成。只将选中文献的片段和思考题发送给学习服务。")
                materials.forEach { m ->
                    val checked = m.bookId in selected
                    val meta = paperMetas[m.bookId] ?: LiteraturePaperMeta(
                        m.bookId,
                        LiteratureTextNorm.decodeHtmlEntities(m.title),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val canToggle = !busy && (checked || selected.size < 5)
                        Row(
                            modifier = Modifier
                                .testTag("guide-material-${m.bookId}")
                                .toggleable(
                                    value = checked,
                                    enabled = canToggle,
                                    role = Role.Checkbox,
                                    onValueChange = { add ->
                                        selected = if (add) selected + m.bookId else selected - m.bookId
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = null,
                                enabled = canToggle,
                            )
                            Text(meta.title.ifBlank { m.title }, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (checked) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = meta.author,
                                    onValueChange = { paperMetas[m.bookId] = meta.copy(author = it) },
                                    enabled = !busy,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f).testTag("guide-meta-author-${m.bookId}"),
                                    label = { Text("作者") },
                                )
                                OutlinedTextField(
                                    value = meta.year,
                                    onValueChange = { paperMetas[m.bookId] = meta.copy(year = it) },
                                    enabled = !busy,
                                    singleLine = true,
                                    modifier = Modifier.width(104.dp).testTag("guide-meta-year-${m.bookId}"),
                                    label = { Text("年份") },
                                )
                                OutlinedTextField(
                                    value = meta.title,
                                    onValueChange = { paperMetas[m.bookId] = meta.copy(title = it) },
                                    enabled = !busy,
                                    singleLine = true,
                                    modifier = Modifier.weight(1.6f).testTag("guide-meta-title-${m.bookId}"),
                                    label = { Text("标题") },
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = questions,
                    onValueChange = { questions = it },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("guide-questions"),
                    label = { Text("老师的思考题，每行一题") },
                )
                val prompts = questions.lines().map(String::trim).filter(String::isNotEmpty)
                PrimaryButton(
                    onClick = {
                        busy = true
                        notice = "正在核对材料…"
                        val snapshot = paperMetas.toMap()
                        scope.launch { open(selected, prompts, snapshot, generate = true) }
                    },
                    modifier = Modifier.testTag("guide-generate"),
                    enabled = !busy && selected.size in 3..5 && prompts.size in 1..7 && prompts.all { it.length <= 400 },
                ) {
                    Text("生成或打开一页纸")
                }
                if (prompts.size > 7) Text("一次最多放 7 个思考题。")
                if (materials.size < 3) Text("请先回课程页补充 PDF、EPUB 或 TXT 材料。")
                if (notice.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(notice, modifier = Modifier.weight(1f, fill = false).testTag("guide-notice"))
                        val allowAction = pendingConsentRetry
                        if (allowAction != null && !busy) {
                            PaperButton(
                                onClick = {
                                    pendingConsentRetry = null
                                    allowAction()
                                },
                                modifier = Modifier.testTag("guide-allow-explain"),
                            ) {
                                Text("开启伴读讲解")
                            }
                        }
                    }
                }
                if (failures.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().testTag("guide-failures").padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        failures.forEach { f ->
                            Text("• ${f.label}：${f.detail}（${f.rule}）", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().testTag("guide-one-page"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(current.question, style = MaterialTheme.typography.titleLarge)
                    current.papers.chunked(columns).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            pair.forEach { paper ->
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    HorizontalDivider()
                                    val headerPrefix = buildString {
                                        if (paper.author.isNotBlank()) {
                                            append(paper.author)
                                            if (paper.year.isNotBlank()) append(" (${paper.year})")
                                        } else {
                                            append(paper.title)
                                            if (paper.year.isNotBlank()) append(" (${paper.year})")
                                        }
                                    }
                                    Text("$headerPrefix · ${paper.keyword}", style = MaterialTheme.typography.titleSmall)
                                    if (paper.author.isNotBlank() && paper.title.isNotBlank()) {
                                        Text(paper.title, style = MaterialTheme.typography.labelSmall)
                                    }
                                    Text(paper.claim, style = MaterialTheme.typography.bodyMedium)
                                    GuideSource(paper.source, showQuote = true, onSource = onSource)
                                }
                            }
                            if (pair.size < columns) Spacer(Modifier.weight(1f))
                        }
                    }
                    HorizontalDivider()
                    Text(current.thread, style = MaterialTheme.typography.titleMedium)
                    val metaByBook = current.papers.associateBy { it.bookId }
                    current.answers.forEach { answer ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(answer.question, style = MaterialTheme.typography.titleSmall)
                            Text(answer.sentences.joinToString(" ") { it.text }, style = MaterialTheme.typography.bodyMedium)
                            val distinctSources = answer.sentences.flatMap { it.sources }
                                .distinctBy { it.book.id to it.anchor.pdfPage }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                distinctSources.forEach { src ->
                                    val paper = metaByBook[src.book.id]
                                    val tag = paper?.author?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
                                    V7TextButton(
                                        onClick = { onSource(src) },
                                        modifier = Modifier.testTag("guide-answer-source-${src.book.id}-${src.anchor.pdfPage}"),
                                    ) {
                                        Text("${tag}${guidePageLabel(src.book, src.anchor.pdfPage)}", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
                LiteratureQuizSection(
                    quiz = quiz,
                    busy = quizBusy,
                    notice = quizNotice,
                    gaps = quizGaps,
                    library = library,
                    onAllowExplain = pendingQuizConsentRetry?.let { retry ->
                        {
                            pendingQuizConsentRetry = null
                            retry()
                        }
                    },
                    onSource = onSource,
                    onRetry = {
                        if (!quizBusy && activeGuideIds.isNotEmpty() && activeGuidePrompts.isNotEmpty()) {
                            launchQuiz(
                                ids = activeGuideIds,
                                prompts = activeGuidePrompts,
                                metaSnapshot = activeGuideMetas,
                                generate = true,
                                forceRetry = true,
                            )
                        }
                    },
                    retryLabel = quizRetryLabel,
                )
            }
        }
    }
}

private const val GUIDE_EXPLAIN_DISABLED = "伴读讲解与提问已关闭，开启后可继续生成导读。"
private const val QUIZ_EXPLAIN_DISABLED = "伴读讲解与提问已关闭，开启后可继续生成选择题。"

private class GuideExplainDisabledException(message: String) : IllegalStateException(message)

internal fun guidePageLabel(book: Textbook, page: Int): String =
    if (book.format.equals("pdf", ignoreCase = true)) "PDF 第 $page 页" else "第 $page 页"

private fun guideOcrVerifier(library: TextbookLibrary): LiteratureOcrVerifier =
    CachingOcrVerifier(object : LiteratureOcrVerifier {
        // EPUB / TXT / MD 是文字版，不需要 OCR：用已清洗的页文本核对引文。
        override fun ocrPageText(book: Textbook, pdfPage: Int): String =
            if (!book.format.equals("pdf", ignoreCase = true)) book.page(pdfPage)?.text.orEmpty()
            else library.ocrPdfPageForGuide(book.id, pdfPage)

        override fun ocrQuoteCropText(book: Textbook, pdfPage: Int, quote: String): String? =
            if (!book.format.equals("pdf", ignoreCase = true)) null
            else library.ocrPdfQuoteCropForGuide(book.id, pdfPage, quote)
    })

@Composable
private fun GuideSource(source: GuideExcerpt, showQuote: Boolean, onSource: (GuideExcerpt) -> Unit) {
    V7TextButton(
        onClick = { onSource(source) },
        modifier = Modifier.testTag("guide-source-${source.anchor.pdfPage}"),
    ) {
        val pageLabel = guidePageLabel(source.book, source.anchor.pdfPage)
        val label = if (showQuote) "$pageLabel　“${source.anchor.quoteAnchor}”" else pageLabel
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}
