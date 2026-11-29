package com.coach.desktop.books

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Ton2014OddFormatsCollectionQaTest {

    @Test
    fun syntheticLibraryActivatesBooksWithReadingProgressAndExpandsNicheCrossLingualQueries() = runBlocking {
        val root = Files.createTempDirectory("coach-ton2014-synth-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))
            val bookA = lib.importBook(
                root.resolve("Paper-A.md").also {
                    Files.writeString(it, "# Intro\nPage one.\n\u000c\n# Section 2\nCalibration of piezoelectric actuators uses hysteresis compensation.")
                },
            )
            val bookB = lib.importBook(
                root.resolve("Paper-B.md").also {
                    Files.writeString(it, "# Intro\nFront matter.\n\u000c\n# Results\nEchocardiography measured ventricular ejection fraction across patients.")
                },
            )
            // Simulate user opening Paper-A in the reader (writes book_open_session -> Paper-A),
            // while Paper-B only has its readingPage advanced to the last page without a read_spot row.
            lib.saveOpenSession(bookA.id, "READER")
            lib.save(bookA.copy(readingPage = bookA.pages.size))
            lib.save(bookB.copy(readingPage = bookB.pages.size))

            // 1. English query against Paper-B must still find Paper-B despite Paper-A owning book_open_session
            val enBundle = CollectionQaRetriever.retrieve(
                lib,
                CollectionQaVirtualCollections.READ_LIBRARY_ID,
                "How was ventricular ejection fraction measured?",
                currentBookId = null,
            )
            assertTrue(enBundle.blocks.any { it.bookId == bookB.id && "Echocardiography" in it.text })

            // 2. Niche Chinese query outside static lexicon reuses remoteAsk for expand_query then ask
            var expandCalls = 0
            var remoteCalls = 0
            val zhTurn = CollectionQaEngine.ask(
                library = lib,
                collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                question = "超声心动图测量的心室射血分数结果是什么？",
                remoteAsk = { payload ->
                    if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                        expandCalls++
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("terms", buildJsonArray {
                                    add(JsonPrimitive("echocardiography"))
                                    add(JsonPrimitive("ventricular ejection fraction"))
                                })
                            },
                            error = null,
                        )
                    } else {
                        remoteCalls++
                        val blocks = payload["blocks"]!!.jsonArray.map { it.jsonObject }
                        val target = blocks.first { it["bookId"]!!.jsonPrimitive.content == bookB.id }
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("sentences", buildJsonArray {
                                    add(buildJsonObject {
                                        put("claim", "论文使用超声心动图测量了患者的心室射血分数。")
                                        put("blockId", target["blockId"]!!.jsonPrimitive.content)
                                        put("quoteAnchor", "Echocardiography measured ventricular ejection fraction across patients.")
                                    })
                                })
                                put("hasMaterialConflict", false)
                                put("conflictSummaryZh", "")
                            },
                            error = null,
                        )
                    }
                },
            ).getOrThrow()
            assertEquals(1, expandCalls)
            assertEquals(1, remoteCalls)
            assertEquals(1, zhTurn.sentences.size)
            assertEquals(bookB.id, zhTurn.sentences.first().citation.bookId)
            assertEquals(2, zhTurn.sentences.first().citation.page)

            // 3. Out-of-book Chinese query still refuses without calling QA blocks after expansion matches 0 pages
            val outTurn = CollectionQaEngine.ask(
                library = lib,
                collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                question = "超导量子比特的退相干时间是多少？",
                remoteAsk = { payload ->
                    if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("terms", buildJsonArray {
                                    add(JsonPrimitive("superconducting qubit"))
                                    add(JsonPrimitive("decoherence time"))
                                })
                            },
                            error = null,
                        )
                    } else {
                        error("Out-of-book query must not call QA model when nothing matches")
                    }
                },
            ).getOrThrow()
            assertTrue(outTurn.sentences.isEmpty())
            assertTrue(outTurn.fallbackMessage?.contains("没有检索到") == true)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun translatorQuestionRanksCreditLineAboveEndnotesAboutTranslators() = runBlocking {
        val root = Files.createTempDirectory("coach-ton2014-credit-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))
            // Self-written stand-in for a long-endnotes classic: several endnote pages talk about translators at
            // length, and only the short colophon on the last page names who made the English translation.
            val endnote = "Translators disagree here. Some translators render the word as duty, other translators " +
                "prefer office, and one translation drops the clause. I have translated it plainly; the translators " +
                "who tried to mend the passage made it harder to follow."
            val book = lib.importBook(
                root.resolve("Classic-Endnotes.md").also {
                    Files.writeString(
                        it,
                        listOf(
                            "# Book One\nKeep your mind steady and do the next small duty well.",
                            "# Endnotes\n$endnote",
                            "# Endnotes\n$endnote Earlier translators also guessed at this line.",
                            "# Endnotes\n$endnote A later translation keeps the older reading.",
                            "# Colophon\nAn old book of private notes, kept by an emperor for himself.\nThis English edition was translated by\nGeorge Long, a Victorian classics teacher.",
                        ).joinToString("\n\u000c\n"),
                    )
                },
            )
            lib.save(book.copy(readingPage = book.pages.size))
            val creditPage = book.pages.single { "George Long" in it.text }.number
            val modes = mutableListOf<String>()
            var creditBlockRank = -1
            val turn = CollectionQaEngine.ask(
                library = lib,
                collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                question = "这本书的英译者是谁？",
                currentBookId = book.id,
                remoteAsk = { payload ->
                    if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                        modes += "expand_query"
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("terms", buildJsonArray {
                                    add(JsonPrimitive("translator"))
                                    add(JsonPrimitive("translation"))
                                })
                            },
                            error = null,
                        )
                    } else {
                        modes += "ask"
                        val blocks = payload["blocks"]!!.jsonArray.map { it.jsonObject }
                        creditBlockRank = blocks.indexOfFirst { it["page"]!!.jsonPrimitive.content.toInt() == creditPage }
                        val target = blocks[creditBlockRank.coerceAtLeast(0)]
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("sentences", buildJsonArray {
                                    add(buildJsonObject {
                                        put("claim", "本书由 George Long 译成英文。")
                                        put("blockId", target["blockId"]!!.jsonPrimitive.content)
                                        put("quoteAnchor", "This English edition was translated by")
                                    })
                                })
                                put("hasMaterialConflict", false)
                                put("conflictSummaryZh", "")
                            },
                            error = null,
                        )
                    }
                },
            ).getOrThrow()
            assertEquals(listOf("ask"), modes)
            assertEquals(0, creditBlockRank, "credit page p.$creditPage must be the first candidate block")
            assertEquals(1, turn.sentences.size)
            assertEquals(book.id, turn.sentences.first().citation.bookId)
            assertEquals(creditPage, turn.sentences.first().citation.page)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun fiveOddFormatsAndClassicsRetrieveInBookAndRefuseOutOfBook() = runBlocking {
        val corpusRoot = Path.of(
            System.getProperty("coach.corpus.dir")
                ?: System.getenv("HOME")
                ?: System.getProperty("user.home"),
            "Coach/materials/public-corpus",
        )
        assumeTrue("Requires local public-corpus", Files.isDirectory(corpusRoot))
        val root = Files.createTempDirectory("coach-ton2014-5books-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"), ocr = BookOcr { _, _ -> "" }, lazyPdfExtras = true)
            val files = mapOf(
                "plos" to corpusRoot.resolve("odd-formats/heavy-header-footer-plos/heavy-header-footer-plos.pdf"),
                "frontiers" to corpusRoot.resolve("odd-formats/two-column-frontiers/two-column-frontiers.pdf"),
                "wfs" to corpusRoot.resolve("odd-formats/double-spaced-shoulder-wfs/double-spaced-shoulder-wfs.pdf"),
                "endnotes" to corpusRoot.resolve("odd-formats/endnotes-epub-meditations-long/endnotes-epub-meditations-long.epub"),
                "meditations" to corpusRoot.resolve("nonfiction/meditations/meditations.epub"),
            )
            val books = files.mapValues { (_, path) -> lib.importBook(path) }
            // Simulate frontiers opened in window while all 5 books have readingPage moved to lastPage
            lib.saveOpenSession(books.getValue("frontiers").id, "READER")
            for ((_, b) in books) {
                lib.save(b.copy(readingPage = b.pages.size))
            }

            val zhQuestions = mapOf(
                "plos" to listOf("孟加拉国新冠疫苗接受度的影响因素是什么？", "这项调查有多少受访者参与？"),
                "frontiers" to listOf("MediVerify 在全国范围内处理了多少次查询？", "用户的搜索行为和系统性能表现如何？"),
                "wfs" to listOf("上肢力矩可行集仿真研究考虑了哪些肩关节约束？", "肌肉力量边界和线性规划方法是如何设计的？"),
                "endnotes" to listOf("马可奥勒留在沉思录中如何看待理性与自然？", "人应当如何面对死亡与他人的冒犯？"),
                "meditations" to listOf("作者在书中如何看待自己的老师与亲人？", "理性与宇宙秩序的关系是什么？"),
            )
            val enQuestions = mapOf(
                "plos" to listOf("What determinants affect COVID-19 vaccine acceptance in Bangladesh?", "How many respondents participated in the vaccine survey?"),
                "frontiers" to listOf("What search behaviour did MediVerify observe across 1.5 million queries?", "How did system performance scale for digital medicines information?"),
                "wfs" to listOf("How are glenohumeral joint constraints modeled in the upper-limb wrench feasible set?", "What simulation method evaluates muscle torque bounds?"),
                "endnotes" to listOf("What does Marcus Aurelius say about living according to nature and reason?", "How should one deal with anger and people who do wrong?"),
                "meditations" to listOf("What virtues did Marcus Aurelius learn from his grandfather and father?", "How does the ruling mind relate to the universe and death?"),
            )

            for ((name, book) in books) {
                for (q in zhQuestions.getValue(name) + enQuestions.getValue(name)) {
                    for (curId in listOf<String?>(book.id, null)) {
                        val bundle = CollectionQaRetriever.retrieve(
                            lib,
                            CollectionQaVirtualCollections.READ_LIBRARY_ID,
                            q,
                            currentBookId = curId,
                        )
                        assertTrue(
                            bundle.blocks.isNotEmpty(),
                            "Expected retrieved blocks for $name (currentBookId=$curId) q='$q'",
                        )
                        if (curId == book.id) {
                            if (book.title == "Meditations") {
                                assertTrue(
                                    bundle.blocks.any { it.bookId == book.id },
                                    "Expected current book $name in blocks for q='$q'",
                                )
                            } else {
                                assertTrue(
                                    bundle.blocks.all { it.bookId == book.id },
                                    "Unexpected cross-book blocks for $name q='$q'",
                                )
                            }
                        }
                    }
                    // Also verify end-to-end CollectionQaEngine.ask sends blocks to remoteAsk and verifies quote on page
                    val askBundle = CollectionQaRetriever.retrieve(
                        lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = book.id,
                    )
                    val firstBlk = askBundle.blocks.first { it.bookId == book.id }
                    val snippet = firstBlk.text.lineSequence()
                        .map { SentenceCitationGate.normalizeText(it) }
                        .firstOrNull { line -> line.count { it == ' ' } >= 6 && line.length >= 24 }
                        ?.split(' ')
                        ?.take(6)
                        ?.joinToString(" ")
                        .orEmpty()
                    if (snippet.length >= 12) {
                        var serverCalled = false
                        val turn = CollectionQaEngine.ask(
                            library = lib,
                            collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                            question = q,
                            currentBookId = book.id,
                            remoteAsk = { _ ->
                                serverCalled = true
                                CourseServerCallResult(
                                    body = buildJsonObject {
                                        put("sentences", buildJsonArray {
                                            add(buildJsonObject {
                                                put("claim", "书内对应页给出了相关依据。")
                                                put("blockId", firstBlk.blockId)
                                                put("quoteAnchor", snippet)
                                            })
                                        })
                                        put("hasMaterialConflict", false)
                                        put("conflictSummaryZh", "")
                                    },
                                    error = null,
                                )
                            },
                        ).getOrThrow()
                        assertTrue(serverCalled, "Server model must be called for $name q='$q'")
                        assertTrue(turn.sentences.isNotEmpty(), "Expected verified sentence for $name q='$q'")
                        val cit = turn.sentences.first().citation
                        val pageObj = book.page(cit.page)
                        assertNotNull(pageObj)
                    }
                }

                // Out-of-book question must refuse with 0 citations
                val outZh = CollectionQaEngine.ask(
                    library = lib,
                    collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                    question = "超导量子比特与拓扑纠缠的容错阈值在这本书第几章讨论？",
                    currentBookId = book.id,
                    remoteAsk = { payload ->
                        if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                            CourseServerCallResult(
                                body = buildJsonObject {
                                    put("terms", buildJsonArray {
                                        add(JsonPrimitive("superconducting qubit"))
                                        add(JsonPrimitive("topological entanglement"))
                                        add(JsonPrimitive("fault-tolerant threshold"))
                                    })
                                },
                                error = null,
                            )
                        } else {
                            error("Out-of-book query should not invoke model when retrieval is empty")
                        }
                    },
                ).getOrThrow()
                assertTrue(outZh.sentences.isEmpty())
                assertFalse(outZh.hasMaterialConflict)
                assertTrue(outZh.fallbackMessage?.contains("没有检索到") == true)
            }

            // TON-2014 staging miss: 「这本书的英译者是谁？」 on endnotes-epub-meditations-long. Real model terms
            // ("translator", "translation", ...) pulled endnote pages that discuss translators and missed the
            // colophon credit. The static table now covers 英译者 and the credit line is ranked, so no expansion
            // is needed and the answer has to land on the credit page.
            val endnotesBook = books.getValue("endnotes")
            val creditPage = endnotesBook.pages.first { "George Long" in it.text && "translated" in it.text }.number
            val endnotesModes = mutableListOf<String>()
            var creditBlockRank = -1
            val translatorTurn = CollectionQaEngine.ask(
                library = lib,
                collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                question = "这本书的英译者是谁？",
                currentBookId = endnotesBook.id,
                remoteAsk = { payload ->
                    if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                        endnotesModes += "expand_query"
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("terms", buildJsonArray {
                                    add(JsonPrimitive("translator"))
                                    add(JsonPrimitive("English translator"))
                                    add(JsonPrimitive("translation"))
                                })
                            },
                            error = null,
                        )
                    } else {
                        endnotesModes += "ask"
                        val blocks = payload["blocks"]!!.jsonArray.map { it.jsonObject }
                        creditBlockRank = blocks.indexOfFirst {
                            it["page"]!!.jsonPrimitive.content.toInt() == creditPage &&
                                "George Long" in it["text"]!!.jsonPrimitive.content
                        }
                        val target = blocks.first { "George Long" in it["text"]!!.jsonPrimitive.content }
                        val anchor = target["text"]!!.jsonPrimitive.content
                            .lineSequence()
                            .map { SentenceCitationGate.normalizeText(it) }
                            .first { "George Long" in it }
                            .split(' ')
                            .take(7)
                            .joinToString(" ")
                        CourseServerCallResult(
                            body = buildJsonObject {
                                put("sentences", buildJsonArray {
                                    add(buildJsonObject {
                                        put("claim", "本书由 George Long 英译。")
                                        put("blockId", target["blockId"]!!.jsonPrimitive.content)
                                        put("quoteAnchor", anchor)
                                    })
                                })
                                put("hasMaterialConflict", false)
                                put("conflictSummaryZh", "")
                            },
                            error = null,
                        )
                    }
                },
            ).getOrThrow()
            assertEquals(listOf("ask"), endnotesModes)
            assertEquals(0, creditBlockRank, "credit page p.$creditPage must be the first candidate block")
            assertEquals(1, translatorTurn.sentences.size)
            val trCite = translatorTurn.sentences.first().citation
            assertEquals(endnotesBook.id, trCite.bookId)
            assertEquals(creditPage, trCite.page)
            assertNotNull(endnotesBook.page(trCite.page))
            Unit
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
