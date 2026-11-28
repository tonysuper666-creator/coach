package com.coach.desktop.books

import java.io.File
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Run against the public sweep corpus by setting COACH_MAP_PUBLIC_CORPUS. */
@RunWith(Parameterized::class)
class PublicCorpusNavigationTest(private val slug: String, private val expectedChapters: Int) {
    @get:Rule val temp = TemporaryFolder()

    @Test fun persistedReaderOutlineAndMapUseTheSameChapters() {
        val root = System.getenv("COACH_MAP_PUBLIC_CORPUS")
        assumeNotNull(root)
        val file = File(root).walkTopDown().maxDepth(3).single {
            it.parentFile.name == slug && if (slug == "zhouyi") it.extension == "txt" else it.extension in setOf("epub", "pdf")
        }
        val library = TextbookLibrary(temp.newFolder().toPath(), streamPdfExtras = true, lazyPdfExtras = true)
        val staged = library.stageBookImportTier0(file.toPath()).book
        library.indexBookTier1(staged.id)
        val book = library.book(staged.id)
        val nodes = book.tocNodes.filter { it.kind in setOf(TocNodeKind.CHAPTER, TocNodeKind.APPENDIX) }
        val request = BookMapWire.buildBatchRequest(book)
        val wire = request.payload.getValue("chapters").jsonArray
        assertEquals(expectedChapters, nodes.size)
        assertEquals(nodes.map { it.id }, wire.map { it.jsonObject.getValue("chapterId").jsonPrimitive.content })
        val citationCounts = wire.map { it.jsonObject.getValue("refs").jsonArray.size }
        if (slug == "zhouyi") {
            // Some short hexagram and commentary passages have no sentence-length citation candidate.
            assertTrue(citationCounts.any { it > 0 })
        } else {
            assertTrue(citationCounts.all { it > 0 })
        }
        when (slug) {
            "pride-and-prejudice" ->
                assertEquals((1..61).map(::roman), nodes.map { it.numberLabel })
            "moby-dick" ->
                assertEquals((1..135).map(Int::toString), nodes.map { it.numberLabel })
            "sherlock-holmes-adventures", "emerson-essays-first-series" ->
                assertEquals((1..12).map(::roman), nodes.map { it.numberLabel })
            "qg-elkins2023-useful-questions" -> assertEquals(listOf(1, 2, 2, 4), nodes.map { it.startPage })
            "qg-elkins2024-teachers-bloom" -> assertEquals((1..7).map(Int::toString), nodes.map { it.numberLabel })
            "qg-scaria2024-bloom-levels" -> assertEquals(listOf(1, 4, 7, 12), nodes.map { it.startPage })
            "qg-nguyen2025-qg-sms" -> {
                assertEquals(TocNodeKind.APPENDIX, nodes.last().kind)
                assertEquals(12, nodes.last().startPage)
            }
            "qg-isley2025-ai-exams-field-study" ->
                assertEquals(listOf("Introduction", "Related Work", "Methodology", "Evaluation", "Discussion", "Appendix"),
                    nodes.map { it.title })
            "qg-tomikawa2025-difficulty-mcq" ->
                assertEquals(listOf("I", "II", "III", "IV", "V", "APPENDIX"), nodes.map { it.title.substringBefore(' ').trimEnd('.') })
            "plato-republic" -> {
                assertEquals((1..10).map(::roman), nodes.map { it.numberLabel })
                assertEquals(nodes.first().startPage, book.bodyStart.importPage)
            }
            "leviathan" -> {
                val chapter = nodes.single { it.numberLabel == "XVIII" }
                assertEquals(11, book.tocNodes.count { it.kind == TocNodeKind.SECTION &&
                    it.parentId == chapter.id && it.title.matches(Regex("""\d+\. .+""")) })
            }
            "zhouyi" -> {
                val upper = nodes.single { it.title == "繫辭上" }
                assertEquals(12, book.tocNodes.count { it.kind == TocNodeKind.SECTION && it.parentId == upper.id })
            }
        }
    }

    private fun roman(value: Int): String {
        val tens = listOf("", "X", "XX", "XXX", "XL", "L", "LX")
        val units = listOf("", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX")
        return tens[value / 10] + units[value % 10]
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun books(): List<Array<Any>> = listOf(
            arrayOf("qg-elkins2023-useful-questions", 4),
            arrayOf("qg-elkins2024-teachers-bloom", 7),
            arrayOf("qg-scaria2024-bloom-levels", 4),
            arrayOf("qg-nguyen2025-qg-sms", 8),
            arrayOf("qg-isley2025-ai-exams-field-study", 6),
            arrayOf("qg-tomikawa2025-difficulty-mcq", 6),
            arrayOf("pride-and-prejudice", 61),
            arrayOf("moby-dick", 135),
            arrayOf("sherlock-holmes-adventures", 12),
            arrayOf("emerson-essays-first-series", 12),
            arrayOf("plato-republic", 10),
            arrayOf("leviathan", 47),
            arrayOf("zhouyi", 73),
        )
    }
}
