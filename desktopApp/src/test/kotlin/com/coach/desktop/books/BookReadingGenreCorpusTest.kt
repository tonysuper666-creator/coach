package com.coach.desktop.books

import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

@RunWith(Parameterized::class)
class BookReadingGenreCorpusTest(
    private val relativeFile: String,
    private val genre: String,
    private val focus: String,
) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun books() = listOf(
            Triple("papers/qg-elkins2023-useful-questions", "论文", "有用性"),
            Triple("papers/qg-elkins2024-teachers-bloom", "论文", "教师"),
            Triple("papers/qg-scaria2024-bloom-levels", "论文", "层级"),
            Triple("papers/qg-nguyen2025-qg-sms", "论文", "学生模型"),
            Triple("papers/qg-isley2025-ai-exams-field-study", "论文", "实地研究"),
            Triple("papers/qg-tomikawa2025-difficulty-mcq", "论文", "难度"),
            Triple("fiction/pride-and-prejudice", "小说", "人物关系"),
            Triple("fiction/moby-dick", "小说", "捕鲸"),
            Triple("fiction/sherlock-holmes-adventures", "小说", "线索"),
            Triple("nonfiction/seneca-dialogues", "对话", "回应"),
            Triple("nonfiction/emerson-essays-first-series", "散文", "例子"),
            Triple("chinese/lunyu", "语录", "谁在说"),
        ).map { (dir, genre, focus) ->
            val extension = when (dir.substringBefore('/')) {
                "papers" -> "pdf"
                "chinese" -> "txt"
                else -> "epub"
            }
            arrayOf("$dir/" + dir.substringAfter('/') + ".$extension", genre, focus)
        }
    }

    @Test
    fun bothRecommendationsUseTheImportedBookAndRefreshUnlockedPreferences() {
        val corpus = Path.of(System.getenv("COACH_PUBLIC_CORPUS") ?: "D:/agent/materials/public-corpus")
        assumeTrue("Public corpus is optional on other hosts", Files.isDirectory(corpus))
        val dir = Files.createTempDirectory("reading-genre-")
        try {
            val library = TextbookLibrary(dir)
            val book = library.importBook(corpus.resolve(relativeFile))
            val signals = ReadingMethodSignalsReader.fromBook(book)
            val choice = ReadingMethodSelector.choose(signals)
            assertEquals(ReadingMethod.DURING, choice.method)
            assertContains(choice.reason, genre)
            assertContains(choice.reason, focus)
            assertContains(choice.reason, book.title)

            val fresh = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(choice.reason, fresh.defaultReason)
            val old = fresh.copy(mode = BookStudyMode.PROBLEM_DRIVEN, defaultReason = "旧教材理由")
            StudyModeStore.save(library, old)
            val reopened = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(fresh.mode, reopened.mode)
            assertEquals(fresh.detailLevel, reopened.detailLevel)
            assertEquals(choice.reason, reopened.defaultReason)

            StudyModeStore.save(library, old.copy(userLocked = true))
            val locked = StudyModeStore.loadOrResolve(library, book.id)
            assertEquals(old.mode, locked.mode)
            assertEquals(old.defaultReason, locked.defaultReason)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
