package com.coach.desktop.books

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import com.coach.ui.CoachTheme
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CourseExamPointMapTest {
    @Test
    fun weakestFiveOpenTheirOwnPracticeInBothThemes() {
        val names = listOf("恒星视差", "轨道周期", "逃逸速度", "凌星深度", "月相", "太阳风", "潮汐锁定")
        val points = names.mapIndexed { i, name ->
            CourseTopicEntry("point-$i", "course", CourseExamPoints.LABEL, null, i, name,
                CourseTopicStatus.EXAMINABLE, false, sources = listOf(CourseTopicSourceLink(
                    "point-$i", "book", "教材", "pdf", CourseMaterialRole.CORE_TEXTBOOK, 1)))
        }
        val gaps = points.take(6).mapIndexed { i, point ->
            TopicCountdownGap(point.topicId, point.weekLabel, point.title, 1.0, 0.88 - i * 0.14,
                1.0, 0.0, 0.0, hasPracticeEvidence = true)
        }
        val plan = ExamCountdownPlan("course", phase = CountdownPhase.FOUNDATION, fsrsDailyCap = 20,
            overdueAlertCount = 0, rankedTopics = gaps, dailySlots = emptyList(), todayFocusTopicId = null,
            headerSummaryLine = "", primaryCtaLabel = "")
        val detail = CourseDetailSnapshot("course", "天文学", CourseExamProfile(examEnabled = true), emptyList(),
            points, emptyList(), emptyList(), countdownPlan = plan, pastPaperTechniques = mapOf("point-5" to listOf(ExamTechnique.COMPARISON)))
        for (dark in listOf(false, true)) {
            var selected: String? = null
            runSkikoComposeUiTest(size = Size(920f, 940f)) {
                setContent {
                    CoachTheme(dark) {
                        Surface(modifier = Modifier.padding(16.dp)) {
                            CourseScreen(
                                detail = detail, busy = false, notice = null,
                                onBack = {}, onOpenTopic = { selected = it.topicId }, onAddMaterials = {}, onRealign = {},
                                onUpdateMaterialAssignment = { _, _, _ -> }, onRemoveMaterial = {}, onRunHandwrittenVision = {},
                                onRenameTopic = { _, _ -> }, onUnlinkTopicSource = { _, _ -> }, onSetTopicStatus = { _, _ -> },
                                onUpdateExamProfile = {},
                            )
                        }
                    }
                }
                onNodeWithTag("course-exam-point-map").assertIsDisplayed()
                onNodeWithTag("exam-map-point-0").assertDoesNotExist()
                onNodeWithTag("exam-map-point-6").assertDoesNotExist()
                onAllNodesWithText("薄弱", useUnmergedTree = true).assertCountEquals(2)
                (1..5).forEach { onNodeWithTag("exam-map-point-$it").assertIsDisplayed() }
                onNodeWithText("比较", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("exam-map-point-5").performClick()
                assertEquals("point-5", selected)
                System.getenv("COACH_TON1890_SHOTS")?.let { dir ->
                    val output = Files.createDirectories(Path.of(dir)).resolve(if (dark) "map-dark.png" else "map-light.png")
                    ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", output.toFile())
                }
                onNodeWithText("查看全部 7 个考点").performClick()
                onNodeWithTag("exam-map-point-6").assertExists()
                onNodeWithTag("exam-map-point-0").assertIsDisplayed()
            }
        }
    }

    @Test
    fun progressBarAndResumeButtonReflectActiveAndSavedProgress() {
        val quote = "Supply shifts when input costs fall."
        val cit = CourseCitationRef("book", "教材", CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quote.length, quote = quote)
        val completedDrill = ExamPointDrill(
            choices = listOf(TeachingChoice("c1", "Why?", listOf("A", "B", "C", "D").map {
                TeachingChoiceOption(it, "opt $it", it == "A", "why", cit)
            })),
            essay = null, missingChoices = 2, essayMissing = false, discards = emptyMap(),
            checked = 1, agreed = 1, emptyReason = null,
        )
        val points = (0 until 5).map { i ->
            CourseTopicEntry(
                topicId = "point-$i", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = i, title = "合成考点 $i", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false,
                sources = listOf(CourseTopicSourceLink("point-$i", "book", "教材", "pdf", CourseMaterialRole.CORE_TEXTBOOK, 1)),
                pack = if (i < 2) CourseTopicPack("point-$i", "s", "", drill = completedDrill) else null,
            )
        }
        val detail = CourseDetailSnapshot("course", "合成课程", CourseExamProfile(examEnabled = true), emptyList(), points, emptyList(), emptyList())
        // 1. Saved partial progress after reopen (2/5 done)
        runSkikoComposeUiTest(size = Size(920f, 940f)) {
            setContent {
                CoachTheme(false) {
                    Surface(modifier = Modifier.padding(16.dp)) {
                        CourseExamPointMap(detail = detail, onRealign = {}, onPractice = {}, onGenerateExamDrills = {}, drillProgress = null)
                    }
                }
            }
            onNodeWithTag("exam-point-drill-progress").assertIsDisplayed()
            onNodeWithText("已保存进度：2/5 · 重开后可接着出", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("继续为考点出题（已完成 2/5）", useUnmergedTree = true).assertIsDisplayed()
        }
        // 2. Active parallel progress (3/5 running with 4 workers)
        runSkikoComposeUiTest(size = Size(920f, 940f)) {
            setContent {
                CoachTheme(false) {
                    Surface(modifier = Modifier.padding(16.dp)) {
                        CourseExamPointMap(
                            detail = detail, onRealign = {}, onPractice = {}, onGenerateExamDrills = {},
                            drillProgress = ExamDrillProgress("course", completed = 3, total = 5, inFlight = 4, running = true),
                        )
                    }
                }
            }
            onNodeWithTag("exam-point-drill-progress").assertIsDisplayed()
            onNodeWithText("出题进度：3/5 · 并行 4 路", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("正在出题（3/5）…", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test
    fun examPointMapDistinguishesFourStatesPreservesReadFirstAndDisablesWhileInFlight() {
        val quote = "Supply shifts when input costs fall."
        val cit = CourseCitationRef("book", "教材", CourseMaterialRole.CORE_TEXTBOOK, 1, 0, quote.length, quote = quote)
        val readyDrill = ExamPointDrill(
            choices = (1..3).map { i ->
                TeachingChoice("c$i", "Q$i?", listOf("A", "B", "C", "D").map {
                    TeachingChoiceOption(it, "opt $it", it == "A", "why", cit)
                })
            },
            essay = null, missingChoices = 0, essayMissing = false, discards = emptyMap(),
            checked = 3, agreed = 3, emptyReason = null, generationVersion = 2,
        )
        val droppedDrill = ExamPointDrill(
            choices = emptyList(), essay = null, missingChoices = 3, essayMissing = false,
            discards = mapOf("answer_mismatch" to 3), checked = 3, agreed = 0,
            emptyReason = "核对全部拒掉（答案不一致）", generationVersion = 2,
        )
        val legacyEmptyDrill = ExamPointDrill(
            choices = emptyList(), essay = null, missingChoices = 3, essayMissing = false,
            discards = emptyMap(), checked = 0, agreed = 0, emptyReason = null, generationVersion = 1,
        )
        val src = { id: String ->
            listOf(CourseTopicSourceLink(id, "book", "教材", "pdf", CourseMaterialRole.CORE_TEXTBOOK, 1))
        }
        val points = listOf(
            CourseTopicEntry(
                topicId = "p-ready", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = 0, title = "已有题考点", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false, sources = src("p-ready"),
                pack = CourseTopicPack("p-ready", "s", "", drill = readyDrill),
            ),
            CourseTopicEntry(
                topicId = "p-never", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = 1, title = "未生成考点", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false, sources = src("p-never"),
                pack = null,
            ),
            CourseTopicEntry(
                topicId = "p-dropped", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = 2, title = "核对丢弃考点", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false, sources = src("p-dropped"),
                pack = CourseTopicPack("p-dropped", "s", "", drill = droppedDrill),
            ),
            CourseTopicEntry(
                topicId = "p-legacy-pack", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = 3, title = "旧包未知考点", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false, sources = src("p-legacy-pack"),
                pack = null, hasUnreadableLegacyPack = true,
            ),
            CourseTopicEntry(
                topicId = "p-legacy-drill", collectionId = "course", weekLabel = CourseExamPoints.LABEL,
                weekNum = null, ord = 4, title = "旧空钻未知考点", examStatus = CourseTopicStatus.EXAMINABLE,
                userLocked = false, sources = src("p-legacy-drill"),
                pack = CourseTopicPack("p-legacy-drill", "s", "", drill = legacyEmptyDrill),
            ),
        )
        val detail = CourseDetailSnapshot("course", "微观经济学", CourseExamProfile(examEnabled = true), emptyList(), points, emptyList(), emptyList())
        val practiced = mutableListOf<String>()
        val generated = mutableListOf<String>()

        runSkikoComposeUiTest(size = Size(920f, 940f)) {
            setContent {
                CoachTheme(false) {
                    Surface(modifier = Modifier.padding(16.dp)) {
                        CourseExamPointMap(
                            detail = detail,
                            onRealign = {},
                            onPractice = { practiced += it.topicId },
                            onGenerateExamDrills = {},
                            drillProgress = null,
                            onGenerateExamPointDrill = { generated += it.topicId },
                        )
                    }
                }
            }
            waitForIdle()
            // 1. HAS_QUESTIONS shows verified count, no read-first/generate buttons
            onNodeWithTag("exam-map-status-p-ready", useUnmergedTree = true).assertTextContains("3 道单选")
            onNodeWithTag("exam-map-read-p-ready", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("exam-map-generate-p-ready", useUnmergedTree = true).assertDoesNotExist()

            // 2. NEVER_GENERATED shows 还没出题 + 先读这一节 + 生成题目
            onNodeWithTag("exam-map-status-p-never", useUnmergedTree = true).assertTextContains("还没出题")
            onNodeWithTag("exam-map-read-p-never").assertIsDisplayed().assertTextContains("先读这一节")
            onNodeWithTag("exam-map-generate-p-never").assertTextContains("生成题目")

            // 3. DROPPED_OR_FAILED shows rejection reason + 先读这一节 + 重试出题
            onNodeWithTag("exam-map-status-p-dropped", useUnmergedTree = true).assertTextContains("核对全部拒掉", substring = true)
            onNodeWithTag("exam-map-read-p-dropped").assertIsDisplayed().assertTextContains("先读这一节")
            onNodeWithTag("exam-map-generate-p-dropped").assertTextContains("重试出题")

            // 4. UNKNOWN_LEGACY (both unreadable legacy pack & empty legacy drill) shows 暂无题 + 先读这一节
            onNodeWithTag("exam-map-status-p-legacy-pack", useUnmergedTree = true).assertTextContains("暂无题")
            onNodeWithTag("exam-map-read-p-legacy-pack").assertIsDisplayed().assertTextContains("先读这一节")
            onNodeWithTag("exam-map-status-p-legacy-drill", useUnmergedTree = true).assertTextContains("暂无题")
            onNodeWithTag("exam-map-read-p-legacy-drill").assertIsDisplayed().assertTextContains("先读这一节")

            onNodeWithTag("exam-map-read-p-legacy-pack").performClick()
            onNodeWithTag("exam-map-generate-p-never").performClick()
            onNodeWithTag("exam-map-generate-p-dropped").performClick()
            assertEquals(listOf("p-legacy-pack"), practiced)
            assertEquals(listOf("p-never", "p-dropped"), generated)
        }

        // In-flight single-point state disables both that point's button and the bulk button
        runSkikoComposeUiTest(size = Size(920f, 940f)) {
            setContent {
                CoachTheme(false) {
                    Surface(modifier = Modifier.padding(16.dp)) {
                        CourseExamPointMap(
                            detail = detail,
                            onRealign = {},
                            onPractice = {},
                            onGenerateExamDrills = {},
                            drillProgress = null,
                            onGenerateExamPointDrill = {},
                            activeDrillTopicIds = setOf("p-never"),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("exam-map-generate-p-never")
                .assertTextContains("正在出题…")
                .assertIsNotEnabled()
            onNodeWithTag("exam-point-drill-generate").assertIsNotEnabled()
        }
    }
}
