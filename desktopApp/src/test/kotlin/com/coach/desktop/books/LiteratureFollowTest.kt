package com.coach.desktop.books

import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDPageLabelRange
import org.apache.pdfbox.pdmodel.common.PDPageLabels
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteratureFollowTest {
    @Test fun printedChainBeatsWrongLabelsAndRejectsALoneFolio() {
        assertEquals(listOf(20, 21, 22, 23), LiteraturePrintedPages.resolve(
            listOf(listOf(20), listOf(21), listOf(22), listOf(23)),
            listOf(21, 22, 23, 24),
        ))
        assertEquals(listOf(20, 21, null, 23, 24), LiteraturePrintedPages.resolve(
            listOf(listOf(20), listOf(21), listOf(99), listOf(23), listOf(24)),
            emptyList(),
        ))
        assertEquals(listOf(20, 21, 22), LiteraturePrintedPages.resolve(
            listOf(listOf(20), emptyList(), listOf(22)),
            emptyList(),
        ))
        assertEquals(listOf(null, null), LiteraturePrintedPages.resolve(
            listOf(emptyList(), emptyList()),
            listOf(147, 148),
        ))
        assertEquals(listOf(null), LiteraturePrintedPages.resolve(listOf(listOf(55)), listOf(55)))
        assertEquals(listOf(20, 21, 22, 23), LiteraturePrintedPages.resolve(
            listOf(listOf(20), listOf(21), emptyList(), emptyList()),
            listOf(20, 21, 22, 23),
        ))
        assertEquals(listOf(147, 148, null, 150), LiteraturePrintedPages.resolve(
            listOf(listOf(147), emptyList(), listOf(999), listOf(150)),
            emptyList(),
        ))
        assertEquals(listOf(147, 148, 149, 150), LiteraturePrintedPages.resolve(
            listOf(listOf(147), emptyList(), emptyList(), listOf(150)),
            listOf(100, 101, 102, 103),
        ))
        assertEquals(listOf(147), LiteraturePrintedPages.headerCandidates("The Historical Journal 147\nThe body starts here."))
        assertEquals(emptyList(), LiteraturePrintedPages.headerCandidates("The Historical Journal 2002\nThe body starts here."))
        assertEquals("第 20 页", LiteraturePrintedPages.display(2, 20))
        assertEquals("PDF 第 2 页", LiteraturePrintedPages.display(2, null))
        assertFalse("印刷第" in LiteraturePrintedPages.display(2, 20))
        assertFalse("印刷页码" in LiteraturePrintedPages.display(2, null))
        assertNull(LiteraturePrintedPages.parseFolio("xiv"))
        assertNull(LiteraturePrintedPages.parseFolio("HUNTER 1989"))
        assertEquals(20, LiteraturePrintedPages.parseFolio("p. 20"))
        assertEquals(147, LiteraturePrintedPages.rangeStart("Notes Rec. R. Soc. Lond. 56 (2) 147-166"))
        assertEquals(147, LiteraturePrintedPages.rangeStart("147\u2013163"))
        assertNull(LiteraturePrintedPages.rangeStart("Vol. 56, No. 2 (May, 2002)"))
        assertEquals(
            listOf(147),
            LiteraturePrintedPages.headerCandidates("Notes Rec. R. Soc. Lond. 147-166\nThe body starts here."),
        )
        assertEquals(
            emptyList(),
            LiteraturePrintedPages.headerCandidates(
                """
                Journal cover
                Author(s): A Keeper
                Source: Notes and Records, pp. 147-163
                Published by: Royal Society
                Stable URL: https://example.test/stable
                Downloaded from the archive on Tuesday.
                """.trimIndent(),
            ),
        )
        // The page before a folio chain can take its own label. A cover further back stays empty.
        assertEquals(
            listOf(null, 147, 148, 149),
            LiteraturePrintedPages.resolve(
                listOf(emptyList(), emptyList(), listOf(148), listOf(149)),
                listOf(999, 147, 148, 149),
            ),
        )
    }

    @Test fun runningHeaderIsNotASectionTitle() {
        val book = paper(
            """
            The Historical Journal
            Introduction
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            """
            The Historical Journal
            The Argument
            However the catalog argued that evidence confirmed a narrower claim about custody.
            Readers still cite the register when they reconstruct that custody.
            """.trimIndent(),
            """
            The Historical Journal
            Conclusion
            The final inventory claimed that the collection remained intact after the move.
            Scholars can still trace each object back to the original shelf mark.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        assertEquals(listOf("Introduction", "The Argument", "Conclusion"), sections.map { it.title })
        assertTrue(sections.all { "Journal" !in it.title && "HUNTER" !in it.title })
        assertTrue(sections.all { it.sentences.isNotEmpty() })
    }

    @Test fun captionsNotesAndSplitHeadersAreNotSections() {
        val book = paper(
            """
            The Historical Journal
            Fig. 1 The cabinet
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            """
            The Historical Journal
            confirmed the provenance12
            However the archive argued that custody changed after the second inspection.
            Patrons recorded the missing labels before the committee adjourned for summer.
            """.trimIndent(),
            """
            T h e H i s t o r i c a l
            The society retained duplicate minutes so later readers could check the chain.
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            """.trimIndent(),
            """
            The Historical Journal
            Notes
            Smith, Title (London, 1989), pp. 12-14.
            The keeper argued that the repository preserved provenance across the last decade.
            """.trimIndent(),
        )
        val candidates = LiteraturePassages.extractCandidates(book)
        val sections = LiteratureSections.build(book, candidates)
        val titles = sections.map { it.title }
        assertTrue(sections.isNotEmpty(), titles.toString())
        assertTrue(titles.none { title ->
            val lower = title.lowercase()
            "fig" in lower || "notes" in lower || "historical" in lower
        }, titles.toString())
        assertTrue(sections.none { section -> section.sentences.any { "pp." in it.quote } }, titles.toString())
        assertTrue(titles.all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
    }

    @Test fun aSentenceContinuedOnTheNextPageIsNotAStop() {
        val book = paper(
            "The keeper argued that the repository preserved provenance across the opening inspection without a stop",
            """
            Preserved provenance across the later inspections and stayed intact.
            The keeper argued that the repository preserved provenance across decades.
            However the archive argued that custody changed after the second inspection.
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            Witnesses confirmed that written evidence stayed intact during inspections.
            Readers still cite the register when they reconstruct that custody.
            """.trimIndent(),
        )
        val candidates = LiteraturePassages.extractCandidates(book)
        val sections = LiteratureSections.build(book, candidates)
        val quotes = sections.flatMap { it.sentences }.map { it.quote }
        assertTrue(quotes.isNotEmpty())
        assertTrue(quotes.none { it.startsWith("Preserved provenance") })
        assertTrue(quotes.any { it.startsWith("The keeper argued") })
    }

    @Test fun onlyAnAbstractHeadingStagesTheRest() {
        val book = paper(
            """
            The Historical Journal
            Abstract
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            """
            The Historical Journal
            Confirmed The Provenance12
            However the archive argued that custody changed after the second inspection.
            Patrons recorded the missing labels before the committee adjourned for summer.
            Members compared each specimen with the custody ledger before the annual meeting.
            """.trimIndent(),
            """
            The Historical Journal
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            The society retained duplicate minutes so later readers could check the chain.
            Clerks copied the accession numbers into a second volume that winter.
            Scholars still cite that inventory when they reconstruct the collection.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        assertEquals("Abstract", titles.first(), titles.toString())
        assertTrue(titles.none { "Provenance" in it || "12" in it }, titles.toString())
        assertTrue(titles.drop(1).all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
        assertTrue(sections.first().sentences.none { it.quote.startsWith("However") })
    }

    @Test fun catalogLineIsNotASectionTitle() {
        val book = paper(
            """
            Published in print: 23 September 2004
            This version: 2006
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            However the archive argued that custody changed after the second inspection.
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            Readers still cite the register when they reconstruct that custody.
            Scholars can still trace each object back to the original shelf mark.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        assertTrue(titles.none { "published" in it.lowercase() || "version" in it.lowercase() }, titles.toString())
        assertTrue(titles.all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
    }

    @Test fun paperWithoutHeadingsSplitsIntoArgumentStages() {
        val pages = noHeadingPages()
        val book = paper(*pages.toTypedArray())
        val candidates = LiteraturePassages.extractCandidates(book)
        assertEquals(12, candidates.size)
        val sections = LiteratureSections.build(book, candidates)
        assertTrue(sections.size in 3..8, "Expected 3..8 stages, got ${sections.size}")
        assertTrue(sections.size != pages.size, "Stages must not be one section per page")
        assertEquals(listOf("提出问题", "转折", "收束"), sections.map { it.title })
        assertTrue(sections.all { "Journal" !in it.title })
        assertEquals(candidates.size, sections.sumOf { it.sentences.size })
    }

    @Test fun quoteMapMatchesNormalizerAndRejectsADifferentSentence() {
        val samples = listOf(
            "trans-\nformed the archive.",
            "The \uFB01le was \u201Cquoted\u201D.",
            "hello   world .",
            "a - b stayed intact.",
            "soft\u00ADhyphen word.",
            "long \u017F was used.",
            "  spaced   out  ",
            "well-known result.",
            "a\u2013b range.",
            "full\uFF0Cwidth\uFF0E",
        )
        for (sample in samples) {
            assertEquals(LiteratureTextNorm.normalize(sample), LiteratureQuoteMap.normalize(sample), sample)
        }
        val hyphenated = BookPage(1, "The record was trans-\nformed by witnesses today.")
        val hyphenQuote = "The record was transformed by witnesses today."
        val hyphenHit = assertNotNull(LiteratureQuoteMap.toPassage("b", hyphenated, hyphenQuote))
        assertEquals(hyphenated.text.substring(hyphenHit.start, hyphenHit.end), hyphenHit.text)
        assertEquals(hyphenQuote, LiteratureTextNorm.normalize(hyphenHit.text))

        val spaced = BookPage(1, "The keeper   argued that provenance stayed intact.")
        val spacedQuote = "The keeper argued that provenance stayed intact."
        val spacedHit = assertNotNull(LiteratureQuoteMap.toPassage("b", spaced, spacedQuote))
        assertEquals(spaced.text.substring(spacedHit.start, spacedHit.end), spacedHit.text)
        assertEquals(spacedQuote, LiteratureTextNorm.normalize(spacedHit.text))

        val page = BookPage(1, "The keeper argued that provenance stayed intact across decades.")
        assertNull(LiteratureQuoteMap.toPassage("b", page, "The keeper denied that provenance stayed intact across decades."))
    }

    @Test fun syntheticPdfsKeepPrintedPagesQuotesAndStops() {
        val root = Files.createTempDirectory("coach-follow-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val headed = library.importBook(headingPdf(root))
            val plain = library.importBook(plainPdf(root))
            val folio = library.importBook(folioPdf(root))
            val jstor = library.importBook(LiteratureGuideFixture.jstorWrongPageLabelsPdf(root))
            val facing = library.importBook(LiteratureGuideFixture.facingAndMarginaliaPdf(root))

            val headedPaper = LiteratureFollow.load(library, headed.id)
            assertEquals(listOf("Introduction", "The Argument", "Conclusion"), headedPaper.sections.map { it.title })
            assertTrue(headedPaper.sections.all { "Journal" !in it.title })

            val plainPaper = LiteratureFollow.load(library, plain.id)
            assertTrue(plainPaper.sections.size in 3..8)
            assertTrue(plainPaper.sections.size != 4)
            assertEquals(listOf("提出问题", "转折", "收束"), plainPaper.sections.map { it.title })

            val literatureFolio = library.literatureBook(folio.id)
            assertTrue(literatureFolio.pages.all { page -> page.guideRegions.all { it.printedPage == null } })
            assertEquals(listOf(20, 21, 22, 23), library.literaturePageNumbers(folio.id))
            assertEquals(listOf(null, null), library.literaturePageNumbers(jstor.id))
            val headerLine = library.importBook(headerLinePdf(root))
            assertEquals(listOf(20, 21, null, 23), library.literaturePageNumbers(headerLine.id))

            val facingPaper = LiteratureFollow.load(library, facing.id)
            assertTrue(facingPaper.sections.all { section ->
                "margin" !in section.title.lowercase() && section.sentences.none { "margin" in it.quote.lowercase() }
            })
            val stop = LiteratureFollow.verifiedStop(
                library,
                facing.id,
                facingPaper.sections.flatMap { it.sentences },
            )
            assertNotNull(stop)
            assertTrue(LiteraturePassages.bodySentence(stop.quote))
            assertFalse("margin" in stop.quote.lowercase())

            for (book in listOf(headed, plain, folio, jstor)) {
                assertQuotesMapOntoReader(library, book.id)
            }
            val facingReader = library.book(facing.id)
            val stopPage = requireNotNull(facingReader.page(stop.pdfPage))
            val stopPassage = assertNotNull(LiteratureQuoteMap.toPassage(facing.id, stopPage, stop.quote))
            assertEquals(stopPage.text.substring(stopPassage.start, stopPassage.end), stopPassage.text)
            assertEquals(LiteratureTextNorm.normalize(stop.quote), LiteratureTextNorm.normalize(stopPassage.text))
            for (candidate in LiteraturePassages.extractCandidates(library.literatureBook(facing.id))) {
                val readerPage = requireNotNull(facingReader.page(candidate.anchor.pdfPage))
                val passage = LiteratureQuoteMap.toPassage(facing.id, readerPage, candidate.anchor.quoteAnchor)
                if (passage == null) {
                    val quoteNorm = LiteratureTextNorm.normalize(candidate.anchor.quoteAnchor)
                    assertFalse(
                        quoteNorm in LiteratureTextNorm.normalize(readerPage.text),
                        "Contiguous reader text should highlight: ${candidate.anchor.quoteAnchor}",
                    )
                } else {
                    assertEquals(readerPage.text.substring(passage.start, passage.end), passage.text)
                    assertFalse("margin" in passage.text.lowercase())
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun stopAcceptsTheArgumentSentenceFromAFakeOcrCheck() {
        val weak = FollowSentence("b", 1, "The plants grew in the shade and stayed green today.")
        val strong = FollowSentence(
            "b",
            1,
            "Therefore the keeper argued that evidence confirmed the claim about provenance.",
        )
        val picked = LiteratureSections.pickStop(listOf(weak, strong)) { true }
        assertEquals(strong.quote, picked?.quote)
        var checks = 0
        val gated = LiteratureSections.pickStop(listOf(weak, strong)) { sentence ->
            checks++
            sentence.quote.startsWith("Therefore")
        }
        assertEquals(strong.quote, gated?.quote)
        assertEquals(1, checks)

        val unmapped = FollowSentence(
            "b",
            4,
            "However the archive argued that custody changed after the second inspection of the cabinets.",
        )
        val mapped = FollowSentence(
            "b",
            4,
            "The keeper argued that the repository preserved provenance across decades.",
        )
        val preferred = LiteratureSections.pickStop(listOf(unmapped, mapped), { it.quote == mapped.quote }) { true }
        assertEquals(mapped.quote, preferred?.quote)
        val fallback = LiteratureSections.pickStop(listOf(unmapped, mapped), { false }) { true }
        assertEquals(unmapped.quote, fallback?.quote)

        var looked = 0
        val many = (1..40).map { index ->
            FollowSentence(
                "b",
                1,
                if (index == 12) {
                    "The keeper argued that the repository preserved provenance across decades of custody."
                } else {
                    "However the archive argued that custody changed after inspection number $index today."
                },
            )
        }
        val early = LiteratureSections.pickStop(many, {
            looked++
            it.quote.startsWith("The keeper argued")
        }) { true }
        assertEquals(many[11].quote, early?.quote)
        assertEquals(12, looked)
    }

    @Test fun readerPageMatchChecksEachPageOnceAndStaysUnderASecond() {
        val pages = (1..12).map { number ->
            val body = (1..80).joinToString("\n") { line ->
                "Filler sentence $line on page $number stays outside the quoted stop.$line extra residue from the facing column"
            }
            number to LiteratureQuoteMap.PageText(body)
        }.toMap()
        val hit = "The keeper argued that the repository preserved provenance across decades of custody."
        val planted = LiteratureQuoteMap.PageText(pages.getValue(4).text + "\n" + hit)
        val sentences = (1..8).flatMap { section ->
            (1..40).map { index ->
                val quote = if (section == 3 && index == 20) hit else
                    "However the archive argued that custody changed after inspection $section $index today."
                val page = if (quote == hit) 4 else ((section + index) % 12) + 1
                FollowSentence("b", page, quote)
            }
        }
        var lookups = 0
        val elapsed = measureTimeMillis {
            val picked = LiteratureSections.pickStop(sentences, { sentence ->
                lookups++
                val page = if (sentence.quote == hit) planted else pages.getValue(sentence.pdfPage)
                page.passage("b", sentence.pdfPage, sentence.quote) != null
            }) { true }
            assertEquals(hit, picked?.quote)
        }
        assertTrue(lookups < sentences.size, "mapped sentence should stop the scan, looked $lookups of ${sentences.size}")
        assertTrue(elapsed < 1000, "reader-page match took ${elapsed}ms over $lookups lookups")
    }

    @Test fun clippedWordBesideAFigureIsNotASection() {
        val book = paper(
            """
            The Historical Journal
            Introduction
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            """
            The Historical Journal
            Display
            The theatre opened its doors for the visiting public that morning.
            The surgeon continued the demonstration after the theatre opened for visitors

            Cheselde
            n stayed beside the plate while the audience watched the demonstration.

            Figure 1. The plate shows the theatre from the gallery.
            Patrons recorded the missing labels before the committee adjourned for summer.
            """.trimIndent(),
            """
            The Historical Journal
            Sociability
            Members compared each specimen with the custody ledger before the annual meeting.
            However the archive argued that custody changed after the second inspection.
            """.trimIndent(),
            """
            The Historical Journal
            The surgeon William
            Cheselde
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        // TON-1970 (#771) wins: a capitalized sentence with no blank line after a finished figure
        // caption stays out of the candidate layer. Cheselde, the clipped word beside the plate, must not become a section name.
        assertEquals(listOf("Introduction", "Display", "Sociability"), titles)
        val display = sections.first { it.title == "Display" }
        assertTrue(display.sentences.size >= 2, display.sentences.map { it.quote }.toString())
        assertTrue(display.sentences.any { "The theatre opened" in it.quote }, display.sentences.map { it.quote }.toString())
        assertTrue(
            display.sentences.any { "watched the demonstration" in it.quote },
            display.sentences.map { it.quote }.toString(),
        )
        assertTrue(display.sentences.none { it.quote.contains("Figure 1") }, display.sentences.map { it.quote }.toString())
        val candidates = LiteraturePassages.extractCandidates(book)
        val pageCandidates = candidates.filter { it.anchor.pdfPage == 2 }
        assertTrue(pageCandidates.isNotEmpty())
        assertTrue(
            pageCandidates.all { candidate ->
                display.sentences.any { candidate.anchor.quoteAnchor in it.quote || it.quote in candidate.anchor.quoteAnchor }
            },
            pageCandidates.map { it.anchor.quoteAnchor }.toString(),
        )
        // "Patrons recorded…" has no blank line after a finished "Figure 1." caption, the same shape as
        // "The dashed line indicates…" after "Figure 2:" which the candidate layer must keep out.
        // Follow does not invent that line. When the candidate layer does return it, the section keeps it.
        val patrons = "Patrons recorded the missing labels before the committee adjourned for summer."
        val at = book.pages[1].text.indexOf(patrons)
        assertTrue(at >= 0)
        val supplied = pageCandidates.first().copy(
            anchor = BookCompanionAnchor(2, "patrons", at, at + patrons.length, patrons),
        )
        val ordered = (candidates + supplied).sortedWith(compareBy({ it.anchor.pdfPage }, { it.anchor.startUtf16 }))
        val kept = LiteratureSections.build(book, ordered)
        val keptDisplay = kept.first { it.title == "Display" }
        assertTrue(keptDisplay.sentences.any { patrons in it.quote }, keptDisplay.sentences.map { it.quote }.toString())
        assertEquals(listOf("Introduction", "Display", "Sociability"), kept.map { it.title })
    }

    @Test fun splitHeaderAndIllustrationGarbageStayOutOfSectionTitles() {
        val book = paper(
            """
            ESTABLISHING THE NEW SCIENCE
            The keeper argued that the repository preserved provenance across the first decade.
            Witnesses confirmed that written evidence stayed intact during the opening inspection.
            Curators separated verified artifacts from hearsay with a bound register.
            """.trimIndent(),
            """
            XQRT PLMN BVCD WKLP
            Members compared each specimen with the custody ledger before the annual meeting.
            However the archive argued that custody changed after the second inspection.
            Patrons recorded the missing labels before the committee adjourned for summer.
            """.trimIndent(),
            """
            ESTAB LIS HING THE NEW SCIENCE
            The society retained duplicate minutes so later readers could check the chain.
            Clerks copied the accession numbers into a second volume that winter.
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            """.trimIndent(),
            """
            ESTABLISHING THE NEW SCIENCE
            Visitors described the cabinets without altering the original shelf marks.
            The final inventory listed every accepted object in the west gallery.
            Scholars still cite that inventory when they reconstruct the collection.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        assertTrue(sections.size in 3..8, titles.toString())
        assertEquals(listOf("提出问题", "转折", "收束"), titles)
        assertTrue(titles.none { "ESTAB" in it || "XQRT" in it || "SCIENCE" in it }, titles.toString())
        assertEquals(12, sections.sumOf { it.sentences.size })
    }

    @Test fun illustrationPageOcrThatStillHasVowelsIsNotASection() {
        val prose = listOf(
            "The keeper argued that the repository preserved provenance across the first decade.",
            "Witnesses confirmed that written evidence stayed intact during the opening inspection.",
            "Curators separated verified artifacts from hearsay with a bound register.",
            "Members compared each specimen with the custody ledger before the annual meeting.",
            "However the archive argued that custody changed after the second inspection.",
            "Patrons recorded the missing labels before the committee adjourned for summer.",
            "The society retained duplicate minutes so later readers could check the chain.",
            "Clerks copied the accession numbers into a second volume that winter.",
            "Therefore the register claimed that evidence confirmed provenance beyond doubt.",
            "Visitors described the cabinets without altering the original shelf marks.",
            "The final inventory listed every accepted object in the west gallery.",
            "Scholars still cite that inventory when they reconstruct the collection.",
        )
        val pages = listOf(
            prose.take(3).joinToString("\n"),
            "Woval Socieiy Londen",
            prose.subList(3, 6).joinToString("\n"),
            "Royail Sociefye Musevm",
            prose.drop(6).joinToString("\n"),
        )
        val book = paper(*pages.toTypedArray())
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        assertTrue(sections.size in 3..8, titles.toString())
        assertTrue(titles.all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
        assertTrue(titles.none { "Woval" in it || "Royail" in it || "Socieiy" in it }, titles.toString())
        assertEquals(prose.size, sections.sumOf { it.sentences.size })
    }

    @Test fun wrappedChapterTitleIsNotASectionAndTheStopDropsIt() {
        val title = listOf(
            "Between Cabinet Culture",
            "And the Public Sphere",
            "Of Early Instruments",
        )
        val pages = noHeadingPages().toMutableList()
        val opening = pages[0].lines().filter { it != "The Historical Journal" }
        pages[0] = (title + listOf("") + opening).joinToString("\n")
        val book = paper(*pages.toTypedArray())
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val titles = sections.map { it.title }
        assertTrue(sections.size in 3..8, titles.toString())
        assertTrue(titles.none { "Cabinet" in it || "Sphere" in it || "Instruments" in it }, titles.toString())
        val stop = requireNotNull(LiteratureSections.pickStop(sections.first().sentences) { true })
        assertFalse("Between Cabinet Culture" in stop.quote, stop.quote)
        assertFalse(stop.quote.lines().first().trim().startsWith("And the Public"), stop.quote)
        assertTrue(stop.quote.trim().last() == '.')
        val glued = """
            Between Cabinet Culture
            And the Public Sphere
            Of Early "Instruments

            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val trimmed = requireNotNull(LiteratureSections.pickStop(listOf(FollowSentence("b", 3, glued))) { true })
        assertFalse("Between Cabinet Culture" in trimmed.quote, trimmed.quote)
        assertFalse("Instruments" in trimmed.quote, trimmed.quote)
        assertTrue(trimmed.quote.startsWith("The keeper argued"), trimmed.quote)

        val quotedPages = noHeadingPages().toMutableList()
        val quotedBody = listOf(
            "The keeper argued that the repository preserved",
            "provenance across decades of careful custody.",
        ) + quotedPages[0].lines().filter { it != "The Historical Journal" }.drop(1)
        quotedPages[0] = (
            listOf("Between Cabinet Culture", "And the Public Sphere", "Of Early \"Instruments", "") + quotedBody
            ).joinToString("\n")
        val quotedBook = paper(*quotedPages.toTypedArray())
        val quotedTitles = LiteratureSections.build(quotedBook, LiteraturePassages.extractCandidates(quotedBook)).map { it.title }
        assertTrue(quotedTitles.size in 3..8, quotedTitles.toString())
        assertTrue(quotedTitles.none { "Cabinet" in it || "Sphere" in it || "Instruments" in it }, quotedTitles.toString())
    }

    @Test fun authorAndAffiliationDoNotLetTheAbstractSwallowThePaper() {
        val swallowed = paper(
            """
            Alice Marples
            University of Bristol
            Abstract
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            *noHeadingPages().drop(1).toTypedArray(),
        )
        val sections = LiteratureSections.build(swallowed, LiteraturePassages.extractCandidates(swallowed))
        val titles = sections.map { it.title }
        assertEquals("Abstract", titles.first(), titles.toString())
        assertTrue(titles.none { "Marples" in it || "University" in it || "Bristol" in it }, titles.toString())
        assertTrue(titles.drop(1).all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
        assertTrue(sections.first().sentences.all { it.pdfPage == 1 }, sections.first().sentences.map { it.pdfPage }.toString())
        assertTrue(sections.first().sentences.none { it.quote.startsWith("However") })
        assertTrue(sections.drop(1).sumOf { it.sentences.size } > sections.first().sentences.size)

        val outlined = paper(
            """
            Abstract
            The keeper argued that the repository preserved provenance across decades.
            Witnesses confirmed that written evidence stayed intact during inspections.
            """.trimIndent(),
            """
            Introduction
            However the archive argued that custody changed after the second inspection.
            Patrons recorded the missing labels before the committee adjourned for summer.
            """.trimIndent(),
            """
            The Economy of Curiosity
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            Scholars still cite that inventory when they reconstruct the collection.
            """.trimIndent(),
        )
        assertEquals(
            listOf("Abstract", "Introduction", "The Economy of Curiosity"),
            LiteratureSections.build(outlined, LiteraturePassages.extractCandidates(outlined)).map { it.title },
        )
    }

    @Test fun catalogLinesAndAuthorBylineAreNotSectionTitles() {
        val pages = noHeadingPages().toMutableList()
        pages[0] = """
            REFERENCE ARTICLE
            Michael Hunter
            Subject: Biographical Studies
            The keeper argued that the repository preserved provenance across the first decade.
            Witnesses confirmed that written evidence stayed intact during the opening inspection.
            Curators separated verified artifacts from hearsay with a bound register.
        """.trimIndent()
        val sections = LiteratureSections.build(paper(*pages.toTypedArray()), LiteraturePassages.extractCandidates(paper(*pages.toTypedArray())))
        val titles = sections.map { it.title }
        assertTrue(titles.none {
            val lower = it.lowercase()
            "subject" in lower || "reference" in lower || "hunter" in lower || "biographical" in lower
        }, titles.toString())
        assertTrue(titles.all { it == "提出问题" || it == "转折" || it == "收束" || it.startsWith("第 ") }, titles.toString())
        assertTrue(sections.size in 3..8, titles.toString())
    }

    @Test fun blankLineInsideAPageDoesNotMakeAStopFromHalfASentence() {
        val book = paper(
            """
            The keeper argued that the repository preserved provenance across the opening inspection without a stop

            Michael Hunter continued the same sentence after the blank line in the middle of the page.
            The keeper argued that the repository preserved provenance across decades.
            However the archive argued that custody changed after the second inspection.
            Therefore the register claimed that evidence confirmed provenance beyond doubt.
            Witnesses confirmed that written evidence stayed intact during inspections.
            Readers still cite the register when they reconstruct that custody.
            """.trimIndent(),
        )
        val sections = LiteratureSections.build(book, LiteraturePassages.extractCandidates(book))
        val quotes = sections.flatMap { it.sentences }.map { it.quote }
        assertTrue(quotes.none { it.startsWith("Michael Hunter") }, quotes.toString())
        assertTrue(quotes.any { it.startsWith("The keeper argued that the repository preserved provenance across decades") })
        val stop = LiteratureSections.pickStop(sections.flatMap { it.sentences }) { true }
        assertNotNull(stop)
        assertFalse(stop.quote.startsWith("Michael Hunter"))
        assertTrue(stop.quote.trim().last() == '.')
    }

    @Test fun displayTitleDecodesEntitiesAndPrefersPaperTitleOverFileSlug() {
        val entity = paper("Abstract\nThe keeper argued that the repository preserved provenance across decades.").copy(
            title = "Society&#x2019;s Curiosity",
        )
        val decoded = literatureDisplayTitle(entity)
        assertTrue("\u2019" in decoded, decoded)
        assertFalse("&#x" in decoded, decoded)
        val slug = entity.copy(
            title = "Hunter-Between-Cabinet-1989",
            literatureMeta = LiteraturePaperMeta("paper", "Establishing the New Science", "Michael Hunter", "1989"),
        )
        assertEquals("Establishing the New Science", literatureDisplayTitle(slug))
        assertTrue(LiteratureMetadata.isFileSlug("Hunter-Between-Cabinet-1989"))
        assertFalse(LiteratureMetadata.isFileSlug("Society&#x2019;s Curiosity"))
    }

    @Test fun fileSlugPdfUsesTheFrontPageTitle() {
        val root = Files.createTempDirectory("coach-follow-slug-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(slugTitlePdf(root))
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Establishing the New Science", paper.title)
            assertFalse("Hunter-Establishing" in paper.title)
            val second = imported.copy(title = "Marples-Society-Curiosity-2019")
            val shown = literatureDisplayTitle(
                second.copy(literatureMeta = LiteraturePaperMeta(second.id, "Society&#x2019;s Curiosity")),
            )
            assertEquals("Society\u2019s Curiosity", shown)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun chapterTitleBeatsTheCollectionTitleAndPrivateUseIsStripped() {
        val cover = """
            Book title: Establishing the new science: the experience of the
            early Royal Society
            Book author(s):
            A. N. Other
            Pub. year: 1989
        """.trimIndent()
        val plate = "Woval Socieiy Londen"
        val chapter = """
            Notes and Records
            Instruments of the Early Society
            Michael Hunter
            University of Cambridge
            Abstract
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val meta = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, plate, chapter),
        )
        assertEquals("Instruments of the Early Society", meta.title)
        assertFalse("Establishing the new science" in meta.title)
        val boxed = meta.copy(title = meta.title + "\uE000")
        val shown = literatureDisplayTitle(
            paper(chapter).copy(
                title = "Hunter-Between-Cabinet-1989-pp122-155",
                literatureMeta = boxed,
            ),
        )
        assertEquals("Instruments of the Early Society", shown)
        assertFalse('\uE000' in shown)
        assertEquals("Society\u2019s Curiosity", sanitizeDisplayTitle("Society&#x2019;s Curiosity"))
        assertEquals("Founder members", sanitizeDisplayTitle("Founder members\uE000"))
        val wrapped = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            Of Early Instruments
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val wrappedMeta = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-wrapped",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, plate, wrapped),
        )
        assertEquals(
            "Between Cabinet Culture And the Public Sphere Of Early Instruments",
            wrappedMeta.title,
        )
        assertFalse("Establishing the new science" in wrappedMeta.title)
        val quoted = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            Of Early "Instruments
            The keeper argued that the repository preserved
            provenance across decades of careful custody.
        """.trimIndent()
        val quotedMeta = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-quoted",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, plate, quoted),
        )
        assertEquals(
            "Between Cabinet Culture And the Public Sphere Of Early \"Instruments",
            quotedMeta.title,
        )
        val coverTrap = """
            Book title: Establishing the new science: the experience of the
            early Royal Society
            Book author(s):
            A. N. Other
            Pub. year: 1989
            Extract title: Between Cabinet Culture and the
            Early "Instruments
            Copyright Licensing Agency. Reproduced for the University of Bristol.
        """.trimIndent()
        val wrappedBody = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            Of Early "Instruments
            The keeper argued that the repository
            preserved written provenance across
            the opening decades of careful custody
            inside the society galleries
            and later readers could check it.
        """.trimIndent()
        val recovered = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-cover-trap",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(coverTrap, plate, wrappedBody),
        )
        assertEquals(
            "Between Cabinet Culture And the Public Sphere Of Early \"Instruments",
            recovered.title,
        )
        assertFalse(recovered.title == "Early \"Instruments", recovered.title)
        val noSentenceEnd = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            Of Early "Instruments
            ${List(16) { "preserved written provenance across the opening decade" }.joinToString("\n")}
        """.trimIndent()
        val fallback = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-cover-fallback",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(coverTrap, noSentenceEnd),
        )
        assertTrue(fallback.title.startsWith("Establishing the new science"), fallback.title)
        assertFalse("Instruments" in fallback.title, fallback.title)
    }

    @Test fun incidentalCopyrightKeepsTheChapterAndARunningHeaderIsNotTheTitle() {
        val cover = """
            Book title: Establishing the new science: the experience of the
            early Royal Society
            Book author(s):
            A. N. Other
            Pub. year: 1989
            Extract title: Between Cabinet Culture and the
            Early "Instruments
            Copyright Licensing Agency. Reproduced for the University of Bristol.
        """.trimIndent()
        val chapter = """
            Between Cabinet Culture
            And the Public Sphere
            Of Early "Instruments
            The keeper argued that the repository
            preserved the copyright across
            the opening decades of careful custody
            inside the society galleries
            and later readers could check it.
            Copyright of that drawing sits here.
            Figure. Copyright of the plate.
        """.trimIndent()
        val rightsSheet = """
            Copyright Licensing Agency
            All rights reserved for this extract
            Downloaded from the University Library
            Published by the Society under licence
            ISBN 9780000000000
            Permission of the rights holder required
            Between Cabinet Culture
            And the Public Sphere
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val headerOne = """
            Notes and Records 122
            Of the Royal Society
            The keeper argued that the repository preserved provenance across decades of careful custody.
        """.trimIndent()
        val headerTwo = """
            Notes and Records 123
            Of the Royal Society
            Witnesses confirmed that written evidence stayed intact during the opening inspection.
        """.trimIndent()
        val kept = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-incidental-rights",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, chapter, headerOne, headerTwo),
        )
        assertEquals(
            "Between Cabinet Culture And the Public Sphere Of Early \"Instruments",
            kept.title,
        )
        val skipped = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-rights-sheet",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, rightsSheet, headerOne, headerTwo),
        )
        assertTrue(skipped.title.startsWith("Establishing the new science"), skipped.title)
        assertFalse("Notes and Records" in skipped.title, skipped.title)
        assertFalse("Instruments" in skipped.title, skipped.title)
    }

    @Test fun chapterTitleJoinsSplitCapitalsAndDropsTheNoteMark() {
        val cover = """
            Book title: Establishing the new science: the experience of the
            early Royal Society
            Book author(s):
            A. N. Other
            Pub. year: 1989
        """.trimIndent()
        val polished = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            Of Early ROY AL Instruments*†²
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val meta = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-caps",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, polished),
        )
        assertEquals(
            "Between Cabinet Culture And the Public Sphere Of Early ROYAL Instruments",
            meta.title,
        )
        assertFalse("ROY AL" in meta.title, meta.title)
        assertFalse("*" in meta.title || "†" in meta.title || "²" in meta.title, meta.title)
        val affiliationOnly = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            University of Cambridge
        """.trimIndent()
        val rejected = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-affiliation-only",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, affiliationOnly),
        )
        assertTrue(rejected.title.startsWith("Establishing the new science"), rejected.title)
        assertFalse("Instruments" in rejected.title, rejected.title)
        assertFalse("University" in rejected.title, rejected.title)
        val affiliationThenBody = """
            Notes Rec. header
            Between Cabinet Culture
            And the Public Sphere
            University of Cambridge
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val kept = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-affiliation-then-body",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, affiliationThenBody),
        )
        assertEquals("Between Cabinet Culture And the Public Sphere", kept.title)
        assertFalse("University" in kept.title, kept.title)
        val keptShortWords = """
            Notes Rec. header
            Between NEW YORK Culture
            Michael Hunter
            Abstract
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val shortWords = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-short-caps",
            storedTitle = "Hunter-Between-Cabinet-1989-pp122-155",
            sourceFilename = "Hunter-Between-Cabinet-1989-pp122-155.pdf",
            firstPagesText = listOf(cover, keptShortWords),
        )
        assertEquals("Between NEW YORK Culture", shortWords.title)
    }

    @Test fun largeTypeChapterDoesNotNeedAnAffiliation() {
        val cover = """
            Book title: Establishing the new science: the experience of the
            early Royal Society
            Book author(s):
            A. N. Other
            Pub. year: 1989
        """.trimIndent()
        val chapter = """
            Notes Rec. header
            Early ROY AL Instruments*
            The keeper argued that the repository preserved provenance across decades.
        """.trimIndent()
        val textOnly = LiteratureMetadata.extract(
            pdf = null,
            bookId = "hunter-large-text",
            storedTitle = "Hunter-Large-Chapter-1989-pp3-35",
            sourceFilename = "Hunter-Large-Chapter-1989-pp3-35.pdf",
            firstPagesText = listOf(cover, chapter),
        )
        assertTrue(textOnly.title.startsWith("Establishing the new science"), textOnly.title)
        assertFalse("Instruments" in textOnly.title, textOnly.title)
        val root = Files.createTempDirectory("coach-follow-large-chapter-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(largeTypeChapterPdf(root))
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Early ROYAL Instruments", paper.title)
            assertFalse("ROY AL" in paper.title, paper.title)
            assertFalse("*" in paper.title, paper.title)
            assertFalse("University" in paper.title, paper.title)
            assertFalse("Establishing the new" in paper.title, paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun clippedLargeLineLosesToTheChapterThatMatchesTheFileName() {
        val root = Files.createTempDirectory("coach-follow-clipped-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(clippedThenChapterPdf(root))
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Between Cabinet Culture And the Public Sphere", paper.title)
            assertFalse("Random Heading" in paper.title, paper.title)
            assertFalse("Cabinet Pages" in paper.title, paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun pdfAuthorIsNotTheChapterWhenTheFileNameIsThatName() {
        val root = Files.createTempDirectory("coach-follow-author-file-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(authorNamedLikeTheFilePdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("Patterns of Language Change", meta.title)
            assertFalse("Tolkien" in meta.title, meta.title)
            assertFalse(meta.replacesWholeBook)
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Patterns of Language Change", paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun fileNameThatIsTheChapterBeatsTheWholeBook() {
        val root = Files.createTempDirectory("coach-follow-filename-chapter-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(quantumChapterPdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("Quantum Mechanics", meta.title)
            assertFalse("Collected Studies" in meta.title, meta.title)
            assertTrue(meta.replacesWholeBook)
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Quantum Mechanics", paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun numberedFileNameSelectsTheLargeChapter() {
        val root = Files.createTempDirectory("coach-follow-numbered-chapter-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(numberedRoyalSocietyPdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("The Royal Society", meta.title)
            assertFalse("Collected Studies" in meta.title, meta.title)
            assertTrue(meta.replacesWholeBook)
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("The Royal Society", paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun numberedPaperKeepsTheTitlePrintedOnItsFirstPage() {
        val root = Files.createTempDirectory("coach-follow-numbered-paper-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(numberedPaperPdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("Patterns of Language Change", meta.title)
            assertFalse(meta.replacesWholeBook)
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Patterns of Language Change", paper.title)
            assertEquals(paper.title, library.facingTitle(imported.id, imported.title))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun pdfBookTitleStillUsesTheLargeTypeChapter() {
        val root = Files.createTempDirectory("coach-follow-book-in-pdf-info-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(bookTitleInPdfInfoPdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("Early ROYAL Instruments", meta.title)
            assertFalse("Collected Studies" in meta.title, meta.title)
            assertFalse("The Royal Society" == meta.title, meta.title)
            val society = library.importBook(royalSocietyChapterPdf(root))
            val societyMeta = library.literaturePaperMeta(society.id)
            assertEquals("The Royal Society", societyMeta.title)
            assertFalse("Collected Studies" in societyMeta.title, societyMeta.title)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun pdfWorkTitleIsNotReplacedByALargeAuthorLine() {
        val root = Files.createTempDirectory("coach-follow-work-title-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(authorSizedLikeATitlePdf(root))
            val meta = library.literaturePaperMeta(imported.id)
            assertEquals("Scientific Curiosity in the Museum", meta.title)
            assertFalse("Alice Marples" in meta.title, meta.title)
            assertFalse("Another Heading" in meta.title, meta.title)
            val loaded = library.literatureBook(imported.id)
            assertEquals("Scientific Curiosity in the Museum", loaded.literatureMeta?.title)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun importedChapterPdfShowsTheBodyTitleOnTheFollowPage() {
        val root = Files.createTempDirectory("coach-follow-chapter-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val imported = library.importBook(chapterTitlePdf(root))
            val paper = LiteratureFollow.load(library, imported.id)
            assertEquals("Instruments of the Early Society", paper.title)
            assertFalse("Hunter-Between" in paper.title, paper.title)
            assertFalse("Establishing the new" in paper.title, paper.title)
            assertEquals("Instruments of the Early Society", library.facingTitle(imported.id, imported.title))
            val wrapped = library.importBook(wrappedChapterPdf(root))
            val wrappedPaper = LiteratureFollow.load(library, wrapped.id)
            assertEquals(
                "Between Cabinet Culture And the Public Sphere Of Early \"Instruments",
                wrappedPaper.title,
            )
            assertFalse("Establishing the New Science" in wrappedPaper.title, wrappedPaper.title)
            assertEquals(wrappedPaper.title, library.facingTitle(wrapped.id, wrapped.title))
            assertEquals(
                "Society\u2019s Curiosity",
                library.facingTitle(imported.id, "Society&#x2019;s Curiosity"),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun articleRangeAndBuriedFooterBecomePrintedPages() {
        val root = Files.createTempDirectory("coach-follow-folio-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val ranged = library.importBook(articleRangePdf(root))
            assertEquals(listOf(null, 147, 148, 149), library.literaturePageNumbers(ranged.id))
            val buried = library.importBook(buriedFolioPdf(root))
            assertEquals(listOf(147, 148, 149), library.literaturePageNumbers(buried.id))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun quoteMissClearsWhenThePageOrTheBookChanges() {
        val root = Files.createTempDirectory("coach-follow-miss-")
        try {
            val library = TextbookLibrary(root.resolve("library"))
            val first = library.importBook(folioPdf(root))
            val second = library.importBook(plainPdf(root))
            val courseId = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "历史文献", CourseExamProfile(), listOf(first.id, second.id)).first
            }
            val controller = TextbookController(library)
            val missing = "This sentence is not printed on the page at all."
            runBlocking {
                controller.jumpToLiteratureQuote(courseId, first.id, 1, missing)
                assertEquals(LITERATURE_QUOTE_MISS, controller.state.value.literatureQuoteMiss)
                controller.page(1)
                assertEquals(LITERATURE_QUOTE_MISS, controller.state.value.literatureQuoteMiss)
                controller.page(2)
                assertNull(controller.state.value.literatureQuoteMiss)
                controller.jumpToLiteratureQuote(courseId, first.id, 1, missing)
                assertEquals(1, controller.state.value.page)
                assertEquals(LITERATURE_QUOTE_MISS, controller.state.value.literatureQuoteMiss)
                controller.openBook(second.id)
                assertNull(controller.state.value.literatureQuoteMiss)
                assertEquals(second.id, controller.state.value.book?.id)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun assertQuotesMapOntoReader(library: TextbookLibrary, bookId: String) {
        val literature = library.literatureBook(bookId)
        val reader = library.book(bookId)
        val candidates = LiteraturePassages.extractCandidates(literature)
        assertTrue(candidates.isNotEmpty())
        for (candidate in candidates) {
            val readerPage = requireNotNull(reader.page(candidate.anchor.pdfPage))
            val passage = assertNotNull(
                LiteratureQuoteMap.toPassage(bookId, readerPage, candidate.anchor.quoteAnchor),
                candidate.anchor.quoteAnchor,
            )
            assertEquals(readerPage.text.substring(passage.start, passage.end), passage.text)
            assertEquals(
                LiteratureTextNorm.normalize(candidate.anchor.quoteAnchor),
                LiteratureTextNorm.normalize(passage.text),
            )
        }
    }

    private fun paper(vararg pages: String): Textbook = Textbook(
        id = "paper",
        title = "Paper",
        format = "pdf",
        pages = pages.mapIndexed { index, text -> BookPage(index + 1, text, guideRegions = listOf(GuideRegion(text))) },
    )

    private fun noHeadingPages(): List<String> = listOf(
        block(
            "The keeper argued that the repository preserved provenance across the first decade.",
            "Witnesses confirmed that written evidence stayed intact during the opening inspection.",
            "Curators separated verified artifacts from hearsay with a bound register.",
        ),
        block(
            "Members compared each specimen with the custody ledger before the annual meeting.",
            "However the archive argued that custody changed after the second inspection.",
            "Patrons recorded the missing labels before the committee adjourned for summer.",
        ),
        block(
            "The society retained duplicate minutes so later readers could check the chain.",
            "Clerks copied the accession numbers into a second volume that winter.",
            "Therefore the register claimed that evidence confirmed provenance beyond doubt.",
        ),
        block(
            "Visitors described the cabinets without altering the original shelf marks.",
            "The final inventory listed every accepted object in the west gallery.",
            "Scholars still cite that inventory when they reconstruct the collection.",
        ),
    )

    private fun block(vararg sentences: String) = (listOf("The Historical Journal") + sentences).joinToString("\n")

    private fun headingPdf(root: Path): Path = pdf(root, "Heading_Study.pdf", "Heading Study") { _ ->
        val titles = listOf("Introduction", "The Argument", "Conclusion")
        val bodies = listOf(
            listOf(
                "The keeper argued that the repository preserved provenance across decades.",
                "Witnesses confirmed that written evidence stayed intact during inspections.",
            ),
            listOf(
                "However the catalog argued that evidence confirmed a narrower claim about custody.",
                "Readers still cite the register when they reconstruct that custody.",
            ),
            listOf(
                "The final inventory claimed that the collection remained intact after the move.",
                "Scholars can still trace each object back to the original shelf mark.",
            ),
        )
        titles.indices.map { index ->
            listOf(
                "The Historical Journal" to 740f,
                titles[index] to 700f,
                bodies[index][0] to 660f,
                bodies[index][1] to 636f,
            )
        }
    }

    private fun plainPdf(root: Path): Path = pdf(root, "Plain_Study.pdf", "Plain Study") { _ ->
        val sentences = noHeadingPages().map { page ->
            page.lines().filter { it != "The Historical Journal" }
        }
        sentences.map { lines ->
            listOf("The Historical Journal" to 740f) + lines.mapIndexed { index, line -> line to (680f - index * 28f) }
        }
    }

    private fun headerLinePdf(root: Path): Path = pdf(root, "Header_Line.pdf", "Header Line", labelStart = 90) { _ ->
        (0 until 4).map { index ->
            val printed = if (index == 2) 99 else 20 + index
            listOf(
                "The Historical Journal $printed" to 740f,
                "The keeper argued that the repository preserved provenance across decades." to 680f,
                "Witnesses confirmed that written evidence stayed intact during inspections." to 656f,
            )
        }
    }

    private fun chapterTitlePdf(root: Path): Path = pdf(
        root,
        "Hunter-Between-Cabinet-1989-pp122-155.pdf",
        "Hunter-Between-Cabinet-1989-pp122-155",
    ) { _ ->
        listOf(
            listOf(
                "Book title: Establishing the new science: the experience of the" to 740f,
                "early Royal Society" to 720f,
                "Book author(s):" to 690f,
                "A. N. Other" to 670f,
                "Pub. year: 1989" to 650f,
            ),
            listOf(
                "Woval Socieiy Londen" to 400f,
            ),
            listOf(
                "Notes and Records" to 740f,
                "Instruments of the Early Society" to 700f,
                "Michael Hunter" to 670f,
                "University of Cambridge" to 650f,
                "Abstract" to 620f,
                "The keeper argued that the repository preserved provenance across decades." to 590f,
            ),
        )
    }

    private fun wrappedChapterPdf(root: Path): Path = pdf(
        root,
        "Hunter-Wrapped-Chapter-1989-pp3-35.pdf",
        "Hunter-Wrapped-Chapter-1989-pp3-35",
    ) { _ ->
        listOf(
            listOf(
                "Book title: Establishing the new science: the experience of the" to 740f,
                "early Royal Society" to 720f,
                "Book author(s):" to 690f,
                "A. N. Other" to 670f,
                "Pub. year: 1989" to 650f,
                "Extract title: Between Cabinet Culture and the" to 610f,
                "Early \"Instruments" to 590f,
                "Copyright Licensing Agency. Reproduced for the University of Bristol." to 540f,
            ),
            listOf(
                "Woval Socieiy Londen" to 400f,
            ),
            listOf(
                "Notes Rec. header" to 740f,
                "Between Cabinet Culture" to 700f,
                "And the Public Sphere" to 676f,
                "Of Early \"Instruments" to 652f,
                "The keeper argued that the repository" to 600f,
                "preserved written provenance across" to 576f,
                "the opening decades of careful custody" to 552f,
                "inside the society galleries" to 528f,
                "and later readers could check it." to 504f,
            ),
        )
    }

    private fun slugTitlePdf(root: Path): Path = pdf(root, "Hunter-Establishing-Science-1989.pdf", "Hunter-Establishing-Science-1989") { _ ->
        listOf(
            listOf(
                "Establishing the New Science" to 740f,
                "Michael Hunter" to 710f,
                "University of Cambridge" to 680f,
                "Abstract" to 650f,
                "The keeper argued that the repository preserved provenance across decades." to 620f,
            ),
        )
    }

    private fun articleRangePdf(root: Path): Path = pdf(root, "Article_Range.pdf", "Article Range", labelStart = 200) { _ ->
        listOf(
            listOf(
                "Journal cover" to 740f,
                "Author(s): A Keeper" to 710f,
                "Source: Notes and Records pp. 147-163" to 680f,
                "Published by: Royal Society" to 650f,
                "Stable URL: https://example.test/stable" to 620f,
                "Downloaded from the archive on Tuesday." to 590f,
            ),
            listOf(
                "Notes Rec. R. Soc. Lond. 147-166" to 740f,
                "The keeper argued that the repository preserved provenance across decades." to 680f,
                "Witnesses confirmed that written evidence stayed intact during inspections." to 650f,
            ),
            listOf(
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "148" to 36f,
            ),
            listOf(
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "149" to 36f,
            ),
        )
    }

    private fun buriedFolioPdf(root: Path): Path = pdf(root, "Buried_Folio.pdf", "Buried Folio", labelStart = 200) { _ ->
        listOf(
            listOf(
                "Journal footer line without digits." to 18f,
                "Downloaded from the archive on Tuesday." to 40f,
                "147" to 64f,
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "Witnesses confirmed that written evidence stayed intact during inspections." to 430f,
                "Notes Rec header without a number." to 740f,
            ),
            listOf(
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "148" to 36f,
            ),
            listOf(
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "149" to 36f,
            ),
        )
    }

    private fun folioPdf(root: Path): Path = pdf(root, "Folio_Study.pdf", "Folio Study", labelStart = 21) { _ ->
        (0 until 4).map { index ->
            listOf(
                "The keeper argued that the repository preserved provenance across decades." to 400f,
                "${20 + index}" to 36f,
            )
        }
    }

    private data class DrawnLine(val text: String, val y: Float, val size: Float)

    private fun clippedThenChapterPdf(root: Path): Path = pdfSized(
        root,
        "Hunter-Between-Cabinet-1989-pp3-35.pdf",
        "Hunter-Between-Cabinet-1989-pp3-35",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Book title: Establishing the new science: the experience of the", 740f, 12f),
                DrawnLine("early Royal Society", 720f, 12f),
                DrawnLine("Book author(s):", 690f, 12f),
                DrawnLine("A. N. Other", 670f, 12f),
                DrawnLine("Pub. year: 1989", 650f, 12f),
            ),
            listOf(
                DrawnLine("Notes on Random Heading", 740f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 680f, 11f),
                DrawnLine("xqzv plmk wqrn", 620f, 20f),
                DrawnLine("Notes on Cabinet Pages", 590f, 20f),
                DrawnLine("Witnesses confirmed that written evidence stayed intact during inspections.", 540f, 11f),
            ),
            listOf(
                DrawnLine("Notes Rec. header", 750f, 11f),
                DrawnLine("Between Cabinet Culture", 700f, 20f),
                DrawnLine("And the Public Sphere", 670f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 620f, 11f),
            ),
        )
    }

    private fun authorSizedLikeATitlePdf(root: Path): Path = pdfSized(
        root,
        "Marples-Curiosity-Museum-2019.pdf",
        "Scientific Curiosity in the Museum",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Scientific Curiosity in the Museum", 740f, 11f),
                DrawnLine("Alice Marples", 700f, 16f),
                DrawnLine("Notes on Another Heading", 660f, 16f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 610f, 10f),
            ),
        )
    }

    private fun bookTitleInPdfInfoPdf(root: Path): Path = pdfSized(
        root,
        "Early-Royal-Instruments-1989.pdf",
        "Collected Studies in Natural Philosophy",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Collected Studies in Natural Philosophy", 740f, 12f),
                DrawnLine("Book author(s):", 690f, 12f),
                DrawnLine("A. N. Other", 670f, 12f),
            ),
            listOf(
                DrawnLine("Notes Rec. header", 750f, 11f),
                DrawnLine("Early ROY AL Instruments*", 700f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 640f, 11f),
            ),
        )
    }

    private fun authorNamedLikeTheFilePdf(root: Path): Path = pdfSized(
        root,
        "John-Ronald-Reuel-Tolkien.pdf",
        "Patterns of Language Change",
        author = "John Ronald Reuel Tolkien",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Patterns of Language Change", 740f, 12f),
                DrawnLine("John Ronald Reuel Tolkien", 690f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 630f, 11f),
            ),
        )
    }

    private fun quantumChapterPdf(root: Path): Path = pdfSized(
        root,
        "Quantum-Mechanics.pdf",
        "Collected Studies in Natural Philosophy",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Collected Studies in Natural Philosophy", 740f, 12f),
                DrawnLine("Quantum Mechanics", 690f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 630f, 11f),
            ),
        )
    }

    private fun numberedPaperPdf(root: Path): Path = pdfSized(
        root,
        "003.pdf",
        "Patterns of Language Change",
        author = "Ada Palmer",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Patterns of Language Change", 710f, 22f),
                DrawnLine("Ada Palmer", 670f, 11f),
                DrawnLine("The available data include independently recorded changes across many years.", 630f, 11f),
            ),
            listOf(
                DrawnLine("Methods and Materials", 710f, 16f),
                DrawnLine("The survey pooled several hundred observations collected across five regions.", 670f, 11f),
                DrawnLine("The available data include independently recorded changes across many years.", 630f, 11f),
            ),
        )
    }

    private fun numberedRoyalSocietyPdf(root: Path): Path = pdfSized(
        root,
        "chapter-03.pdf",
        "Collected Studies in Natural Philosophy",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("The Royal Society", 700f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 640f, 11f),
            ),
        )
    }

    private fun royalSocietyChapterPdf(root: Path): Path = pdfSized(
        root,
        "The-Royal-Society-1989.pdf",
        "Collected Studies in Natural Philosophy",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Notes Rec. header", 750f, 11f),
                DrawnLine("The Royal Society", 700f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 640f, 11f),
            ),
        )
    }

    private fun largeTypeChapterPdf(root: Path): Path = pdfSized(
        root,
        "Hunter-Large-Chapter-1989-pp3-35.pdf",
        "Hunter-Large-Chapter-1989-pp3-35",
    ) { _ ->
        listOf(
            listOf(
                DrawnLine("Book title: Establishing the new science: the experience of the", 740f, 12f),
                DrawnLine("early Royal Society", 720f, 12f),
                DrawnLine("Book author(s):", 690f, 12f),
                DrawnLine("A. N. Other", 670f, 12f),
                DrawnLine("Pub. year: 1989", 650f, 12f),
            ),
            listOf(
                DrawnLine("Notes Rec. header", 750f, 11f),
                DrawnLine("Early ROY AL Instruments*", 700f, 20f),
                DrawnLine("The keeper argued that the repository preserved provenance across decades.", 640f, 11f),
            ),
        )
    }

    private fun pdf(
        root: Path,
        name: String,
        title: String,
        labelStart: Int? = null,
        pages: (PDDocument) -> List<List<Pair<String, Float>>>,
    ): Path = pdfSized(root, name, title, labelStart) { document ->
        pages(document).map { lines -> lines.map { (text, y) -> DrawnLine(text, y, 12f) } }
    }

    private fun pdfSized(
        root: Path,
        name: String,
        title: String,
        labelStart: Int? = null,
        author: String = "A. Keeper",
        pages: (PDDocument) -> List<List<DrawnLine>>,
    ): Path {
        val path = root.resolve(name)
        PDDocument().use { document ->
            document.documentInformation.title = title
            document.documentInformation.author = author
            val sheets = pages(document)
            sheets.forEach { lines ->
                val sheet = PDPage()
                document.addPage(sheet)
                val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
                PDPageContentStream(document, sheet).use { stream ->
                    for (line in lines) {
                        stream.beginText()
                        stream.setFont(font, line.size)
                        stream.newLineAtOffset(72f, line.y)
                        stream.showText(line.text)
                        stream.endText()
                    }
                }
            }
            if (labelStart != null) {
                val labels = PDPageLabels(document)
                labels.setLabelItem(0, PDPageLabelRange().apply {
                    style = PDPageLabelRange.STYLE_DECIMAL
                    start = labelStart
                })
                document.documentCatalog.pageLabels = labels
            }
            document.save(path.toFile())
        }
        return path
    }
}
