package com.coach.desktop.regression

import com.coach.desktop.books.Explanation
import com.coach.desktop.books.beginBookQuestion
import com.coach.desktop.books.finishBookQuestion
import com.coach.desktop.books.TextbookLibrary
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * TON-1848: a companion answer is restored after the library is closed and reopened.
 * Before the ask table exists, the reopened answer is missing.
 */
class R1848AskSurvivesRestartTest {
    @Test
    fun answerSurvivesClosingTheLibrary() {
        val root = Files.createTempDirectory("coach-r1848-ask-")
        try {
            val directory = root.resolve("library")
            val library = TextbookLibrary(directory)
            val book = library.importBook(
                root.resolve("page.md").also {
                    Files.writeString(it, "# Chapter 1 Opening\n\nThe sentence under discussion stays on the page.\n")
                },
            )
            val block = book.sourceBlocks().first { it.text.contains("sentence under discussion") }
            val answer = "ANSWER_TOKEN_1848"
            val attempt = library.beginBookQuestion(book.id, "thread-1848", block, "Chapter 1", "why this sentence", listOf(block))
            library.finishBookQuestion(attempt, Explanation(answer, emptyList(), 12L))
            val reopened = TextbookLibrary(directory)
            val restored = reopened.loadLatestAskThread(book.id)?.turns?.single()?.explanation?.text
            assertEquals(answer, restored)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
