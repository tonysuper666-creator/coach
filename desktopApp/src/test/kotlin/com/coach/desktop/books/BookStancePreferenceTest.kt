package com.coach.desktop.books

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.coach.protocol.BookStance
import com.coach.ui.CoachTheme
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BookStancePreferenceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun changeCloseAndReopenThePanel() {
        val root = folder.root.toPath()
        val source = Files.writeString(root.resolve("观测笔记.md"), "# 第一章 记录\n\n每隔五分钟记录一次气温。")
        val shots = System.getenv("COACH_STANCE_SHOTS")?.let { Files.createDirectories(Path.of(it)) }
        for (dark in listOf(false, true)) {
            val library = TextbookLibrary(root.resolve("library-$dark"))
            val book = library.importBook(source)
            val chapter = ChapterCompanionGrouping.groupForSection(book, 0)
            runSkikoComposeUiTest(size = Size(540f, 350f), density = Density(1f)) {
                var draft by mutableStateOf(ChapterPracticeDraft())
                setContent {
                    CoachTheme(dark) {
                        Surface {
                            Column {
                                ReadingMethodPanel(book, chapter, draft, true, library,
                                    onDraftChange = { draft = it }, onJumpPage = {}, onCommitChoice = { _, _, _, _ -> })
                            }
                        }
                    }
                }
                fun capture(state: String) {
                    if (shots == null) return
                    val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!
                    Files.write(shots.resolve((if (dark) "dark" else "light") + "-$state.png"), png.bytes)
                }
                onNodeWithTag("reading-method-expand").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("book-stance-life").fetchSemanticsNodes().isNotEmpty() }
                capture("auto")
                onNodeWithTag("book-stance-life").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { BookStanceLocks.read(library, book) == BookStance.LIFE }
                onNodeWithTag("reading-method-collapse").performScrollTo().performClick()
                assertTrue(onAllNodesWithTag("book-stance-life").fetchSemanticsNodes().isEmpty())
                onNodeWithTag("reading-method-expand").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("book-stance-life").fetchSemanticsNodes().isNotEmpty() }
                capture("locked")
                assertEquals(BookStance.LIFE, (BookStanceSources.forLibrary(library).resolve(book) as BookStanceResolution.Determined).defaultStance)
            }
        }
    }
}
