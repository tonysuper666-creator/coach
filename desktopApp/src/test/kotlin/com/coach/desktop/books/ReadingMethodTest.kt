package com.coach.desktop.books

import org.junit.Assume.assumeTrue
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadingMethodTest {
    @Test
    fun aPaperAboutExercisesKeepsItsResearchReadingAdvice() {
        val book = Textbook(
            id = "research",
            title = "Evaluating Practice Sets",
            format = "pdf",
            pages = listOf(BookPage(1, "Abstract\nWe evaluate an exercise corpus.\nExercises\na=b=c=d=e")),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertTrue(signals.exerciseSections > 0)
        assertTrue(signals.formulaMarks >= ReadingMethodSelector.FORMULA_MARKS_FOR_TEXTBOOK)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertTrue(choice.reason.contains("论文"))
        assertEquals(ReadingMethod.AFTER, ReadingMethodSelector.choose(signals.copy(forReview = true)).method)
    }

    @Test
    fun lengthAndIncidentalEnglishWordsDoNotEstablishGenre() {
        val book = Textbook(
            id = "unknown",
            title = "Collected Writings",
            format = "epub",
            pages = listOf(BookPage(1, "An introduction to abstract art and its history.")),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book).copy(pageCount = 200, chapterCount = 10)
        assertEquals(null, signals.genre)
        assertFalse("每章一个论点" in ReadingMethodSelector.choose(signals).reason)
    }

    @Test
    fun tenBookBaselinePicksTheMethodAReaderWouldExpect() {
        val argument = "这是按章展开的论述，没有成套习题，读到一节就停下来，用自己的话说。"
        val literature = "这是文学作品，读到一节就停一下，用自己的话说刚刚读到的意思。"
        val formula = "这本有公式，但没有章末习题，先不按先做后讲，读到一节停下来用自己的话说。"
        val generic = "这本看不出成套的习题和公式，读到一节就停下来，用自己的话说。"
        val textbook = "这本书有习题，也有公式，先做几道再读，读完对照。"
        val cases = listOf(
            Case("Health-Economics-620p.pdf", sig(exercise = 23, formula = 72, chapters = 24, pages = 620, format = "pdf"), ReadingMethod.BEFORE, textbook),
            Case("Wealth-of-Nations-Smith.epub", sig(chapters = 32, pages = 590, format = "epub", argument = 1), ReadingMethod.DURING, argument),
            Case("Nahan-LuXun.epub", sig(chapters = 14, pages = 35, format = "epub", literature = 1), ReadingMethod.DURING, literature),
            Case("Principle-of-Population-Malthus.epub", sig(chapters = 19, pages = 88, format = "epub", argument = 1), ReadingMethod.DURING, argument),
            Case("Principles-of-Political-Economy-Ricardo.epub", sig(chapters = 31, pages = 178, format = "epub", formula = 8), ReadingMethod.DURING, formula),
            Case("Nahan-LuXun-utf8.txt", sig(chapters = 9, pages = 33, format = "txt"), ReadingMethod.DURING, literature),
            Case("P5-Nahan-GBK.txt", sig(chapters = 0, pages = 21, format = "txt"), ReadingMethod.DURING, literature),
            Case("ECNM10119-Week1-Lecture-Slides.pdf", sig(chapters = 1, pages = 60, format = "pdf"), ReadingMethod.DURING, generic),
            Case("P5-scanned-Nahan-24p.pdf", sig(chapters = 0, pages = 24, format = "pdf"), ReadingMethod.DURING, generic),
            Case("Outline-of-Science-Vol1-illustrated.epub", sig(chapters = 8, pages = 409, format = "epub"), ReadingMethod.DURING, argument),
        )
        assertEquals(10, cases.size)
        cases.forEach { item ->
            val choice = ReadingMethodSelector.choose(item.signals)
            assertEquals(item.method, choice.method, item.file)
            assertEquals(item.reason, choice.reason, item.file)
        }
        val reread = ReadingMethodSelector.choose(cases.first().signals.copy(alreadyRead = true))
        assertEquals(ReadingMethod.AFTER, reread.method)
        assertEquals("你标了读过了，这一遍先回忆要点再做题，错的地方回书看。", reread.reason)
        val review = ReadingMethodSelector.choose(ReadingMethodSignals(forReview = true))
        assertEquals("这本是拿来复习的，先回忆要点再做题，错的地方回书看。", review.reason)
    }

    @Test
    fun manualSwitchKeepsTheOtherMethodAndRoundTrips() {
        val started = ReadingMethodBookState(
            active = ReadingMethod.BEFORE,
            userLocked = false,
            reason = "auto",
            alreadyRead = false,
            forReview = false,
        ).withProgress("ch1", ReadingMethod.BEFORE, ChapterMethodProgress(step = "READ", answers = mapOf("q1" to "A")))
        val switched = started.switched(ReadingMethod.DURING)
        assertEquals(ReadingMethod.DURING, switched.active)
        assertTrue(switched.userLocked)
        assertEquals("A", switched.progress("ch1", ReadingMethod.BEFORE).answers["q1"])
        assertEquals("READ", switched.progress("ch1", ReadingMethod.DURING).step)
        val restored = ReadingMethodBookState.decode(switched.encode())
        assertEquals(ReadingMethod.DURING, restored?.active)
        assertEquals("A", restored?.progress("ch1", ReadingMethod.BEFORE)?.answers?.get("q1"))
        val locked = ReadingMethodBookState.resolve(
            restored,
            ReadingMethodSignals(exerciseSections = 4, formulaMarks = 8),
        )
        assertEquals(ReadingMethod.DURING, locked.active)
        val again = switched.switched(ReadingMethod.AFTER).switched(ReadingMethod.BEFORE)
        assertEquals(ReadingMethod.BEFORE, again.active)
        assertEquals("A", again.progress("ch1", ReadingMethod.BEFORE).answers["q1"])
    }

    @Test
    fun absorbKeepsDiskProgressTheSessionHasNotTouched() {
        val memory = ReadingMethodBookState(ReadingMethod.BEFORE, true, "locked", false, false)
            .withProgress("a", ReadingMethod.BEFORE, ChapterMethodProgress("READ", answers = mapOf("q" to "A")))
        val disk = ReadingMethodBookState(ReadingMethod.DURING, false, "old", false, false)
            .withProgress("b", ReadingMethod.DURING, ChapterMethodProgress("PAUSE", sectionIndex = 1))
        val merged = memory.absorb(disk)
        assertEquals("A", merged.progress("a", ReadingMethod.BEFORE).answers["q"])
        assertEquals(1, merged.progress("b", ReadingMethod.DURING).sectionIndex)
        assertEquals(ReadingMethod.BEFORE, merged.active)
    }

    @Test
    fun flowsAdvanceOnlyWhenTheStepIsDoneAndReturnWrongItems() {
        val plan = ReadingChapterPlan(
            "ch",
            "章",
            listOf(ReadingSectionRef("s1", "第一节", 2), ReadingSectionRef("s2", "第二节", 3)),
        )
        val pretest = ReadingMethodFlow.beforeChecks(plan, emptyList())
        assertTrue(pretest.size in 3..5)
        var before = ChapterMethodProgress("PRETEST")
        assertEquals("PRETEST", ReadingMethodFlow.finishBeforePretest(before, pretest).step)
        pretest.forEach { before = ReadingMethodFlow.recordAnswer(before, it.id, "一句") }
        before = ReadingMethodFlow.finishBeforePretest(before, pretest)
        assertEquals("READ", before.step)
        assertEquals("DONE", ReadingMethodFlow.finishBeforeCompare(ReadingMethodFlow.finishBeforeRead(before)).step)

        val graded = (1..4).map {
            ReadingCheck("g$it", "题$it", ownWords = false, options = listOf("甲", "乙"), correct = "甲")
        }
        assertEquals(4, ReadingMethodFlow.beforeChecks(plan, graded).size)

        var during = ChapterMethodProgress("READ")
        during = ReadingMethodFlow.finishDuringPause(ReadingMethodFlow.finishDuringRead(during), 2)
        assertEquals("READ", during.step)
        assertEquals(1, during.sectionIndex)
        during = ReadingMethodFlow.finishDuringPause(ReadingMethodFlow.finishDuringRead(during), 2)
        assertEquals("DONE", during.step)
        assertEquals("pause-s2", ReadingMethodFlow.duringCheck(plan.sections[1], emptyList()).id)

        var after = ChapterMethodProgress("RECALL")
        assertEquals("RECALL", ReadingMethodFlow.finishRecall(after).step)
        after = ReadingMethodFlow.finishRecall(after.copy(recall = "要点"))
        assertEquals("QUIZ", after.step)
        val quiz = listOf(
            ReadingCheck("g", "题", ownWords = false, options = listOf("对", "错"), correct = "对", page = 4),
            ReadingCheck("o", "说", ownWords = true, page = 5),
        )
        after = ReadingMethodFlow.recordAnswer(after, "g", "错")
        after = ReadingMethodFlow.recordAnswer(after, "o", ReadingMethodFlow.NEED_BOOK)
        after = ReadingMethodFlow.finishQuiz(after, quiz)
        assertEquals(listOf("g", "o"), after.wrongIds)
        assertEquals("RETURN", after.step)
        after = ReadingMethodFlow.markReturned(after, "g")
        assertEquals("RETURN", after.step)
        after = ReadingMethodFlow.markReturned(after, "o")
        assertEquals("DONE", after.step)

        val passed = ReadingMethodFlow.finishQuiz(
            ChapterMethodProgress("QUIZ", answers = mapOf("g" to "对", "o" to "还记得")),
            quiz,
        )
        assertEquals("DONE", passed.step)
        assertTrue(passed.wrongIds.isEmpty())
    }

    @Test
    fun draftJsonKeepsMethodProgressBesideExistingAnswers() {
        val blank = CompanionJson.encodeDraft(ChapterPracticeDraft())
        assertFalse(blank.containsKey("readingMethod"))
        val choiceOnly = ReadingMethodBookState(ReadingMethod.DURING, false, "原因", false, false)
        assertFalse(ChapterPracticeDraft(readingMethodJson = choiceOnly.encode()).hasMeaningfulDraft())
        val worked = choiceOnly.withProgress(
            "ch",
            ReadingMethod.DURING,
            ChapterMethodProgress("PAUSE", answers = mapOf("pause-s" to "一句")),
        )
        assertTrue(ChapterPracticeDraft(readingMethodJson = worked.encode()).hasMeaningfulDraft())
        val draft = ChapterPracticeDraft(
            bookId = "b",
            tocNodeId = "ch",
            pretestSelections = mapOf("q" to "甲"),
            readingMethodJson = worked.encode(),
        )
        val encoded = CompanionJson.encodeDraft(draft)
        val decoded = CompanionJson.decodeDraft(encoded.toString())
        assertEquals("甲", decoded.pretestSelections["q"])
        val method = ReadingMethodBookState.decode(decoded.readingMethodJson)
        assertEquals("一句", method?.progress("ch", ReadingMethod.DURING)?.answers?.get("pause-s"))
        assertFalse(ChapterPracticeDraft(readingMethodJson = "not-json").hasMeaningfulDraft())
    }

    @Test
    fun fromBookUsesBodyStartTitlesAndFormulaMarks() {
        val front = BookPage(1, "a = 1\nb = 2\nc = 3\nd = 4\ne = 5\n史")
        val body = BookPage(
            10,
            "Exercises\na = 1\nb = 2\nc = 3\nThe problems of population are discussed across a sentence that is definitely longer than eighty characters.",
            illustrations = listOf(
                BookIllustration(page = 10, anchorOffset = 0, imageSha256 = "abc", extension = "png", width = 1, height = 1, kind = PageVisualKind.FORMULA),
            ),
        )
        val structure = BookStructure(
            pageRoles = emptyMap(),
            sections = emptyList(),
            source = HeadingSource.PDF_OUTLINE.name,
            tocNodes = listOf(
                BookTocNode("ch", null, 0, 1, TocNodeKind.CHAPTER, "1", "Chapter 1", 10, 12, source = HeadingSource.PDF_OUTLINE),
            ),
            nativeBodyStart = BookPageAnchor(10),
        )
        val book = Textbook(id = "b", title = "Sample", format = "pdf", pages = listOf(front, body), structure = structure)
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertEquals(1, signals.exerciseSections)
        assertEquals(4, signals.formulaMarks)
        assertEquals(0, signals.historyCues)
        assertEquals(ReadingMethod.BEFORE, ReadingMethodSelector.choose(signals).method)

        val story = Textbook(
            id = "story",
            title = "小说",
            format = "txt",
            pages = listOf(BookPage(1, "史")),
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.MANUAL.name,
                tocNodes = listOf(
                    BookTocNode("c", null, 0, 1, TocNodeKind.CHAPTER, null, "一", 1, 1, source = HeadingSource.MANUAL),
                ),
            ),
        )
        val storySignals = ReadingMethodSignalsReader.fromBook(story)
        assertEquals(0, storySignals.historyCues)
        assertTrue(storySignals.literatureCues > 0)
        assertEquals("这是文学作品，读到一节就停一下，用自己的话说刚刚读到的意思。", ReadingMethodSelector.choose(storySignals).reason)

        val slides = ReadingMethodSignalsReader.fromBook(book, materialKind = "LECTURE_SLIDES")
        assertTrue(slides.lecture)
    }

    @Test
    fun titleThatMerelyContainsProblemIsNotAnExercise() {
        val page = BookPage(
            1,
            "The problem of value\na = b + c\nd = e + f\ng = h + i\nk = m + n\n",
        )
        val nodes = (1..12).map { n ->
            BookTocNode(
                "c$n", null, n, 1, TocNodeKind.CHAPTER, "$n", "The problem of chapter $n",
                1, 1, source = HeadingSource.EPUB_TOC,
            )
        }
        val book = Textbook(
            id = "ricardo-shape",
            title = "On Value",
            format = "epub",
            pages = listOf(page),
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.EPUB_TOC.name,
                tocNodes = nodes,
                nativeBodyStart = BookPageAnchor(1),
            ),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertEquals(0, signals.exerciseSections)
        assertTrue(signals.formulaMarks >= 4)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertEquals(
            "这本有公式，但没有章末题。全书 12 章，读到一节停下来用自己的话说。",
            choice.reason,
        )
    }

    @Test
    fun treatiseReasonCitesHowTheBookIsBuilt() {
        val nodes = (1..12).map { n ->
            BookTocNode(
                "c$n", null, n, 1, TocNodeKind.CHAPTER, "$n", "Chapter $n",
                n, n, source = HeadingSource.EPUB_TOC,
            )
        }
        val book = Textbook(
            id = "treatise",
            title = "An Inquiry into the Nature of Wages",
            format = "epub",
            pages = (1..12).map { BookPage(it, "A point is argued on this page.") },
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.EPUB_TOC.name,
                tocNodes = nodes,
            ),
        )
        val choice = ReadingMethodSelector.choose(ReadingMethodSignalsReader.fromBook(book))
        assertEquals(ReadingMethod.DURING, choice.method)
        assertEquals(
            "全书 12 章，每章一个论点，没有章末题。读到一节就停下来，用自己的话说。",
            choice.reason,
        )
    }

    @Test
    fun storiesCiteHowManyPiecesAndDoNotUseTheGenericReason() {
        val nodes = (1..8).map { n ->
            BookTocNode(
                "c$n", null, n, 1, TocNodeKind.CHAPTER, null, "篇$n",
                n, n, source = HeadingSource.MANUAL,
            )
        }
        val book = Textbook(
            id = "stories",
            title = "短篇",
            format = "epub",
            pages = (1..8).map { BookPage(it, "一段故事。") },
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.MANUAL.name,
                tocNodes = nodes,
            ),
        )
        val choice = ReadingMethodSelector.choose(ReadingMethodSignalsReader.fromBook(book))
        assertEquals(ReadingMethod.DURING, choice.method)
        assertEquals(
            "全书 8 则短篇，没有章末题。读到一节就停一下，用自己的话说刚刚读到的意思。",
            choice.reason,
        )
        assertFalse(choice.reason.startsWith("这本看不出"))
    }

    @Test
    fun lectureSlidesCiteThePageCount() {
        val book = Textbook(
            id = "slides",
            title = "Week 1",
            format = "pdf",
            pages = (1..40).map { BookPage(it, "a point on this slide") },
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.PDF_OUTLINE.name,
                tocNodes = listOf(
                    BookTocNode("c", null, 0, 1, TocNodeKind.CHAPTER, "1", "Week 1", 1, 40, source = HeadingSource.PDF_OUTLINE),
                ),
            ),
        )
        val choice = ReadingMethodSelector.choose(
            ReadingMethodSignalsReader.fromBook(book, sourceName = "Week1-Lecture-Slides.pdf"),
        )
        assertEquals(ReadingMethod.DURING, choice.method)
        assertEquals(
            "这是讲义，共 40 页，没有章末题。读完一节停一下，用自己的话说这一节的要点。",
            choice.reason,
        )
    }

    @Test
    fun answerPagesAndNumberedChapterEndProblemsCount() {
        val answers = BookTocNode(
            "ans", null, 2, 1, TocNodeKind.BACK_MATTER, null, "Answers to the Exercises",
            3, 3, source = HeadingSource.PDF_OUTLINE,
        )
        val chapter = BookTocNode(
            "ch", null, 1, 1, TocNodeKind.CHAPTER, "1", "Supply",
            1, 2, source = HeadingSource.PDF_OUTLINE,
        )
        val problems = """
            1. Why does rent rise when demand grows today?
            2. Who receives the payment in this case?
            3. How would a tax change the result here?
            4. What happens if the supply of land is fixed?
        """.trimIndent()
        val book = Textbook(
            id = "textbook-shape",
            title = "Supply",
            format = "pdf",
            pages = listOf(
                BookPage(1, "a = 1\nb = 2\nc = 3\nd = 4\n"),
                BookPage(2, problems),
                BookPage(3, "The worked results sit on this page."),
            ),
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.PDF_OUTLINE.name,
                tocNodes = listOf(chapter, answers),
                nativeBodyStart = BookPageAnchor(1),
            ),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertTrue(signals.exerciseSections >= 2, "answer page and numbered chapter-end problems, got ${signals.exerciseSections}")
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.BEFORE, choice.method)
        assertTrue(choice.reason.contains("处章末练习"))
        assertFalse(choice.reason.contains("看不出"))
    }

    @Test
    fun gbkWallOfTextExposesNumberedChapters() {
        val sentence = "他沿着河边走了很久，看见几棵老树和一座石桥，却没有停下来说话。"
        val body = sentence.repeat(6)
        val raw = "开场白写在这里，先把规矩说完。第一章$body。第二章$body。第三章$body。"
        val decoded = BookText.decode(raw.toByteArray(Charset.forName("GB18030")))
        val pages = BookText.chapters(decoded)
        val structure = BookStructurePlanner.plan("gbk-wall", "样书", "txt", pages)
        val chapterNodes = structure.tocNodes.filter { it.kind == TocNodeKind.CHAPTER }
        assertTrue(chapterNodes.size >= 3, "chapters=${chapterNodes.map { it.title }}")
        val book = Textbook(id = "gbk-wall", title = "样书", format = "txt", pages = pages, structure = structure)
        val signals = ReadingMethodSignalsReader.fromBook(book)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertTrue(signals.chapterCount >= 2)
        assertTrue(signals.numberedChapters * 2 >= signals.chapterCount)
        assertEquals(
            "全书 ${signals.chapterCount} 章，没有章末题。读到一节就停一下，用自己的话说刚刚读到的意思。",
            choice.reason,
        )
        assertTrue(choice.reason.any { it.isDigit() })
        assertFalse(choice.reason.startsWith("这本看不出"))
    }

    @Test
    fun lineStartChaptersAreNotRewritten() {
        val text = "第一章\n河边有一座石桥。\n第二章\n桥下的水很清。\n第三章\n他在桥上站了一会儿。"
        val pages = BookText.chapters(text)
        assertEquals(3, pages.size)
        assertTrue(pages[0].text.startsWith("第一章"))
        assertTrue(pages[1].text.startsWith("第二章"))
        assertFalse(pages[0].text.startsWith("\n"))
    }

    @Test
    fun oneInlineChapterStaysInTheParagraph() {
        val pages = BookText.chapters("先把话说完。第二章才开始讲后面的事。")
        assertEquals(1, pages.size)
        assertFalse(pages[0].text.contains("\n第二章"))
    }

    private fun bareBook(pages: List<BookPage>) = Textbook(
        id = "t",
        title = "T",
        format = "pdf",
        pages = pages,
        structure = BookStructure(
            pageRoles = emptyMap(),
            sections = emptyList(),
            source = HeadingSource.FALLBACK_LENGTH.name,
            tocNodes = emptyList(),
        ),
    )

    @Test
    fun openStaxStyleExerciseHeadingsAreCountedAcrossTheWholeBook() {
        val filler = "Some ordinary prose about society and groups that goes on for a while."
        val pages = (1..120).map { n ->
            val head = when {
                n % 3 == 0 && n > 60 -> "Self-Check Questions"
                n == 30 -> "Section Quiz"
                n == 42 -> "Critical Thinking Questions"
                n == 54 -> "Review Questions"
                n == 60 -> "Homework"
                else -> null
            }
            BookPage(n, listOfNotNull(filler, head, filler).joinToString('\u000A'.toString()))
        }
        val signals = ReadingMethodSignalsReader.fromBook(bareBook(pages))
        assertTrue(signals.exerciseSections == 24, "got ${signals.exerciseSections}")
        val choice = ReadingMethodSelector.choose(signals)
        assertFalse(choice.reason.contains("没有章末题"))
        assertFalse(choice.reason.contains("看不出"))
        assertTrue(choice.reason.contains("${signals.exerciseSections} 处章末练习"))
    }

    @Test
    fun ocrFinishedScanIsNotCalledUnreadAndOcrNoiseIsNotFormula() {
        val noisy = "In the beginning the species = varied; a = b ≈ c ∑ the natural selection of forms and many other words here."
        val pages = (1..60).map { BookPage(it, noisy, ocr = true) }
        val signals = ReadingMethodSignalsReader.fromBook(bareBook(pages))
        assertFalse(signals.thinText)
        assertEquals(0, signals.formulaMarks)
        val choice = ReadingMethodSelector.choose(signals)
        assertFalse(choice.reason.contains("正文还没认出"))
        assertFalse(choice.reason.contains("有公式"))
    }

    @Test
    fun scannedPdfReasonCitesPagesInsteadOfTheGenericSentence() {
        val book = Textbook(
            id = "scan",
            title = "扫描",
            format = "pdf",
            pages = (1..24).map { BookPage(it, "") },
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.FALLBACK_LENGTH.name,
                tocNodes = emptyList(),
            ),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertTrue(signals.thinText)
        assertEquals(0, signals.chapterCount)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertEquals(
            "这是扫描版，共 24 页，正文还没认出。读到一节就停一下，用自己的话说刚刚读到的意思。",
            choice.reason,
        )
        assertFalse(choice.reason.contains("看不出"))
    }

    @Test
    fun tenLocalBooksCiteStructureInsteadOfTheGenericSentence() {
        val root = Path.of("D:/agent/materials")
        assumeTrue("local materials are not on this machine", Files.isDirectory(root))
        val expected = linkedMapOf(
            "Health-Economics-620p.pdf" to ReadingMethod.BEFORE,
            "Wealth-of-Nations-Smith.epub" to ReadingMethod.DURING,
            "Nahan-LuXun.epub" to ReadingMethod.DURING,
            "Principle-of-Population-Malthus.epub" to ReadingMethod.DURING,
            "Principles-of-Political-Economy-Ricardo.epub" to ReadingMethod.DURING,
            "Nahan-LuXun-utf8.txt" to ReadingMethod.DURING,
            "P5-Nahan-GBK.txt" to ReadingMethod.DURING,
            "ECNM10119-Week1-Lecture-Slides.pdf" to ReadingMethod.DURING,
            "P5-scanned-Nahan-24p.pdf" to ReadingMethod.DURING,
            "Outline-of-Science-Vol1-illustrated.epub" to ReadingMethod.DURING,
        )
        val found = HashMap<String, Path>()
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString() in expected }.forEach { path ->
                found.putIfAbsent(path.fileName.toString(), path)
            }
        }
        assertEquals(expected.keys, found.keys)
        val libraryRoot = Files.createTempDirectory("coach-reading-method-")
        try {
            val library = TextbookLibrary(libraryRoot.resolve("library"))
            var hits = 0
            for ((name, method) in expected) {
                val book = library.importBook(found.getValue(name))
                val signals = ReadingMethodSignalsReader.fromBook(
                    book,
                    sourceName = library.sourceFilename(book.id) ?: name,
                )
                val choice = ReadingMethodSelector.choose(signals)
                println(
                    "$name method=${choice.method} chapters=${signals.chapterCount} numbered=${signals.numberedChapters} " +
                        "pages=${signals.pageCount} exercises=${signals.exerciseSections} formulas=${signals.formulaMarks} " +
                        "thin=${signals.thinText} reason=${choice.reason}",
                )
                if (choice.method == method) hits++
                if (name == "P5-Nahan-GBK.txt") {
                    assertTrue(signals.chapterCount >= 2, "GBK chapters=${signals.chapterCount} reason=${choice.reason}")
                    assertTrue(choice.reason.any { it.isDigit() }, choice.reason)
                    assertFalse(choice.reason.startsWith("这本看不出"), choice.reason)
                }
                if (name == "P5-scanned-Nahan-24p.pdf") {
                    assertTrue(choice.reason.any { it.isDigit() }, choice.reason)
                    assertFalse(choice.reason.contains("看不出"), choice.reason)
                }
            }
            assertTrue(hits >= 9, "matched $hits of ${expected.size}")
        } finally {
            libraryRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun unansweredAdvanceDoesNotRequireAnswersOrMarkWrong() {
        val plan = ReadingChapterPlan(
            "ch",
            "章",
            listOf(ReadingSectionRef("s1", "第一节", 2), ReadingSectionRef("s2", "第二节", 3)),
        )
        val before = ReadingMethodFlow.advanceBeforePretest(ChapterMethodProgress("PRETEST"))
        assertEquals("READ", before.step)

        val duringNext = ReadingMethodFlow.finishDuringPause(ChapterMethodProgress("PAUSE", sectionIndex = 0), plan.sections.size)
        assertEquals("READ", duringNext.step)
        assertEquals(1, duringNext.sectionIndex)

        val afterQuiz = ReadingMethodFlow.advanceRecall(ChapterMethodProgress("RECALL"))
        assertEquals("QUIZ", afterQuiz.step)

        val quiz = listOf(
            ReadingCheck("g1", "题1", ownWords = false, options = listOf("对", "错"), correct = "对", page = 4),
            ReadingCheck("g2", "题2", ownWords = false, options = listOf("对", "错"), correct = "对", page = 5),
        )
        val blankDone = ReadingMethodFlow.advanceQuiz(afterQuiz, quiz)
        assertEquals("DONE", blankDone.step)
        assertTrue(blankDone.wrongIds.isEmpty())

        val partialWrong = ReadingMethodFlow.advanceQuiz(
            ReadingMethodFlow.recordAnswer(afterQuiz, "g1", "错"),
            quiz,
        )
        assertEquals("RETURN", partialWrong.step)
        assertEquals(listOf("g1"), partialWrong.wrongIds)
    }

    @Test
    fun companionChipIsNotASecondReadingMethod() {
        val label = studyModeTriggerLabel("逐节精读", compact = true, noun = "伴读", badge = "学法：逐节精读")
        assertEquals("伴读：逐节精读 ▾", label)
        assertFalse("学法" in label)
        val shelf = studyModeTriggerLabel("逐节精读", compact = true, noun = "学法", badge = "学法：逐节精读")
        assertTrue(shelf.startsWith("学法："))
    }

    @Test
    fun structuredImradPaperWithoutLiteralAbstractUsesPaperStudyModeAndIgnoresStatNoise() {
        val nodes = listOf(
            BookTocNode("c1", null, 1, 1, TocNodeKind.CHAPTER, null, "Introduction", 1, 2, source = HeadingSource.PDF_OUTLINE),
            BookTocNode("c2", null, 2, 1, TocNodeKind.CHAPTER, null, "Methods", 3, 4, source = HeadingSource.PDF_OUTLINE),
            BookTocNode("c3", null, 3, 1, TocNodeKind.CHAPTER, null, "Results", 5, 7, source = HeadingSource.PDF_OUTLINE),
            BookTocNode("c4", null, 4, 1, TocNodeKind.CHAPTER, null, "Discussion", 8, 9, source = HeadingSource.PDF_OUTLINE),
            BookTocNode("c5", null, 5, 1, TocNodeKind.BACK_MATTER, null, "References", 10, 10, source = HeadingSource.PDF_OUTLINE),
        )
        val pages = listOf(
            BookPage(1, "OPEN ACCESS\nDOI: 10.3389/fdgth.2026.1855835\nKeywords: search behaviour, system performance\nWe analyze 1.49 million search queries."),
            BookPage(2, "Table 1 (n = 605). Significant difference (χ2 = 12.4, p = 1.2 × 10−4) and (H = 8.3, p < 0.05)."),
            BookPage(3, "COVID-19 = coronavirus disease 2019; OR = odds ratio; CI = confidence interval; https://example.org/?a=1&b=2"),
        ) + (4..10).map { BookPage(it, "Results for group (p = 0.02, r ≈ 0.81) with count (≥ 10).") }
        val book = Textbook(
            id = "frontiers-shape",
            title = "Nationwide Evaluation of Search Behaviour and System Performance",
            format = "pdf",
            pages = pages,
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.PDF_OUTLINE.name,
                tocNodes = nodes,
            ),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertEquals(0, signals.formulaMarks)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertTrue("是一篇论文" in choice.reason, choice.reason)
        assertFalse("有公式" in choice.reason, choice.reason)

        val pref = SmartDefaultModeResolver.resolve(
            bookId = book.id,
            title = book.title,
            format = book.format,
            pageCount = book.pages.size,
            sampleText = pages.take(8).joinToString("\n") { it.text },
            materialKind = null,
            inCourse = false,
            courseExamDate = null,
            inBooklist = false,
            testedSectionRatio = 0.0,
            readChapterRatio = 0.0,
            tocTitles = nodes.map { it.title },
        )
        assertEquals(BookStudyMode.QUESTION_DRIVEN, pref.mode)
        assertEquals(ExplainDetailLevel.BRIEF, pref.detailLevel)
        assertEquals(choice.reason, pref.defaultReason)
    }

    @Test
    fun classicalMeditationsBooksAreRecognizedAsClassicNotShortStoriesOrNovel() {
        val nodes = (1..12).map { n ->
            val roman = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X", "XI", "XII")[n - 1]
            BookTocNode("b$n", null, n, 1, TocNodeKind.CHAPTER, roman, "Book $roman", n * 6, n * 6 + 5, source = HeadingSource.EPUB_TOC)
        } + listOf(
            BookTocNode("end", null, 13, 1, TocNodeKind.BACK_MATTER, null, "Endnotes", 79, 84, source = HeadingSource.EPUB_TOC),
            BookTocNode("unc", null, 14, 1, TocNodeKind.BACK_MATTER, null, "Uncopyright", 85, 86, source = HeadingSource.EPUB_TOC),
        )
        assertEquals(TocNodeKind.BACK_MATTER, BookTocWaterfall.classifyOutlineLabel("Uncopyright").kind)
        val pages = (1..86).map { p ->
            when (p) {
                1 -> BookPage(1, "Meditations")
                3 -> BookPage(3, "Marcus Aurelius Antoninus. Book I. 1. Synthetic opening note on steady character.")
                10 -> BookPage(10, "\"Do each act as your last,\" said Antoninus. He said we must guard the inner principle, said he.")
                else -> BookPage(p, "Reflect on what nature requires and keep tranquil.")
            }
        }
        val book = Textbook(
            id = "meditations-long",
            title = "Meditations",
            format = "epub",
            pages = pages,
            structure = BookStructure(
                pageRoles = emptyMap(),
                sections = emptyList(),
                source = HeadingSource.EPUB_TOC.name,
                tocNodes = nodes,
            ),
        )
        val signals = ReadingMethodSignalsReader.fromBook(book)
        assertEquals(12, signals.numberedChapters)
        val choice = ReadingMethodSelector.choose(signals)
        assertEquals(ReadingMethod.DURING, choice.method)
        assertTrue("古典哲学" in choice.reason && "12 卷" in choice.reason, choice.reason)
        assertFalse("则短篇" in choice.reason, choice.reason)
        assertFalse("是小说" in choice.reason, choice.reason)

        val pref = SmartDefaultModeResolver.resolve(
            bookId = book.id,
            title = book.title,
            format = book.format,
            pageCount = book.pages.size,
            sampleText = pages.take(8).joinToString("\n") { it.text },
            bodySample = pages.drop(8).take(4).joinToString("\n") { it.text },
            materialKind = null,
            inCourse = false,
            courseExamDate = null,
            inBooklist = false,
            testedSectionRatio = 0.0,
            readChapterRatio = 0.0,
            tocTitles = nodes.map { it.title },
        )
        assertEquals(BookStudyMode.READ_THROUGH, pref.mode)
        assertEquals(ExplainDetailLevel.ORIGINAL_ONLY, pref.detailLevel)
        assertEquals(ExplainLanguage.BILINGUAL, pref.explainLang)
        assertEquals(choice.reason, pref.defaultReason)
    }

    @Test
    fun figurativeFormulaWordsDoNotTriggerFormulaSignalWhileRealEquationsDo() {
        val prose = Textbook(
            id = "essays",
            title = "Collected Essays",
            format = "epub",
            pages = listOf(
                BookPage(1, "We cannot formulate life by a dead formula or a spiritual equation; such formulas fail."),
                BookPage(2, "Another formula and another equation of conduct are discussed in plain words."),
            ),
        )
        assertEquals(0, ReadingMethodSignalsReader.fromBook(prose).formulaMarks)

        val mechanics = Textbook(
            id = "wfs",
            title = "Wrench Feasible Set",
            format = "pdf",
            pages = listOf(
                BookPage(1, "By equation (1) and equation (2):\nτ = −W(q)t\nJ(q) = UΣV\nP(x) = a + b * x"),
            ),
        )
        assertTrue(ReadingMethodSignalsReader.fromBook(mechanics).formulaMarks >= ReadingMethodSelector.FORMULA_MARKS_FOR_TEXTBOOK)
    }

    private data class Case(val file: String, val signals: ReadingMethodSignals, val method: ReadingMethod, val reason: String)

    private fun sig(
        exercise: Int = 0,
        formula: Int = 0,
        chapters: Int = 0,
        pages: Int = 0,
        format: String = "",
        argument: Int = 0,
        literature: Int = 0,
        history: Int = 0,
    ) = ReadingMethodSignals(
        exerciseSections = exercise,
        formulaMarks = formula,
        historyCues = history,
        argumentCues = argument,
        literatureCues = literature,
        chapterCount = chapters,
        pageCount = pages,
        format = format,
    )
}
