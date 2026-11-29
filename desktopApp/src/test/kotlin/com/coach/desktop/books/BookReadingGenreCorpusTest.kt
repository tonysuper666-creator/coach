package com.coach.desktop.books

import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(Parameterized::class)
class BookReadingGenreCorpusTest(
    private val relativeFile: String,
    private val genre: String,
    private val focus: String,
    private val expectedStudyModeWire: String,
    private val expectedDetailWire: String,
    private val expectFormulaSignal: Boolean?,
) {
    companion object {
        internal fun resolveCorpusRoot(): Path {
            System.getenv("COACH_PUBLIC_CORPUS")?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
            val winbox = Path.of("D:/agent/materials/public-corpus")
            if (Files.isDirectory(winbox)) return winbox
            val home = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home").orEmpty()
            return Path.of(home, "Coach/materials/public-corpus")
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun books() = listOf(
            arrayOf<Any?>(
                "papers/qg-elkins2023-useful-questions/qg-elkins2023-useful-questions.pdf",
                "论文",
                "有用性",
                "QUESTION_DRIVEN",
                "BRIEF",
                false,
            ),
            arrayOf<Any?>(
                "papers/qg-elkins2024-teachers-bloom/qg-elkins2024-teachers-bloom.pdf",
                "论文",
                "教师",
                "QUESTION_DRIVEN",
                "BRIEF",
                false,
            ),
            arrayOf<Any?>(
                "papers/qg-scaria2024-bloom-levels/qg-scaria2024-bloom-levels.pdf",
                "论文",
                "层级",
                "QUESTION_DRIVEN",
                "BRIEF",
                false,
            ),
            arrayOf<Any?>(
                "papers/qg-nguyen2025-qg-sms/qg-nguyen2025-qg-sms.pdf",
                "论文",
                "学生模型",
                "QUESTION_DRIVEN",
                "BRIEF",
                true,
            ),
            arrayOf<Any?>(
                "papers/qg-isley2025-ai-exams-field-study/qg-isley2025-ai-exams-field-study.pdf",
                "论文",
                "实地研究",
                "QUESTION_DRIVEN",
                "BRIEF",
                true,
            ),
            arrayOf<Any?>(
                "papers/qg-tomikawa2025-difficulty-mcq/qg-tomikawa2025-difficulty-mcq.pdf",
                "论文",
                "难度",
                "QUESTION_DRIVEN",
                "BRIEF",
                true,
            ),
            arrayOf<Any?>(
                "odd-formats/heavy-header-footer-plos/heavy-header-footer-plos.pdf",
                "论文",
                "问卷",
                "QUESTION_DRIVEN",
                "BRIEF",
                false,
            ),
            arrayOf<Any?>(
                "odd-formats/two-column-frontiers/two-column-frontiers.pdf",
                "论文",
                "检索行为",
                "QUESTION_DRIVEN",
                "BRIEF",
                false,
            ),
            arrayOf<Any?>(
                "odd-formats/double-spaced-shoulder-wfs/double-spaced-shoulder-wfs.pdf",
                "论文",
                "仿真",
                "QUESTION_DRIVEN",
                "BRIEF",
                true,
            ),
            arrayOf<Any?>(
                "nonfiction/meditations/meditations.epub",
                "古典哲学",
                "12 卷",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "odd-formats/endnotes-epub-meditations-long/endnotes-epub-meditations-long.epub",
                "古典哲学",
                "12 卷",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "fiction/pride-and-prejudice/pride-and-prejudice.epub",
                "小说",
                "人物关系",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "fiction/moby-dick/moby-dick.epub",
                "小说",
                "捕鲸",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "fiction/sherlock-holmes-adventures/sherlock-holmes-adventures.epub",
                "小说",
                "线索",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/seneca-dialogues/seneca-dialogues.epub",
                "对话",
                "回应",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/emerson-essays-first-series/emerson-essays-first-series.epub",
                "散文",
                "例子",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "chinese/lunyu/lunyu.txt",
                "语录",
                "谁在说",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/plato-republic/plato-republic.epub",
                "古典哲学对话",
                "争论",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/leviathan/leviathan.epub",
                "古典哲学论著",
                "核心命题",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/the-prince/the-prince.epub",
                "古典哲学论著",
                "核心命题",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
            arrayOf<Any?>(
                "nonfiction/on-liberty/on-liberty.epub",
                "古典哲学论著",
                "核心命题",
                "READ_THROUGH",
                "ORIGINAL_ONLY",
                false,
            ),
        )
    }

    @Test
    fun bothRecommendationsUseTheImportedBookAndRefreshUnlockedPreferences() {
        val corpus = resolveCorpusRoot()
        assumeTrue("Public corpus is optional on other hosts", Files.isDirectory(corpus))
        val expectedStudyMode = BookStudyMode.fromWire(expectedStudyModeWire)
        val expectedDetail = ExplainDetailLevel.fromWire(expectedDetailWire)
        val dir = Files.createTempDirectory("reading-genre-")
        try {
            val library = TextbookLibrary(dir, lazyPdfExtras = true, todayCardEnabled = false)
            val book = library.importBook(corpus.resolve(relativeFile))
            val signals = ReadingMethodSignalsReader.fromBook(book)
            val choice = ReadingMethodSelector.choose(signals)
            assertEquals(ReadingMethod.DURING, choice.method)
            assertContains(choice.reason, genre)
            assertContains(choice.reason, focus)
            assertContains(choice.reason, book.title)
            assertFalse("英文专业教材" in choice.reason, choice.reason)
            assertFalse("则短篇" in choice.reason, choice.reason)
            assertFalse("有公式" in choice.reason, choice.reason)
            when (expectFormulaSignal) {
                true -> assertTrue(
                    signals.formulaMarks >= ReadingMethodSelector.FORMULA_MARKS_FOR_TEXTBOOK,
                    "$relativeFile expected formulaMarks >= 4, got ${signals.formulaMarks}",
                )
                false -> assertTrue(
                    signals.formulaMarks < ReadingMethodSelector.FORMULA_MARKS_FOR_TEXTBOOK,
                    "$relativeFile expected formulaMarks < 4, got ${signals.formulaMarks}",
                )
                null -> Unit
            }

            val fresh = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(expectedStudyMode, fresh.mode, "$relativeFile study mode")
            assertEquals(expectedDetail, fresh.detailLevel, "$relativeFile detail level")
            assertEquals(choice.reason, fresh.defaultReason)
            assertFalse("英文专业教材" in fresh.defaultReason)

            val old = fresh.copy(mode = BookStudyMode.PROBLEM_DRIVEN, defaultReason = "英文专业教材，默认逐节精读配中英对照。")
            StudyModeStore.save(library, old)
            val reopened = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(fresh.mode, reopened.mode)
            assertEquals(fresh.detailLevel, reopened.detailLevel)
            assertEquals(choice.reason, reopened.defaultReason)

            StudyModeStore.save(library, old.copy(userLocked = true))
            val locked = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(old.mode, locked.mode)
            assertEquals(old.defaultReason, locked.defaultReason)
            assertTrue(locked.userLocked)

            val lockedMethod = ReadingMethodBookState.resolve(null, signals).switched(ReadingMethod.BEFORE)
            val reloadedMethod = ReadingMethodBookState.resolve(lockedMethod, signals)
            assertEquals(ReadingMethod.BEFORE, reloadedMethod.active)
            assertTrue(reloadedMethod.userLocked)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
