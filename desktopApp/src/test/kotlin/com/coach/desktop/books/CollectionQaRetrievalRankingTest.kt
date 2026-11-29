package com.coach.desktop.books

import com.coach.protocol.BookStance
import com.coach.protocol.BookStanceCopy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.int
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TON-1966: Regression tests for library Q&A retrieval, cross-lingual query expansion,
 * BM25 + concept-coverage + heading/definitional reranking, and out-of-book refusal.
 */
class CollectionQaRetrievalRankingTest {

    @Test
    fun namedPapersOverrideCurrentBookAndComparisonsKeepBoth() {
        val root = Files.createTempDirectory("coach-qa-paper-scope-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))
            fun importMaterial(name: String, heading: String): Textbook {
                val file = root.resolve("$name.md")
                Files.writeString(file, "# $name\n$heading\nThe teachers compared hand-written quizzes with generated quizzes.")
                return lib.importBook(file).also { lib.saveReadSpot(it.id, 1, 0) }
            }
            val older = importMaterial("Rivers2023-classroom", "Abstract")
            val newer = importMaterial("Rivers2024-teachers", "Author: Anne Rivers\nYear: 2024\nAbstract")
            val survey = importMaterial("Survey-of-quizzes", "Abstract")
            val novel = importMaterial("The Quiz Master", "Chapter One")
            lib.withCourseDatabase { db ->
                db.prepareStatement("UPDATE books SET title=? WHERE id=?").use {
                    it.setString(1, "Classroom Assessment Strategies")
                    it.setString(2, newer.id)
                    it.executeUpdate()
                }
            }
            fun books(q: String) = CollectionQaRetriever.retrieve(
                lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, newer.id,
            ).blocks.map { it.bookId }.toSet()
            assertEquals(setOf(older.id), books("What did Rivers (2023) say about quizzes?"))
            assertEquals(setOf(newer.id), books("How did teachers compare generated and hand-written quizzes?"))
            assertEquals(setOf(older.id, newer.id), books("Compare quizzes in Rivers 2023 and Rivers 2024."))
            assertEquals(setOf(older.id, newer.id), books("Compare this paper with Rivers et al. (2023) on quizzes."))
            assertEquals(setOf(older.id, newer.id, survey.id), books("Compare quizzes across the papers."))
            assertEquals(setOf(older.id, newer.id, survey.id, novel.id), books("Compare quizzes across the books."))
            lib.withCourseDatabase { db ->
                db.prepareStatement("UPDATE books SET source_filename=NULL WHERE id=?").use {
                    it.setString(1, newer.id)
                    it.executeUpdate()
                }
            }
            assertEquals(setOf(older.id, newer.id), books("Compare quizzes in Rivers 2023 and Rivers 2024."))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun mixedPublicCorpusRetrievesNamedPaperAndOpeningScenesWithoutRefusalLinks() = runBlocking {
        val nonfiction = System.getenv("COACH_CORPUS_DIR") ?: return@runBlocking assumeTrue("Requires public corpus", false)
        val corpus = Path.of(nonfiction).parent
        val questions = mapOf(
            "qg-elkins2023-useful-questions" to listOf("Which two taxonomies did teachers evaluate in the useful questions study?", "What did teachers say about classroom usefulness?"),
            "qg-elkins2024-teachers-bloom" to listOf("Which automatically generated quizzes did teachers prefer to write?", "How did quiz quality compare with handwritten quizzes?"),
            "qg-scaria2024-bloom-levels" to listOf("Which cognitive levels did Scaria target using Bloom taxonomy?", "Who evaluated the linguistic and pedagogical quality of the questions?"),
            "qg-nguyen2025-qg-sms" to listOf("What dimensions of test item quality does QG-SMS compare?", "Why does QG-SMS simulate student profiles?"),
            "qg-isley2025-ai-exams-field-study" to listOf("How does the field study compare AI-generated and human-written exam items?", "What does item discrimination measure in the field study?"),
            "qg-tomikawa2025-difficulty-mcq" to listOf("Why use direct preference optimization for difficulty control?", "How does item response theory represent item difficulty?"),
            "pride-and-prejudice" to listOf("Why does Mrs. Bennet want her husband to visit Mr. Bingley?", "What impression does Darcy make on Elizabeth at the assembly?"),
            "moby-dick" to listOf("Why does Ishmael choose to go to sea as a sailor?", "What sort of place does Ishmael find at the Spouter-Inn?"),
            "sherlock-holmes-adventures" to listOf("How does Watson describe Holmes’s regard for Irene Adler?", "What does Holmes ask to keep as a reward from the King of Bohemia?"),
        )
        val scenePages = mapOf(
            "pride-and-prejudice" to listOf(10..11, 12..13),
            "moby-dick" to listOf(11..13, 15..17),
            "sherlock-holmes-adventures" to listOf(2..2, 13..13),
        )
        val root = Files.createTempDirectory("coach-qa-mixed-shelf-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"), lazyPdfExtras = true)
            val books = questions.keys.associateWith { name ->
                val file = if (name in scenePages) "fiction/$name/$name.epub" else "papers/$name/$name.pdf"
                lib.importBook(corpus.resolve(file))
            }
            val distractor = lib.importBook(corpus.resolve("chinese/tianyanlun/tianyanlun.txt"))
            for (book in books.values + distractor) {
                lib.save(book.copy(readingPage = book.pages.size))
                lib.saveReadSpot(book.id, book.pages.size, 0)
            }
            val collection = CollectionQaVirtualCollections.READ_LIBRARY_ID
            val current = books.getValue("qg-elkins2024-teachers-bloom").id
            fun comparisonSources(question: String) =
                CollectionQaRetriever.retrieve(lib, collection, question, current).blocks.map { it.bookId }.toSet()
            assertEquals(setOf(books.getValue("qg-elkins2023-useful-questions").id, current),
                comparisonSources("Compare Elkins 2023 and Elkins 2024 on Bloom quizzes"))
            assertEquals(books.filterKeys { it !in scenePages }.values.map { it.id }.toSet(),
                comparisonSources("Compare quizzes across the papers"))
            val missedScenes = mutableListOf<String>()
            for ((name, book) in books) {
                questions.getValue(name).forEachIndexed { index, question ->
                    val blocks = CollectionQaRetriever.retrieve(lib, collection, question, book.id).blocks
                    assertEquals(setOf(book.id), blocks.map { it.bookId }.toSet(), "$name question $index")
                    scenePages[name]?.get(index)?.let { expected ->
                        if (blocks.none { it.page in expected }) missedScenes += "$name question $index retrieved ${blocks.map { it.page }}"
                    }
                }
                val result = CollectionQaEngine.ask(
                    lib, collection, "這本書記載 2043 年虛構的 ZYXQ-7741 電池實測容量是多少毫安時？", book.id,
                    remoteAsk = { CourseServerCallResult(buildJsonObject { put("insufficientEvidence", true) }, null) },
                )
                result.fold(
                    onSuccess = { assertTrue(it.sentences.isEmpty() && it.conflictCards.isEmpty() && it.fallbackMessage != null) },
                    onFailure = { assertTrue(it is CollectionQaException && it.fallbackPages.isEmpty()) },
                )
            }
            assertTrue(missedScenes.isEmpty(), missedScenes.joinToString("\n"))
            val sherlock = books.getValue("sherlock-holmes-adventures")
            assertCitationHighlightsSentence(
                lib, collection, sherlock,
                question = questions.getValue("sherlock-holmes-adventures")[0],
                expectedPage = 2,
                quoteAnchor = "It was not that he felt any emotion akin to love for Irene Adler.",
            )
            assertCitationHighlightsSentence(
                lib, collection, sherlock,
                question = questions.getValue("sherlock-holmes-adventures")[1],
                expectedPage = 13,
                quoteAnchor = "Pray tell me in what way I can reward you.",
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun syntheticClassicsDirectEvidenceBeatsTangentialMentionsAndOutOfBookRefuses() = runBlocking {
        val root = Files.createTempDirectory("coach-ton1966-synth-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))

            // 1. The Prince pattern: earlier tangential chapter mentions "ministers" & "prince";
            // later chapter defines how to form an opinion of a prince by his choice of servants/secretaries.
            val princePages = (1..20).map { p ->
                when (p) {
                    5 -> "# CHAPTER IV. KINGDOM OF DARIUS\nA prince governs with servants who assist him as ministers by his favour and permission; ministers have no authority of their own."
                    16 -> "# CHAPTER XXII. CONCERNING THE SECRETARIES OF PRINCES\nThe choice of servants is of no little importance to a prince, and they are good or not according to the discrimination of the prince. The first opinion which one forms of a prince and his understanding is by observing the men he has around him; when capable and faithful he may be considered wise."
                    19 -> "*** END OF THE PROJECT GUTENBERG EBOOK THE PRINCE ***\nFull Project Gutenberg License: any contract or agreement regarding electronic works."
                    else -> "# CHAPTER $p\nBackground historical narrative on principalities, armies, and provinces (page $p)."
                }
            }
            val princeBook = lib.importBook(
                root.resolve("The-Prince.md").also {
                    Files.writeString(it, princePages.joinToString("\n\u000c\n"))
                },
            )

            // 2. Leviathan pattern: earlier page explicitly defines CONTRACT vs PACT/COVENANT;
            // later page only mentions Covenant incidentally alongside Representer/Sureties.
            val leviathanPages = (1..20).map { p ->
                when (p) {
                    8 -> "# CHAPTER XIV. OF LAWES OF NATURE\nContract What: The mutuall transferring of Right is that which men call CONTRACT. There is difference between transferring of Right to the Thing and delivery. Covenant What: One of the Contractors may deliver and trust the other; then the Contract on his part is called PACT, or COVENANT."
                    15 -> "# CHAPTER XVI. OF PERSONS AND AUTHORS\nA conditional author owneth an Action or Covenant of another conditionally; these are called Sureties."
                    else -> "# CHAPTER $p\nGeneral political discourse on commonwealths and laws (page $p)."
                }
            }
            val leviathanBook = lib.importBook(
                root.resolve("Leviathan.md").also {
                    Files.writeString(it, leviathanPages.joinToString("\n\u000c\n"))
                },
            )

            // 3. Republic pattern: earlier page mentions injustice + pilot/physician metaphor + work;
            // later page directly defines justice in the State as doing one's own business/work.
            val republicPages = (1..20).map { p ->
                when (p) {
                    6 -> "Injustice is profitable when hidden. Let the unjust be like a skilful pilot or physician who recovers if he fails in the work of his life."
                    14 -> "You remember the principle at the foundation of the State: now justice is this principle, that one man should practise one thing only. We affirmed that justice was doing one's own business, and not being a busybody; every one doing his own work in the State is justice."
                    else -> "Dialogue between Socrates and Glaucon on education and music (page $p)."
                }
            }
            val republicBook = lib.importBook(
                root.resolve("The-Republic.md").also {
                    Files.writeString(it, republicPages.joinToString("\n\u000c\n"))
                },
            )

            for (b in listOf(princeBook, leviathanBook, republicBook)) {
                lib.save(b.copy(readingPage = b.pages.size))
            }

            // Case 1: Prince (both English and Chinese queries land on p.16, not p.5)
            for (q in listOf("How to judge a prince from his choice of ministers?", "如何从选任大臣判断君主")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for '$q'")
                assertEquals(princeBook.id, bundle.blocks.first().bookId, "Top block must be The Prince for '$q'")
                assertEquals(16, bundle.blocks.first().page, "Expected p.16 for '$q', got p.${bundle.blocks.first().page}")
                assertFalse(bundle.blocks.any { it.bookId == princeBook.id && it.page == 19 }, "License boilerplate must not displace content")
            }

            // Case 2: Leviathan (both English and Chinese queries land on p.8, not p.15)
            for (q in listOf("What is the difference between covenant and contract?", "契约与合同的区别")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for '$q'")
                assertEquals(leviathanBook.id, bundle.blocks.first().bookId, "Top block must be Leviathan for '$q'")
                assertEquals(8, bundle.blocks.first().page, "Expected p.8 for '$q', got p.${bundle.blocks.first().page}")
            }

            // Case 3: Republic (both English and Chinese queries land on p.14, not p.6)
            for (q in listOf("justice in the city and each doing their own work", "城邦正义与各司其职")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for '$q'")
                assertEquals(republicBook.id, bundle.blocks.first().bookId, "Top block must be The Republic for '$q'")
                assertEquals(14, bundle.blocks.first().page, "Expected p.14 for '$q', got p.${bundle.blocks.first().page}")
            }

            // Case 4: Out-of-book queries (even containing stopwords like "and", "the", "what") must NOT retrieve random pages
            for (q in listOf("What is quantum entanglement and blockchain consensus?", "量子纠缠与区块链共识是什么")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q)
                assertTrue(bundle.blocks.isEmpty(), "Out-of-book query '$q' should retrieve 0 blocks, got ${bundle.blocks.size}")
                val turn = CollectionQaEngine.ask(
                    library = lib,
                    collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                    question = q,
                    remoteAsk = { payload ->
                        if ((payload["mode"] as? JsonPrimitive)?.contentOrNull == "expand_query") {
                            CourseServerCallResult(
                                body = buildJsonObject {
                                    put("terms", buildJsonArray {
                                        add(JsonPrimitive("quantum"))
                                        add(JsonPrimitive("entanglement"))
                                        add(JsonPrimitive("blockchain"))
                                        add(JsonPrimitive("consensus"))
                                    })
                                },
                                error = null,
                            )
                        } else {
                            error("Should not call server when nothing retrieved")
                        }
                    },
                ).getOrThrow()
                assertTrue(turn.sentences.isEmpty())
                assertTrue(turn.fallbackMessage?.contains("没有检索到") == true)
            }

            // Case 5: Engine end-to-end accepts grounded citation on p.16 when server answers from B1
            val askTurn = CollectionQaEngine.ask(
                library = lib,
                collectionId = CollectionQaVirtualCollections.READ_LIBRARY_ID,
                question = "如何从选任大臣判断君主",
                remoteAsk = { payload ->
                    stanceReplyForBlock(
                        payload, princeBook, "choice of servants is of no little importance to a prince",
                        "君主选任仆从与大臣的眼光，直接反映其本人是否明智。",
                    )
                },
            ).getOrThrow()
            assertEquals(1, askTurn.sentences.size)
            assertEquals(16, askTurn.sentences.first().citation.page)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun assertCitationHighlightsSentence(
        lib: TextbookLibrary,
        collectionId: String,
        book: Textbook,
        question: String,
        expectedPage: Int,
        quoteAnchor: String,
    ) {
        val turn = CollectionQaEngine.ask(
            library = lib,
            collectionId = collectionId,
            question = question,
            currentBookId = book.id,
            remoteAsk = { payload -> stanceReplyForBlock(payload, book, quoteAnchor, "Verified claim.") },
        ).getOrThrow()
        assertEquals(1, turn.sentences.size, "Expected 1 verified sentence for '$question'")
        val cite = turn.sentences.first().citation
        assertEquals(book.id, cite.bookId)
        assertEquals(expectedPage, cite.page)
        val pageObj = book.page(expectedPage)!!
        assertTrue(cite.startUtf16 in 0 until cite.endUtf16, "Expected non-empty highlight span for '$question'")
        val rawSlice = pageObj.text.substring(cite.startUtf16, cite.endUtf16)
        assertEquals(SentenceCitationGate.normalizeText(cite.quoteAnchor), SentenceCitationGate.normalizeText(rawSlice))
        val passage = SentenceCitationGate.locatePassageInPage(book.id, pageObj, cite.quoteAnchor)
        assertTrue(
            passage != null && passage.page == expectedPage &&
                passage.start == cite.startUtf16 && passage.end == cite.endUtf16 &&
                passage.text == rawSlice,
        )
    }

    @Test
    fun realCorpusThreeClassicsHitDirectEvidencePages() = runBlocking {
        val envDir = System.getProperty("coach.corpus.dir") ?: System.getenv("COACH_CORPUS_DIR")
        val corpusRoot = if (envDir != null) {
            Path.of(envDir)
        } else {
            Path.of(System.getProperty("user.home"), "Coach/materials/public-corpus/nonfiction")
        }
        assumeTrue("Requires local public-corpus nonfiction EPUBs", Files.isDirectory(corpusRoot))
        val root = Files.createTempDirectory("coach-ton1966-real-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"), ocr = BookOcr { _, _ -> "" }, lazyPdfExtras = true)
            val prince = lib.importBook(corpusRoot.resolve("the-prince/the-prince.epub"))
            val leviathan = lib.importBook(corpusRoot.resolve("leviathan/leviathan.epub"))
            val republic = lib.importBook(corpusRoot.resolve("plato-republic/plato-republic.epub"))
            val liberty = lib.importBook(corpusRoot.resolve("on-liberty/on-liberty.epub"))

            for (b in listOf(prince, leviathan, republic, liberty)) {
                lib.save(b.copy(readingPage = b.pages.size))
            }

            fun topHit(q: String): CollectionQaBlock {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for '$q'")
                return bundle.blocks.first()
            }

            // 1. The Prince: p.63 (not p.19; cover wrapper page excluded since TON-1969)
            for (q in listOf("How to judge a prince from his choice of ministers?", "如何从选任大臣判断君主")) {
                val top = topHit(q)
                assertEquals(prince.id, top.bookId, "Top book for '$q' was ${top.shortLabel} p.${top.page}")
                assertEquals(63, top.page, "Expected The Prince p.63 for '$q', got p.${top.page}")
            }
            assertCitationHighlightsSentence(
                lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, prince,
                question = "How to judge a prince from his choice of ministers?",
                expectedPage = 63,
                quoteAnchor = "The choice of servants is of no little importance to a prince",
            )

            // 2. Leviathan: p.78 (not p.94)
            for (q in listOf("What is the difference between covenant and contract?", "契约与合同的区别")) {
                val top = topHit(q)
                assertEquals(leviathan.id, top.bookId, "Top book for '$q' was ${top.shortLabel} p.${top.page}")
                assertEquals(78, top.page, "Expected Leviathan p.78 for '$q', got p.${top.page}")
            }

            // 3. Plato's Republic: p.207 (not p.164)
            for (q in listOf("justice in the city and each doing their own work", "城邦正义与各司其职")) {
                val top = topHit(q)
                assertEquals(republic.id, top.bookId, "Top book for '$q' was ${top.shortLabel} p.${top.page}")
                assertEquals(207, top.page, "Expected Plato's Republic p.207 for '$q', got p.${top.page}")
            }

            // 4. Out-of-book Chinese refusal
            val outZh = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "量子纠缠与区块链共识")
            assertTrue(outZh.blocks.isEmpty(), "Expected 0 blocks for out-of-book Chinese query")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun virtualReadLibraryCoversPagesBeyond33WithoutReadingAdvanceAndHandlesPhysicsWorkAndEconOpportunityCost() {
        val root = Files.createTempDirectory("coach-ton2013-beyond33-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))
            val physicsPages = (1..300).map { p ->
                when (p) {
                    3 -> "Contents\n1.1 Mechanics Overview ........ 15\n7.1 Mechanical Work Basics ........ 279\n7.2 Moving Objects ........ 285\n8.1 Collisions ........ 310\n9.1 Torque ........ 340"
                    18 -> "# Chapter 1 Orientation\nStudents work together in lab teams and work through practice worksheets."
                    279 -> "# 7.1 Mechanical Work Basics\nMechanical work is defined as pushing a heavy crate across a level floor so a steady force shifts it through a measured displacement, transferring energy counted in joules (J)."
                    299 -> "Index\nacceleration, 42, 45\nenergy, 279, 280, 285\nforce, 120, 279\nwork, 279, 280, 281, 282\nwork-energy rule, 285\nvelocity, 40"
                    else -> "General synthetic mechanics notes on page $p about clocks, rulers, and trajectories."
                }
            }
            val physics = lib.importBook(
                root.resolve("synthetic-physics.md").also {
                    Files.writeString(it, physicsPages.joinToString("\n\u000c\n"))
                },
            )
            val econPages = (1..120).map { p ->
                when (p) {
                    2 -> "Contents\n1.1 Tradeoffs Overview ........ 19\n2.1 Everyday Choices ........ 38\n2.2 Comparing Options ........ 39\n3.1 Market Prices ........ 60\n4.1 Responsiveness ........ 95"
                    20 -> "# Chapter 1 Orientation\nHouseholds plan monthly budgets when time and money are scarce."
                    38 -> "# 2.1 Everyday Choices\nOpportunity cost is defined as the next-best option a person gives up when choosing one plan over another, such as lost wages from skipping a shift to study."
                    119 -> "Index\nbudget line, 37, 38\ndemand, 60, 61\nopportunity cost, 38, 39, 40, 41\nscarcity, 20, 38\nsupply, 62, 63\nutility, 42"
                    else -> "General synthetic trade notes on page $p about bakers, farms, and shops."
                }
            }
            val econ = lib.importBook(
                root.resolve("synthetic-economics.md").also {
                    Files.writeString(it, econPages.joinToString("\n\u000c\n"))
                },
            )

            // Explicitly keep readingPage within the first 20 pages (simulating freshly imported textbooks).
            lib.save(physics.copy(readingPage = 20))
            lib.save(econ.copy(readingPage = 20))

            // 1. Physics "功" (p279) must be retrieved beyond p33 and beat p18/TOC/Index
            for (q in listOf("物理中的功是什么？", "功的定义是什么？", "什么是功？", "What is mechanical work?")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = physics.id)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for physics query '$q'")
                assertEquals(279, bundle.blocks.first().page, "Expected physics p.279 at rank #1 for '$q', got ${bundle.blocks.map { it.page }}")
            }

            // 2. Economics "机会成本" (p38) must be retrieved beyond p33 and beat TOC/Index
            for (q in listOf("什么是机会成本？", "机会成本的定义", "What is opportunity cost?")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = econ.id)
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for econ query '$q'")
                assertEquals(38, bundle.blocks.first().page, "Expected econ p.38 at rank #1 for '$q', got ${bundle.blocks.map { it.page }}")
            }

            // 3. Common compound "功能" must NOT falsely expand to physics "work"
            val compoundBundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "这个系统的功能是什么？", currentBookId = physics.id)
            assertTrue(compoundBundle.blocks.isEmpty(), "Expected '功能' not to falsely match English physics 'work', got ${compoundBundle.blocks.map { it.page }}")

            // 4. Out-of-book question still returns 0 blocks (refusal preserved)
            val outBundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "2043 年虚构的 ZYXQ-7741 电池容量是多少毫安时？", currentBookId = physics.id)
            assertTrue(outBundle.blocks.isEmpty(), "Out-of-book query must retrieve 0 blocks")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun definitionQuestionPrefersDefinitionBodyOverGlossaryAndExercises() {
        val root = Files.createTempDirectory("coach-ton2013-definition-body-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"))
            val pages = (1..60).map { p ->
                when (p) {
                    20 -> "# 4.1 Force and Motion\nWork done by friction warms the brake pads of a bicycle.\nThe work done by the rider grows on a hill."
                    40 -> "# 5.1 Work: The Physics Definition\nIn physics, the work on a cart by a steady push is defined to be the push times the distance the cart moves along that push."
                    41 -> "# 5.1 Work: The Physics Definition\nWork done can be positive or negative, depending on whether the push points along the motion."
                    55 -> "Glossary\nwork done: the push times the distance moved along it\nwork done by friction: energy lost as heat\nSection Summary\nWork done is the push times the distance moved along it."
                    56 -> "Problems & Exercises\nHow much work done is needed to lift a box? Find the work done by the rider on the hill."
                    else -> "General synthetic notes on page $p about carts, ramps, and clocks."
                }
            }
            val book = lib.importBook(
                root.resolve("synthetic-work-definition.md").also { Files.writeString(it, pages.joinToString("\n\u000c\n")) },
            )
            lib.save(book.copy(readingPage = 10))

            for (q in listOf("功的定义是什么？", "物理中的功是什么？", "What is the definition of work?")) {
                val got = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = book.id)
                    .blocks.map { it.page }
                assertTrue(got.isNotEmpty(), "Expected blocks for '$q'")
                assertTrue(got.first() in 40..41, "Definition section body p40-41 must rank first for '$q', got $got")
                assertTrue(40 in got, "Definition sentence page p40 must be a candidate for '$q', got $got")
                val firstApparatus = got.indexOfFirst { it == 55 || it == 56 }
                assertTrue(firstApparatus == -1 || firstApparatus > got.indexOf(40), "Glossary/exercise pages must follow the body for '$q', got $got")
            }

            // Asking for the glossary itself keeps the glossary page reachable.
            val glossary = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "术语表里功的定义是什么？", currentBookId = book.id)
                .blocks.map { it.page }
            assertTrue(55 in glossary, "Glossary request must still retrieve p55, got $glossary")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun unreadNovelEndingStaysHiddenWhenAnotherBookIsUnclassified() {
        val root = Files.createTempDirectory("coach-ton2013-fiction-mixed-")
        try {
            val directory = root.resolve("lib")
            val lib = TextbookLibrary(directory, todayCardEnabled = false, stanceSourceOverride = ForcedFileBookStanceSource(directory))
            val novelPages = (1..60).map { page ->
                if (page == 60) "# Epilogue\nThe obsidian coronation reveals the secret identity of the heir."
                else "# Part $page\nThe townspeople gather to watch the afternoon parade."
            }
            val novel = lib.importBook(
                root.resolve("novel.md").also { Files.writeString(it, novelPages.joinToString("\n\u000c\n")) },
            )
            val textbookPages = (1..50).map { page ->
                if (page == 42) "# Chapter 4\nOpportunity cost is defined as the next-best alternative forgone."
                else "# Section $page\nGeneral textbook discussion on page $page."
            }
            val plain = lib.importBook(
                root.resolve("plain.md").also { Files.writeString(it, textbookPages.joinToString("\n\u000c\n")) },
            )
            Files.writeString(
                lib.directory.resolve(ForcedFileBookStanceSource.FILE_NAME),
                """{"${novel.id}":{"defaultStance":"original","guards":["fiction"]}}""",
            )
            lib.save(novel.copy(readingPage = 2))
            lib.saveReadSpot(novel.id, 2, 0)
            lib.save(plain.copy(readingPage = 1))

            // Mixed library: novel is classified as FICTION (readThroughPage=2) while plain is unclassified.
            val novelBundle = CollectionQaRetriever.retrieve(
                lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "What is the obsidian coronation?", currentBookId = novel.id,
            )
            assertFalse(novelBundle.allStancesDetermined)
            assertTrue(novelBundle.blocks.none { it.bookId == novel.id && it.page > 2 },
                "Fiction book read to page 2 must never leak page 60: ${novelBundle.blocks.map { it.page }}")

            // Meanwhile the unclassified textbook in the same library still searches beyond page 33!
            val plainBundle = CollectionQaRetriever.retrieve(
                lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "什么是机会成本？", currentBookId = plain.id,
            )
            assertFalse(plainBundle.allStancesDetermined)
            assertTrue(plainBundle.blocks.any { it.bookId == plain.id && it.page == 42 },
                "Non-fiction book must still retrieve p.42, got ${plainBundle.blocks.map { it.page }}")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun realOpenStaxPhysicsWorkAndEconomicsOpportunityCostRetrieveBodyPagesBeyond33() {
        val envCorpus = System.getenv("COACH_MAP_PUBLIC_CORPUS")
        assumeTrue("Set COACH_MAP_PUBLIC_CORPUS to run real OpenStax PDF retrieval check", !envCorpus.isNullOrBlank())
        val textbooksDir = Path.of(envCorpus, "textbooks")
        val physicsPdf = textbooksDir.resolve("openstax-college-physics/college-physics.pdf")
        val econPdf = textbooksDir.resolve("openstax-economics-2e/principles-of-economics-2e.pdf")
        assumeTrue("Requires local OpenStax physics & economics PDFs", Files.isRegularFile(physicsPdf) && Files.isRegularFile(econPdf))

        val root = Files.createTempDirectory("coach-ton2013-openstax-")
        try {
            val lib = TextbookLibrary(root.resolve("lib"), ocr = BookOcr { _, _ -> "" }, streamPdfExtras = true, lazyPdfExtras = true)
            val econStaged = lib.stageBookImportTier0(econPdf)
            val econ = lib.indexBookTier1(econStaged.book.id)
            val physicsStaged = lib.stageBookImportTier0(physicsPdf)
            val physics = lib.indexBookTier1(physicsStaged.book.id)

            // Do NOT advance readingPage — keep default initial import readingPage (~p15-p33)!
            assertTrue(econ.readingPage <= 33, "Expected default econ readingPage <= 33, got ${econ.readingPage}")
            assertTrue(physics.readingPage <= 33, "Expected default physics readingPage <= 33, got ${physics.readingPage}")

            for (q in listOf("什么是机会成本？", "What is opportunity cost?")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = econ.id)
                val pages = bundle.blocks.map { it.page }
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for OpenStax Economics '$q'")
                assertTrue(pages.any { it in 35..50 }, "Expected Economics opportunity cost body page near p38 for '$q', got $pages")
            }

            for (q in listOf("物理中的功是什么？", "功的定义", "功的定义是什么？", "What is the scientific definition of work?")) {
                val bundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, q, currentBookId = physics.id)
                val pages = bundle.blocks.map { it.page }
                assertTrue(bundle.blocks.isNotEmpty(), "Expected blocks for OpenStax Physics '$q'")
                assertTrue(pages.any { it in 270..295 }, "Expected Physics work body page near p279 for '$q', got $pages")
                // TON-2013 second return: section 7.1 body (p279-283) must lead and its definition page (p279-281)
                // must be a candidate, not the p319 glossary / summary.
                assertTrue(pages.first() in 279..283, "Expected Physics 7.1 work section body first for '$q', got $pages")
                assertTrue(pages.any { it in 279..281 }, "Expected Physics 7.1 work definition p279-281 among candidates for '$q', got $pages")
                assertFalse(319 in pages, "Chapter glossary/summary p319 must not be a candidate for '$q', got $pages")
            }

            val outBundle = CollectionQaRetriever.retrieve(lib, CollectionQaVirtualCollections.READ_LIBRARY_ID, "2043 年虚构的 ZYXQ-7741 电池容量是多少毫安时？", currentBookId = physics.id)
            assertTrue(outBundle.blocks.isEmpty(), "Out-of-book query on OpenStax must retrieve 0 blocks")
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}

internal fun stanceReplyForBlock(
    payload: JsonObject,
    book: Textbook,
    quote: String,
    claim: String,
    block: JsonObject = payload.getValue("blocks").jsonArray.first().jsonObject,
): CourseServerCallResult {
    val page = block.getValue("page").jsonPrimitive.int
    val bookId = block.getValue("bookId").jsonPrimitive.content
    require(bookId == book.id)
    val raw = requireNotNull(book.page(page)).text
    val anchor = SentenceCitationGate.verifyOrSnapAnchor(quote, raw)
    require(anchor.verified)
    val cite = StanceCitation("$bookId:p$page", page, anchor.startUtf16, anchor.endUtf16, anchor.canonicalAnchor, bookId, book.title)
    val stance = book.automaticStance.defaultStance
    val label = if (stance == BookStance.CLASSIC) BookStanceCopy.BOOK_CLASSIC_MAIN else BookStanceCopy.BOOK_DEFAULT
    val layer = StanceLayer.Book(label, listOf(StanceBookSentence(claim, listOf(cite))), bookId, book.title)
    val answer = StanceAnswer(stance, listOf(layer), isMixedStance = payload["stance"]?.jsonPrimitive?.content == "mixed")
    return CourseServerCallResult(StanceAnswerCodec.encodeStanceAnswer(answer), null)
}
