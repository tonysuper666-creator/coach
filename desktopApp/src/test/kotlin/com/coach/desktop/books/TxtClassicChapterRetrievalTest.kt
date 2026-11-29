package com.coach.desktop.books

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TON-2008：TXT 古籍的卦名/章名多是单字（乾、坤），正文里也不写「乾卦」二字。
 * 库提问要能按章名找回每一卦、每一章，而不是只找到书末顺带提到「乾卦」的那一页。
 * 夹具全是自写短句，不含任何原书段落。
 */
class TxtClassicChapterRetrievalTest {
    private val names = listOf("乾", "坤", "屯", "比", "同人", "未濟")

    private fun marker(name: String) = "${name}章標記：此章自擬短句，專供測試。"

    private fun fixture(): String = buildString {
        append("# 試易\n\n")
        for (name in names) {
            append("## ").append(name).append("\n\n")
            append(marker(name)).append("\n\n")
            // 自写填充句，撑出多页，让后面的章落在较后的页上。
            repeat(90) { i -> append("君子觀象第${i + 1}則，靜心自修，不急不躁。\n") }
            append("\n")
        }
        append("## 說卦\n\n")
        append("說卦標記：古人以乾卦比天，以坤卦比地，此句為自擬。\n")
    }

    private fun <T> withBook(block: (TextbookLibrary, Textbook) -> T): T {
        val root = Files.createTempDirectory("coach-ton2008-txt-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val file = root.resolve("shiyi.txt").also { Files.writeString(it, fixture()) }
            val book = library.importBook(file)
            return block(library, book)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun ask(library: TextbookLibrary, book: Textbook, question: String) = CollectionQaRetriever.retrieve(
        library,
        CollectionQaVirtualCollections.READ_LIBRARY_ID,
        question,
        currentBookId = book.id,
    )

    @Test
    fun singleCharacterHexagramTitlesReachTheirOwnChapter() = withBook { library, book ->
        assertEquals("txt", book.format)
        val titles = book.chapterSpans.map { it.title }
        assertTrue(names.all { it in titles }, "TXT 章名应识别为章：$titles")
        assertTrue(book.chapterSpans.first { it.title == "未濟" }.firstPage > 1, "夹具应让后面的章落在后页")

        for (name in listOf("乾", "坤")) {
            val bundle = ask(library, book, "${name}卦讲的是什么？")
            assertTrue(bundle.blocks.isNotEmpty(), "${name}卦不应检索到 0 段")
            assertTrue(
                bundle.blocks.any { marker(name) in it.text },
                "${name}卦应找回本章正文：${bundle.blocks.map { it.page to it.text.take(20) }}",
            )
        }
        val both = ask(library, book, "乾卦和坤卦有什么不同？")
        assertTrue(both.blocks.any { marker("乾") in it.text }, "合问应找回乾章")
        assertTrue(both.blocks.any { marker("坤") in it.text }, "合问应找回坤章")
    }

    @Test
    fun lateChapterIsReachableWithoutPagingToTheEnd() = withBook { library, book ->
        // 刚导入、没翻过页：非小说不设阅读边界，最后几章也要能问到。
        val bundle = ask(library, book, "未濟卦讲的是什么？")
        assertTrue(bundle.blocks.any { marker("未濟") in it.text }, "未翻到的后段章节也应进检索")
        assertEquals(0, bundle.unreadPagesFilteredOut)
    }

    @Test
    fun localZhouyiTxtReachesQianAndKunChaptersWhenPresent() {
        val home = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
        val corpus = System.getenv("COACH_PUBLIC_CORPUS")?.let { java.nio.file.Path.of(it) }
            ?: java.nio.file.Path.of(home, "Coach/materials/public-corpus")
        val source = corpus.resolve("chinese/zhouyi/zhouyi.txt")
        org.junit.Assume.assumeTrue("local zhouyi corpus not present", Files.isRegularFile(source))
        val root = Files.createTempDirectory("coach-ton2008-zhouyi-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val book = library.importBook(source)
            for (name in listOf("乾", "坤")) {
                val span = book.chapterSpans.first { it.title == name }
                for (question in listOf("${name}卦讲的是什么？", "乾卦和坤卦有什么不同？")) {
                    val bundle = ask(library, book, question)
                    assertTrue(
                        bundle.blocks.any { it.page in span.firstPage..span.lastPage },
                        "$question 应检索到${name}章 p${span.firstPage}-${span.lastPage}，实得 ${bundle.blocks.map { it.page }}",
                    )
                }
            }
            val last = book.chapterSpans.first { it.title == "未濟" }
            val late = ask(library, book, "未濟卦讲的是什么？")
            assertTrue(late.blocks.any { it.page in last.firstPage..last.lastPage }, "未翻到的末卦也应进检索")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun singleCharacterTitlesNeedTheHexagramSuffix() {
        val chapters = listOf(
            BookChapterSpan("a", "乾", 1, 1, emptyList()),
            BookChapterSpan("b", "比", 2, 2, emptyList()),
        )
        val pages = mapOf(1 to marker("乾"), 2 to marker("比"))
        val hits = CollectionQaRetriever.namedChapterExcerpts(chapters, "比较一下乾卦的说法", listOf("乾卦", "说法")) { pages[it] }
        assertEquals(listOf(1), hits.map { it.page }, "「比较」里的比不是在点名比卦")
    }
}
