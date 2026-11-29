package com.coach.desktop.books

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.coach.ui.v7.PaperButton
import com.coach.ui.v7.PrimaryButton
import com.coach.ui.v7.V7TextButton
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

@Composable
internal fun LiteratureComparisonPane(
    detail: CourseDetailSnapshot,
    library: TextbookLibrary,
    explainer: BookExplainer,
    onBack: () -> Unit,
    onSource: (GuideExcerpt) -> Unit,
) {
    val pdfs = detail.materials.filter { it.format.equals("pdf", true) }
    val weeks = pdfs.mapNotNull { it.weekNum }.distinct().sorted()
    val scope = rememberCoroutineScope()
    var selected by remember(detail.courseId) { mutableStateOf<List<String>>(emptyList()) }
    var table by remember(detail.courseId) { mutableStateOf<LiteratureComparison?>(null) }
    var activeEdited by remember(detail.courseId) { mutableStateOf(false) }
    var candidate by remember(detail.courseId) { mutableStateOf<LiteratureComparison?>(null) }
    var previousEdited by remember(detail.courseId) { mutableStateOf<LiteratureComparison?>(null) }
    var viewingCandidate by remember(detail.courseId) { mutableStateOf(false) }
    val persistLock = remember(detail.courseId) { Mutex() }
    var editVersion by remember(detail.courseId) { mutableStateOf(0L) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    var markdown by remember { mutableStateOf("") }
    val enabled = LocalReadingAiExplain.current
    val currentEnabled by rememberUpdatedState(enabled)
    val allowBookExplain = LocalAllowBookExplain.current
    val consent = remember(library) { ExplainConsent(library.directory) }
    var pendingConsentRetry by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(enabled) {
        if (enabled && pendingConsentRetry != null) {
            pendingConsentRetry = null
            notice = ""
        }
    }

    fun applyEdit(transform: (LiteratureComparison) -> LiteratureComparison) {
        val latest = table ?: return
        val next = transform(latest)
        if (next == latest) return
        val version = ++editVersion
        table = next
        activeEdited = true
        val bookIds = next.rows.map { it.bookId }
        scope.launch(Dispatchers.IO + NonCancellable) {
            persistLock.withLock {
                if (version != editVersion) return@withLock
                library.withCourseDatabase {
                    LiteratureComparisonStore.saveEdited(it, detail.courseId, bookIds, next)
                }
            }
        }
    }

    fun adoptCandidateAction() {
        val prev = table ?: return
        val cand = candidate ?: return
        val prevEdited = activeEdited
        val bookIds = cand.rows.map { it.bookId }
        val nextPrevEdited = if (prevEdited) prev else previousEdited
        editVersion++
        table = cand
        activeEdited = false
        candidate = null
        previousEdited = nextPrevEdited
        viewingCandidate = false
        markdown = ""
        notice = if (nextPrevEdited != null) {
            "已切换为新生成的候选稿，可随时回到此前手改稿。"
        } else {
            "已切换为新生成的候选稿。"
        }
        scope.launch(Dispatchers.IO + NonCancellable) {
            persistLock.withLock {
                library.withCourseDatabase {
                    LiteratureComparisonStore.adoptCandidate(
                        db = it,
                        course = detail.courseId,
                        bookIds = bookIds,
                        previousActive = prev,
                        previousActiveEdited = prevEdited,
                        candidate = cand,
                    )
                }
            }
        }
    }

    fun restorePreviousEditedAction() {
        val curr = table ?: return
        val prevEdited = previousEdited ?: return
        val currEdited = activeEdited
        val existingCand = candidate
        val nextCand = if (!currEdited) curr else existingCand
        val nextPrevEdited = if (currEdited) curr else null
        val bookIds = prevEdited.rows.map { it.bookId }
        editVersion++
        table = prevEdited
        activeEdited = true
        candidate = nextCand
        previousEdited = nextPrevEdited
        viewingCandidate = false
        markdown = ""
        notice = "已切回此前的手改稿。"
        scope.launch(Dispatchers.IO + NonCancellable) {
            persistLock.withLock {
                library.withCourseDatabase {
                    LiteratureComparisonStore.restorePreviousEdited(
                        db = it,
                        course = detail.courseId,
                        bookIds = bookIds,
                        currentActive = curr,
                        currentActiveEdited = currEdited,
                        previousEdited = prevEdited,
                        existingCandidate = existingCand,
                    )
                }
            }
        }
    }

    suspend fun pollModel(submission: kotlinx.serialization.json.JsonObject, ids: List<String>, paired: Any?): kotlinx.serialization.json.JsonObject {
        while (true) {
            check(explainer.identity == paired) { "连接已更换，请重新打开对比表。" }
            if (!ids.all(consent::allowed)) throw ComparisonExplainDisabledException(COMPARISON_EXPLAIN_DISABLED)
            val response = explainer.courseTopicPack(submission)
            val result = response.body ?: error(response.error ?: "连接失败，请重试。")
            if ((result["pending"] as? JsonPrimitive)?.booleanOrNull != true) return result
            notice = if (activeEdited) {
                "批处理正在生成候选稿，当前手改稿保持不变；可以离开，回来后用同一组文献接着查看。"
            } else {
                "批处理正在生成。可以离开，回来后用同一组文献接着查看。"
            }
            delay((result["retryAfterMs"] as? JsonPrimitive)?.longOrNull?.coerceIn(1000, 60000) ?: 60000)
        }
    }

    suspend fun open(ids: List<String>, generate: Boolean, unlocked: Boolean = false) {
        pendingConsentRetry = null
        if (ids.size < COMPARISON_MIN_PAPERS) {
            table = null
            activeEdited = false
            candidate = null
            previousEdited = null
            viewingCandidate = false
            markdown = ""
            notice = comparisonRefusal(ids.size)
            busy = false
            return
        }
        if (ids.size > COMPARISON_MAX_PAPERS) {
            table = null
            activeEdited = false
            candidate = null
            previousEdited = null
            viewingCandidate = false
            markdown = ""
            notice = comparisonTooMany(ids.size)
            busy = false
            return
        }
        val key = LiteratureComparisonStore.digest(ids)
        var hasPreservedActive = table?.let {
            LiteratureComparisonStore.digest(it.rows.map { r -> r.bookId }) == key
        } == true
        try {
            val books = withContext(Dispatchers.IO) { ids.map(library::literatureBook) }
            val input = withContext(Dispatchers.Default) { LiteratureComparisonInput(books) }
            if (!generate) {
                val cached = withContext(Dispatchers.IO) {
                    persistLock.withLock {
                        library.withCourseDatabase { LiteratureComparisonStore.load(it, detail.courseId, key) }
                    }
                }
                val restored = cached?.stored?.let { LiteratureComparisonInput.restore(it, books) }
                val restoredCandidate = cached?.candidate?.let { LiteratureComparisonInput.restore(it, books) }
                val restoredPrevious = cached?.previousEdited?.let { LiteratureComparisonInput.restore(it, books) }
                if (restored != null) {
                    table = restored
                    activeEdited = cached.edited
                    candidate = restoredCandidate
                    previousEdited = restoredPrevious
                    viewingCandidate = false
                    markdown = ""
                    notice = when {
                        cached.edited && restoredCandidate != null ->
                            "这是上次存在本机的手改稿，没有重新生成；另有一份新生成的候选稿可查看或切换。"
                        cached.edited ->
                            "这是上次存在本机的手改稿，没有重新生成。"
                        restoredPrevious != null ->
                            "这是上次存在本机的对比表，没有重新生成；可随时切回此前手改稿。"
                        else ->
                            "这是上次存在本机的对比表，没有重新生成。"
                    }
                    return
                }
                notice = if (cached?.stored != null) "上次的对比表对不上现在的原文，需要重新生成。" else ""
                return
            }
            val currentInMemory = table
            val existing = withContext(Dispatchers.IO + NonCancellable) {
                persistLock.withLock {
                    if (hasPreservedActive && activeEdited && currentInMemory != null) {
                        library.withCourseDatabase {
                            LiteratureComparisonStore.saveEdited(it, detail.courseId, ids, currentInMemory)
                        }
                    }
                    library.withCourseDatabase { LiteratureComparisonStore.load(it, detail.courseId, key) }
                }
            }
            if (!hasPreservedActive && existing?.edited == true) {
                val restoredExisting = existing.stored?.let { LiteratureComparisonInput.restore(it, books) }
                if (restoredExisting != null) {
                    table = restoredExisting
                    activeEdited = true
                    candidate = existing.candidate?.let { LiteratureComparisonInput.restore(it, books) }
                    previousEdited = existing.previousEdited?.let { LiteratureComparisonInput.restore(it, books) }
                    viewingCandidate = false
                    hasPreservedActive = true
                }
            }
            if (!((currentEnabled || unlocked) && ids.all(consent::allowed))) {
                throw ComparisonExplainDisabledException(COMPARISON_EXPLAIN_DISABLED)
            }
            explainer.load()
            val paired = explainer.identity
            notice = if (hasPreservedActive && activeEdited) {
                "正在重新生成候选稿，当前手改稿保持不变…"
            } else {
                "正在生成对比表…"
            }
            val reply = pollModel(input.request(), ids, paired)
            notice = "正在用本地 OCR 核对出处…"
            val outcome = withContext(Dispatchers.IO) { input.verify(reply, guideOcr(library)) }
            val built = outcome.table
            if (built == null) {
                if (hasPreservedActive) {
                    notice = if (activeEdited) {
                        "重新生成失败，已保留当前手改稿：${outcome.notice}"
                    } else {
                        "重新生成失败，已保留当前稿件：${outcome.notice}"
                    }
                } else {
                    table = null
                    markdown = ""
                    notice = outcome.notice
                }
                return
            }
            val savedAsCandidate = withContext(Dispatchers.IO + NonCancellable) {
                persistLock.withLock {
                    val latestRow = library.withCourseDatabase {
                        LiteratureComparisonStore.load(it, detail.courseId, key)
                    }
                    val activeNow = table
                    val matchesNow = activeNow != null &&
                        LiteratureComparisonStore.digest(activeNow.rows.map { it.bookId }) == key
                    if (latestRow?.edited == true) {
                        library.withCourseDatabase {
                            LiteratureComparisonStore.saveCandidate(it, detail.courseId, ids, built)
                        }
                        true
                    } else if (matchesNow && activeEdited && activeNow != null) {
                        library.withCourseDatabase {
                            LiteratureComparisonStore.saveEdited(it, detail.courseId, ids, activeNow)
                            LiteratureComparisonStore.saveCandidate(it, detail.courseId, ids, built)
                        }
                        true
                    } else {
                        library.withCourseDatabase {
                            LiteratureComparisonStore.saveGenerated(it, detail.courseId, ids, built)
                        }
                        false
                    }
                }
            }
            if (savedAsCandidate) {
                candidate = built
                viewingCandidate = false
                notice = if (outcome.notice.isBlank()) {
                    "已生成新候选稿，当前仍保留手改稿。可查看候选稿或切换采用。"
                } else {
                    "已生成新候选稿（${outcome.notice}），当前仍保留手改稿。可查看候选稿或切换采用。"
                }
            } else {
                editVersion++
                table = built
                activeEdited = false
                candidate = null
                viewingCandidate = false
                markdown = ""
                notice = outcome.notice
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ComparisonExplainDisabledException) {
            notice = if (hasPreservedActive && activeEdited) {
                "重新生成未开始，已保留当前手改稿：${e.message ?: COMPARISON_EXPLAIN_DISABLED}"
            } else {
                e.message ?: COMPARISON_EXPLAIN_DISABLED
            }
            pendingConsentRetry = {
                val activeIds = if (table == null) {
                    selected.takeIf { it.size in COMPARISON_MIN_PAPERS..COMPARISON_MAX_PAPERS } ?: ids
                } else ids
                ReadingSettings(library.directory).chooseAiExplain(true)
                activeIds.forEach(consent::allow)
                activeIds.firstOrNull()?.let { allowBookExplain?.invoke(it) }
                busy = true
                notice = ""
                if (table == null) markdown = ""
                scope.launch { open(activeIds, generate = true, unlocked = true) }
            }
        } catch (e: Exception) {
            if (hasPreservedActive) {
                notice = if (activeEdited) {
                    "重新生成失败，已保留当前手改稿：${e.message ?: "对比表暂未完成，请重试。"}"
                } else {
                    "重新生成失败，已保留当前稿件：${e.message ?: "对比表暂未完成，请重试。"}"
                }
            } else {
                table = null
                notice = e.message ?: "对比表暂未完成，请重试。"
            }
        } finally {
            busy = false
        }
    }

    LaunchedEffect(detail.courseId, pdfs.map { it.bookId }) {
        try {
            val last = withContext(Dispatchers.IO) {
                persistLock.withLock {
                    library.withCourseDatabase { LiteratureComparisonStore.latest(it, detail.courseId) }
                }
            }
            if (last != null && last.bookIds.all { id -> pdfs.any { it.bookId == id } }) {
                selected = last.bookIds
                open(last.bookIds, generate = false)
            }
        } finally {
            busy = false
        }
    }

    val reason = when {
        pdfs.size < COMPARISON_MIN_PAPERS -> comparisonRefusal(pdfs.size)
        selected.size > COMPARISON_MAX_PAPERS -> comparisonTooMany(selected.size)
        selected.isNotEmpty() && selected.size < COMPARISON_MIN_PAPERS -> comparisonRefusal(selected.size)
        else -> ""
    }

    Column(
        Modifier.widthIn(max = 980.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            V7TextButton(onBack) { Text("← 课程") }
            if (table != null) {
                V7TextButton({
                    table = null
                    activeEdited = false
                    candidate = null
                    previousEdited = null
                    viewingCandidate = false
                    markdown = ""
                    notice = ""
                    pendingConsentRetry = null
                }) { Text("换一组文献") }
                V7TextButton(
                    onClick = {
                        val ids = table?.rows?.map { it.bookId }.orEmpty()
                        busy = true
                        notice = ""
                        if (!activeEdited) markdown = ""
                        scope.launch { open(ids, generate = true) }
                    },
                    modifier = Modifier.testTag("comparison-regenerate"),
                    enabled = !busy,
                ) { Text("重新生成") }
            }
        }
        val current = table
        if (current == null) {
            Text("文献对比", style = MaterialTheme.typography.headlineSmall)
            Text("选一周的阅读，或勾选至少两篇 PDF。软件先排对比表和综述提纲，每一格的原句从文献里取，不由模型抄写。")
            if (weeks.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    weeks.forEach { week ->
                        val ids = pdfs.filter { it.weekNum == week }.map { it.bookId }
                        V7TextButton(
                            onClick = { selected = ids },
                            modifier = Modifier.testTag("comparison-week-$week"),
                        ) { Text("第 $week 周") }
                    }
                }
            }
            pdfs.forEach { material ->
                val checked = material.bookId in selected
                Row(
                    Modifier.fillMaxWidth().testTag("comparison-paper-${material.bookId}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { on ->
                            selected = if (on) selected + material.bookId else selected - material.bookId
                        },
                    )
                    Text(material.title, style = MaterialTheme.typography.bodyMedium)
                }
            }
            PrimaryButton(
                onClick = {
                    busy = true
                    notice = ""
                    markdown = ""
                    scope.launch { open(selected, generate = true) }
                },
                modifier = Modifier.testTag("comparison-generate"),
                enabled = !busy && selected.size in COMPARISON_MIN_PAPERS..COMPARISON_MAX_PAPERS,
            ) { Text("生成对比表") }
            val shown = notice.ifBlank { reason }
            ComparisonNoticeRow(
                text = shown,
                onAllowExplain = pendingConsentRetry?.takeIf { !busy }?.let { retry ->
                    {
                        pendingConsentRetry = null
                        retry()
                    }
                },
            )
        } else {
            Text("文献对比", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("comparison-table"))
            ComparisonNoticeRow(
                text = notice,
                onAllowExplain = pendingConsentRetry?.takeIf { !busy }?.let { retry ->
                    {
                        pendingConsentRetry = null
                        retry()
                    }
                },
            )
            val currentCandidate = candidate
            if (viewingCandidate && currentCandidate != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().testTag("comparison-draft-bar"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "当前查看：新生成的候选稿（尚未替换手改稿）",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f, fill = false).testTag("comparison-draft-status"),
                    )
                    PaperButton(
                        onClick = { viewingCandidate = false },
                        modifier = Modifier.testTag("comparison-view-active"),
                    ) { Text("回到手改稿") }
                    PrimaryButton(
                        onClick = { adoptCandidateAction() },
                        modifier = Modifier.testTag("comparison-adopt-candidate"),
                        enabled = !busy,
                    ) { Text("改用这份候选稿") }
                }
                CandidatePreview(candidate = currentCandidate, onSource = onSource)
            } else {
                if (activeEdited || currentCandidate != null || previousEdited != null) {
                    val draftLabel = when {
                        activeEdited && currentCandidate != null -> "当前：手改稿（已另存新生成的候选稿）"
                        activeEdited -> "当前：手改稿（重新生成时将保留）"
                        previousEdited != null -> "当前：已采用新生成稿（此前手改稿仍保留）"
                        else -> "当前：现用稿（另有候选稿可查看）"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().testTag("comparison-draft-bar"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            draftLabel,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f, fill = false).testTag("comparison-draft-status"),
                        )
                        if (currentCandidate != null) {
                            PaperButton(
                                onClick = { viewingCandidate = true },
                                modifier = Modifier.testTag("comparison-view-candidate"),
                            ) { Text("查看候选稿") }
                            V7TextButton(
                                onClick = { adoptCandidateAction() },
                                modifier = Modifier.testTag("comparison-adopt-candidate"),
                                enabled = !busy,
                            ) { Text("改用候选稿") }
                        }
                        if (previousEdited != null) {
                            PaperButton(
                                onClick = { restorePreviousEditedAction() },
                                modifier = Modifier.testTag("comparison-restore-edited"),
                                enabled = !busy,
                            ) { Text("回到此前手改稿") }
                        }
                    }
                }
                current.rows.forEach { row ->
                    Column(Modifier.fillMaxWidth().testTag("comparison-row-${row.bookId}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HorizontalDivider()
                        Text(row.label(), style = MaterialTheme.typography.titleSmall)
                        if (row.title.isNotBlank() && row.label() != row.title) {
                            Text(row.title, style = MaterialTheme.typography.labelSmall)
                        }
                        CellEditor("主张", row.claim, "comparison-claim-${row.bookId}", "comparison-source-${row.bookId}-claim", onSource) { text ->
                            applyEdit { it.editClaim(row.bookId, text) }
                        }
                        CellEditor("方法 / 证据", row.method, "comparison-method-${row.bookId}", "comparison-source-${row.bookId}-method", onSource) { text ->
                            applyEdit { it.editMethod(row.bookId, text) }
                        }
                        Text("关键概念", style = MaterialTheme.typography.labelMedium)
                        if (row.concepts.isEmpty()) Text(COMPARISON_PENDING)
                        row.concepts.forEachIndexed { index, cell ->
                            CellEditor(
                                label = "概念 ${index + 1}",
                                cell = cell,
                                fieldTag = "comparison-concept-${row.bookId}-$index",
                                sourceTag = "comparison-source-${row.bookId}-concept-$index",
                                onSource = onSource,
                            ) { text ->
                                applyEdit { it.editConcept(row.bookId, index, text) }
                            }
                        }
                        Text("与其他几篇的关系", style = MaterialTheme.typography.labelMedium)
                        if (row.relations.isEmpty()) Text(COMPARISON_NO_DIALOGUE)
                        row.relations.forEachIndexed { index, relation ->
                            if (relation.noDialogue) {
                                Text(
                                    "与 ${relation.otherLabel}：$COMPARISON_NO_DIALOGUE",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.testTag("comparison-relation-${row.bookId}-$index"),
                                )
                            } else {
                                val kind = relation.kind?.zh()?.let { "$it " }.orEmpty()
                                CellEditor(
                                    label = "$kind${relation.otherLabel}",
                                    cell = relation.cell,
                                    fieldTag = "comparison-relation-${row.bookId}-$index",
                                    sourceTag = "comparison-source-${row.bookId}-relation-$index",
                                    onSource = onSource,
                                ) { text ->
                                    applyEdit { it.editRelation(row.bookId, index, text) }
                                }
                            }
                        }
                    }
                }
                Text("综述提纲", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("comparison-outline"))
                if (current.outline.isEmpty()) Text("没有可用论点，没有硬补。")
                current.outline.forEachIndexed { index, point ->
                    OutlinedTextField(
                        value = point.thesis,
                        onValueChange = { text -> applyEdit { it.editThesis(index, text) } },
                        modifier = Modifier.fillMaxWidth().testTag("comparison-thesis-$index"),
                        label = { Text("论点 ${index + 1}") },
                    )
                    if (point.supports.isEmpty()) Text("支持：没有列出")
                    point.supports.forEach { side -> SideLine("支持", side, onSource) }
                    if (point.opposes.isEmpty()) Text("反对：没有列出")
                    point.opposes.forEach { side -> SideLine("反对", side, onSource) }
                }
                V7TextButton(
                    onClick = {
                        val text = current.toMarkdown()
                        markdown = text
                        scope.launch(Dispatchers.IO) {
                            val dir = library.directory.resolve("literature-comparisons")
                            Files.createDirectories(dir)
                            val name = LiteratureComparisonStore.digest(current.rows.map { it.bookId }).take(12) + ".md"
                            Files.writeString(dir.resolve(name), text, Charsets.UTF_8)
                        }
                    },
                    modifier = Modifier.testTag("comparison-export"),
                ) { Text("导出 Markdown") }
                if (markdown.isNotEmpty()) {
                    Text(markdown, modifier = Modifier.testTag("comparison-markdown"))
                }
            }
        }
    }
}

@Composable
private fun CandidatePreview(
    candidate: LiteratureComparison,
    onSource: (GuideExcerpt) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("comparison-candidate-view"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        candidate.rows.forEach { row ->
            Column(
                modifier = Modifier.fillMaxWidth().testTag("comparison-candidate-row-${row.bookId}"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HorizontalDivider()
                Text(row.label(), style = MaterialTheme.typography.titleSmall)
                if (row.title.isNotBlank() && row.label() != row.title) {
                    Text(row.title, style = MaterialTheme.typography.labelSmall)
                }
                CandidateCellLine(
                    label = "主张",
                    cell = row.claim,
                    textTag = "comparison-candidate-claim-${row.bookId}",
                    sourceTag = "comparison-candidate-source-${row.bookId}-claim",
                    onSource = onSource,
                )
                CandidateCellLine(
                    label = "方法 / 证据",
                    cell = row.method,
                    textTag = "comparison-candidate-method-${row.bookId}",
                    sourceTag = "comparison-candidate-source-${row.bookId}-method",
                    onSource = onSource,
                )
                Text("关键概念", style = MaterialTheme.typography.labelMedium)
                if (row.concepts.isEmpty()) Text(COMPARISON_PENDING)
                row.concepts.forEachIndexed { index, cell ->
                    CandidateCellLine(
                        label = "概念 ${index + 1}",
                        cell = cell,
                        textTag = "comparison-candidate-concept-${row.bookId}-$index",
                        sourceTag = "comparison-candidate-source-${row.bookId}-concept-$index",
                        onSource = onSource,
                    )
                }
                Text("与其他几篇的关系", style = MaterialTheme.typography.labelMedium)
                if (row.relations.isEmpty()) Text(COMPARISON_NO_DIALOGUE)
                row.relations.forEachIndexed { index, relation ->
                    if (relation.noDialogue) {
                        Text(
                            "与 ${relation.otherLabel}：$COMPARISON_NO_DIALOGUE",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("comparison-candidate-relation-${row.bookId}-$index"),
                        )
                    } else {
                        val kind = relation.kind?.zh()?.let { "$it " }.orEmpty()
                        CandidateCellLine(
                            label = "$kind${relation.otherLabel}",
                            cell = relation.cell,
                            textTag = "comparison-candidate-relation-${row.bookId}-$index",
                            sourceTag = "comparison-candidate-source-${row.bookId}-relation-$index",
                            onSource = onSource,
                        )
                    }
                }
            }
        }
        Text("综述提纲", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("comparison-candidate-outline"))
        if (candidate.outline.isEmpty()) Text("没有可用论点，没有硬补。")
        candidate.outline.forEachIndexed { index, point ->
            Text(
                "论点 ${index + 1}：${point.thesis}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("comparison-candidate-thesis-$index"),
            )
            if (point.supports.isEmpty()) Text("支持：没有列出")
            point.supports.forEach { side -> SideLine("支持", side, onSource, tagPrefix = "comparison-candidate-outline") }
            if (point.opposes.isEmpty()) Text("反对：没有列出")
            point.opposes.forEach { side -> SideLine("反对", side, onSource, tagPrefix = "comparison-candidate-outline") }
        }
    }
}

@Composable
private fun CandidateCellLine(
    label: String,
    cell: ComparisonCell,
    textTag: String,
    sourceTag: String,
    onSource: (GuideExcerpt) -> Unit,
) {
    Text(
        "$label：${cell.text}",
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag(textTag),
    )
    SourceLinkLine(cell, sourceTag, onSource)
}

@Composable
private fun CellEditor(
    label: String,
    cell: ComparisonCell,
    fieldTag: String,
    sourceTag: String,
    onSource: (GuideExcerpt) -> Unit,
    onEdit: (String) -> Unit,
) {
    OutlinedTextField(
        value = cell.text,
        onValueChange = onEdit,
        modifier = Modifier.fillMaxWidth().testTag(fieldTag),
        label = { Text(label) },
    )
    SourceLinkLine(cell, sourceTag, onSource)
}

@Composable
private fun SourceLinkLine(
    cell: ComparisonCell,
    sourceTag: String,
    onSource: (GuideExcerpt) -> Unit,
) {
    val source = cell.source
    if (cell.pending || source == null) {
        Text(COMPARISON_PENDING, style = MaterialTheme.typography.bodySmall)
    } else {
        V7TextButton(onClick = { onSource(source) }, modifier = Modifier.testTag(sourceTag)) {
            Text("PDF 第 ${source.anchor.pdfPage} 页　“${source.anchor.quoteAnchor}”", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SideLine(
    role: String,
    side: OutlineSide,
    onSource: (GuideExcerpt) -> Unit,
    tagPrefix: String = "comparison-outline",
) {
    val source = side.source
    if (side.pending || source == null) {
        Text("$role：${side.label}（$COMPARISON_PENDING）", style = MaterialTheme.typography.bodySmall)
    } else {
        V7TextButton(
            onClick = { onSource(source) },
            modifier = Modifier.testTag("$tagPrefix-${side.bookId}-${source.anchor.pdfPage}"),
        ) {
            Text("$role：${side.label}　PDF 第 ${source.anchor.pdfPage} 页　“${source.anchor.quoteAnchor}”", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ComparisonNoticeRow(text: String, onAllowExplain: (() -> Unit)?) {
    if (text.isEmpty()) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, modifier = Modifier.weight(1f, fill = false).testTag("comparison-notice"))
        if (onAllowExplain != null) {
            PaperButton(
                onClick = onAllowExplain,
                modifier = Modifier.testTag("comparison-allow-explain"),
            ) {
                Text("开启伴读讲解")
            }
        }
    }
}

private const val COMPARISON_EXPLAIN_DISABLED = "伴读讲解与提问已关闭，开启后可继续生成对比表。"

private class ComparisonExplainDisabledException(message: String) : IllegalStateException(message)

private fun guideOcr(library: TextbookLibrary) = CachingOcrVerifier(object : LiteratureOcrVerifier {
    override fun ocrPageText(book: Textbook, pdfPage: Int): String = library.ocrPdfPageForGuide(book.id, pdfPage)
    override fun ocrQuoteCropText(book: Textbook, pdfPage: Int, quote: String): String? =
        library.ocrPdfQuoteCropForGuide(book.id, pdfPage, quote)
})
