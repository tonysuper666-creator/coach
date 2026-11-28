package com.coach.desktop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.coach.desktop.books.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TON-1985 (不打扰): with two or more courses the home still shows 「继续」 and the shelf on the first screen of a
 * 1360×820 window. The courses collapse into one row instead of one card each.
 */
@OptIn(ExperimentalTestApi::class)
class HomeFirstScreenTwoCoursesTest {
    private fun ComposeUiTest.ready(c: TextbookController, condition: (LibraryUi) -> Boolean) {
        waitUntil(timeoutMillis = 20_000) { !c.state.value.busy && condition(c.state.value) }
        assertNull(c.state.value.error)
        waitForIdle()
    }

    @Test
    fun twoCoursesCollapseToOneRowAndTheShelfStaysOnTheFirstScreen() {
        val root = Files.createTempDirectory("coach-ton1985-first-screen-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
            fun book(name: String) = root.resolve("$name.md").also {
                Files.writeString(it, "# $name\n\nA short synthetic note about $name.\n\nA second paragraph so the page is a body page.")
            }.let { library.stageBookImport(it).book }
            val courseBooks = listOf(book("astronomy-textbook"), book("economics-textbook"))
            val shelfBooks = listOf(book("loose-one"), book("loose-two"), book("loose-three"))
            val courseIds = library.withCourseDatabase { db ->
                listOf(
                    CourseStore.createCourse(db, "AuditA", CourseExamProfile(examEnabled = true, examDate = "2026-12-20"), listOf(courseBooks[0].id)).first,
                    CourseStore.createCourse(db, "AuditB", CourseExamProfile(examEnabled = true, examDate = "2027-01-15"), listOf(courseBooks[1].id)).first,
                )
            }
            val c = TextbookController(library)

            // Window content area of a 1360×820 window (the title bar takes about 45 px).
            runSkikoComposeUiTest(size = Size(1360f, 775f), density = Density(1f)) {
                setContent { WindowsTextbookHost(c) { null } }
                ready(c) { it.initialized && it.collections.size == 2 && it.catalog.size == 5 }

                onNodeWithTag("home-read").assertIsDisplayed()
                onNodeWithTag("home-course-strip").assertIsDisplayed()
                for (id in courseIds) onNodeWithTag("collection-$id").assertIsDisplayed()
                onNodeWithTag("home-section-reading").assertIsDisplayed()
                val shelfTags = shelfBooks.map { "book-${it.id}" }.toSet()
                val shown = onAllNodes(SemanticsMatcher("a loose book card") {
                    it.config.getOrNull(SemanticsProperties.TestTag) in shelfTags
                }).fetchSemanticsNodes().filter { node ->
                    node.boundsInRoot.top >= 0f && node.boundsInRoot.bottom <= 775f
                }
                assertTrue(shown.isNotEmpty(), "at least one shelf book must be fully on the first screen")

                // A course is still one click away from the row.
                onNodeWithTag("collection-${courseIds[0]}").performClick()
                ready(c) { it.activeCourseId == courseIds[0] }
                assertEquals(courseIds[0], c.state.value.activeCourseId)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
