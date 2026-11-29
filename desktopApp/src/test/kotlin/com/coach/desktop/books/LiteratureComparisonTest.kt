package com.coach.desktop.books

import com.coach.desktop.reader.Located
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteratureComparisonTest {
    private val pageOcr = LiteratureOcrVerifier { book, pdfPage -> book.page(pdfPage)?.text.orEmpty() }

    @Test fun threeSyntheticPdfsProduceGroundedTableAndOutline() {
        withPapers(3) { books ->
            val input = LiteratureComparisonInput(books)
            val request = input.request()
            assertEquals("literatureComparison", request["kind"]?.jsonPrimitive?.content)
            val outcome = input.verify(comparisonReply(request, outlineCount = 4), pageOcr)
            val table = requireNotNull(outcome.table)
            assertEquals(3, table.rows.size)
            assertEquals(12, table.audit().tableCells)
            assertEquals(4, table.audit().outlinePoints)
            assertEquals(0, table.audit().pendingCites)
            assertEquals(1.0, table.audit().passRate)
            val claim = table.rows.first().claim
            assertNotNull(claim.source)
            assertTrue(claim.text != claim.source.anchor.quoteAnchor)
            assertTrue(claim.source.anchor.quoteAnchor in table.toMarkdown())
            val edited = table.editClaim(books.first().id, "改成课堂讨论用的主张。")
            assertTrue("改成课堂讨论用的主张。" in edited.toMarkdown())
            assertNotNull(edited.rows.first().claim.source)
        }
    }

    @Test fun sixSyntheticPdfsKeepPendingCellInsteadOfInventing() {
        withPapers(6) { books ->
            val input = LiteratureComparisonInput(books)
            val request = input.request()
            val failed = books.last().id
            val outcome = input.verify(comparisonReply(request, failMethodOf = failed, outlineCount = 3), pageOcr)
            val table = requireNotNull(outcome.table)
            assertEquals(6, table.rows.size)
            assertEquals(24, table.audit().tableCells)
            assertEquals(3, table.audit().outlinePoints)
            val method = table.rows.last().method
            assertEquals(COMPARISON_PENDING, method.text)
            assertNull(method.source)
            assertTrue(method.pending)
            assertTrue(table.audit().pendingCites >= 1)
            assertTrue(table.audit().passRate < 1.0)
            assertTrue(COMPARISON_PENDING in table.toMarkdown())
            val copied = input.verify(comparisonReply(request, copyClaimOf = books.first().id, outlineCount = 3), pageOcr).table
            assertEquals(COMPARISON_PENDING, requireNotNull(copied).rows.first().claim.text)
        }
    }

    @Test fun mismatchedOcrMarksTheCellPending() {
        withPapers(3) { books ->
            val input = LiteratureComparisonInput(books)
            val blank = LiteratureOcrVerifier { _, _ -> "unrelated scan noise" }
            val table = requireNotNull(input.verify(comparisonReply(input.request()), blank).table)
            assertTrue(table.rows.all { it.claim.pending && it.claim.source == null })
            assertEquals(COMPARISON_PENDING, table.rows.first().claim.text)
        }
    }

    @Test fun conflictingRelationDirectionsAreNotShownAsVerified() {
        withPapers(2) { books ->
            val input = LiteratureComparisonInput(books)
            val request = input.request()
            val conflict = requireNotNull(
                input.verify(comparisonReply(request, outlineCount = 3) { index ->
                    if (index == 0) "support" else "refute"
                }, pageOcr).table,
            )
            assertTrue(conflict.rows.all { !it.claim.pending })
            assertTrue(conflict.rows.all { row -> row.relations.all { it.cell.pending && it.kind == null } })
            val agreed = requireNotNull(
                input.verify(comparisonReply(request, outlineCount = 3) { _ -> "support" }, pageOcr).table,
            )
            assertEquals(1.0, agreed.audit().passRate)
            assertTrue(agreed.rows.all { row ->
                val relation = row.relations.single()
                !relation.cell.pending && relation.kind == ComparisonRelationKind.SUPPORT
            })
        }
    }

    @Test fun aPaperWithOnlyNotesIsPendingAndNotQuoted() {
        withPapers(2) { books ->
            val notes = """
                12. The cataloguer copied a title from an earlier list and added a short remark about it.
                The note continues as a full sentence after the marker and must stay out of the pool.
                13. Another end note repeats a side remark without stating the paper claim.
                14. A third numbered remark sits in the note region and looks like a body sentence.
                15. A fourth numbered remark also looks like an ordinary sentence about the collection.
            """.trimIndent()
            val emptyPaper = books[1].copy(
                pages = listOf(BookPage(16, notes, guideRegions = listOf(GuideRegion(notes)))),
            )
            val input = LiteratureComparisonInput(listOf(books[0], emptyPaper))
            val blocks = input.request().getValue("blocks").jsonArray.map { it.jsonObject }
            assertTrue(blocks.isNotEmpty())
            assertTrue(blocks.none { it.getValue("bookId").jsonPrimitive.content == emptyPaper.id })
            assertTrue(blocks.none { "cataloguer copied" in it.getValue("text").jsonPrimitive.content })
            val table = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
            val row = table.rows.single { it.bookId == emptyPaper.id }
            assertEquals(COMPARISON_PENDING, row.claim.text)
            assertTrue(row.claim.pending && row.claim.source == null)
            assertTrue(row.method.pending)
            assertTrue(row.concepts.all { it.pending })
            assertTrue(row.relations.isNotEmpty())
            assertTrue(row.relations.all { it.noDialogue && it.cell.text == COMPARISON_NO_DIALOGUE && !it.cell.pending })
            assertTrue(!table.rows.single { it.bookId == books[0].id }.claim.pending)
        }
    }

    @Test fun omittedRelationSaysThePapersDoNotAddressEachOther() {
        withPapers(3) { books ->
            val input = LiteratureComparisonInput(books)
            val request = input.request()
            val table = requireNotNull(
                input.verify(comparisonReply(request, outlineCount = 3, writeRelation = { index -> index == 0 }), pageOcr).table,
            )
            assertEquals(0, table.audit().pendingCites)
            val cited = table.rows[0].relations.single { !it.noDialogue }
            assertEquals(books[1].id, cited.otherBookId)
            assertNotNull(cited.cell.source)
            assertEquals(ComparisonRelationKind.SUPPORT, cited.kind)
            val quiet = table.rows[0].relations.single { it.noDialogue }
            assertEquals(books[2].id, quiet.otherBookId)
            assertEquals(COMPARISON_NO_DIALOGUE, quiet.cell.text)
            assertTrue(table.rows.drop(1).all { row -> row.relations.all { it.noDialogue } })
            assertTrue(COMPARISON_NO_DIALOGUE in table.toMarkdown())
            assertTrue(COMPARISON_PENDING !in table.toMarkdown())
            val restored = LiteratureComparisonInput.restore(LiteratureComparisonInput.toStoredJson(table), books)
            val again = requireNotNull(restored).rows[1].relations
            assertTrue(again.all { it.noDialogue && !it.cell.pending && it.cell.text == COMPARISON_NO_DIALOGUE })
        }
    }

    @Test fun unverifiedRelationStaysPending() {
        withPapers(2) { books ->
            val input = LiteratureComparisonInput(books)
            val table = requireNotNull(
                input.verify(
                    comparisonReply(input.request(), outlineCount = 3, failRelationOf = books[0].id),
                    pageOcr,
                ).table,
            )
            val bad = table.rows[0].relations.single()
            assertTrue(bad.cell.pending)
            assertEquals(COMPARISON_PENDING, bad.cell.text)
            assertTrue(!bad.noDialogue)
            val kept = table.rows[1].relations.single()
            assertTrue(!kept.cell.pending && !kept.noDialogue)
        }
    }

    @Test fun virtuosoMistranslationIsRewrittenBeforeTheTableIsKept() {
        withPapers(2) { books ->
            val input = LiteratureComparisonInput(books)
            val table = requireNotNull(
                input.verify(
                    comparisonReply(input.request(), outlineCount = 3, badTermOf = books[0].id),
                    pageOcr,
                ).table,
            )
            val claim = table.rows[0].claim
            assertEquals("模型把这群人叫做鉴赏家。", claim.text)
            assertTrue(!claim.pending)
            assertTrue("虚拳客" !in table.toMarkdown())
        }
    }

    @Test fun onePaperDoesNotBuildATable() {
        withPapers(1) { books ->
            val error = assertFailsWith<IllegalArgumentException> { LiteratureComparisonInput(books) }
            assertEquals(comparisonRefusal(1), error.message)
        }
        assertTrue("没有出表" in comparisonRefusal(0))
    }

    @Test fun invalidReplyIsNotFilledIn() {
        withPapers(3) { books ->
            val outcome = LiteratureComparisonInput(books).verify(buildJsonObject { put("invalidComparison", true) }, pageOcr)
            assertNull(outcome.table)
            assertTrue("没有硬填" in outcome.notice)
        }
    }

    @Test fun editsRoundTripThroughTheLocalStore() {
        val root = Files.createTempDirectory("cmp-store-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
            val imported = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val books = imported.map { library.literatureBook(it.id) }
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "对比", CourseExamProfile(), books.map { it.id }).first
            }
            val table = requireNotNull(
                LiteratureComparisonInput(books).verify(comparisonReply(LiteratureComparisonInput(books).request(), outlineCount = 4), pageOcr).table,
            ).editClaim(books.first().id, "存下来的主张。")
            library.withCourseDatabase { LiteratureComparisonStore.save(it, course, books.map { it.id }, table) }
            val loaded = library.withCourseDatabase { LiteratureComparisonStore.load(it, course, LiteratureComparisonStore.digest(books.map { it.id })) }
            val restored = LiteratureComparisonInput.restore(requireNotNull(loaded?.stored), books)
            assertEquals("存下来的主张。", requireNotNull(restored).rows.first().claim.text)
            assertNotNull(restored.rows.first().claim.source)
            library.withCourseDatabase { LiteratureComparisonStore.forgetBook(it, books.first().id) }
            assertNull(library.withCourseDatabase { LiteratureComparisonStore.latest(it, course) })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun legacyTableMigratesAndPreservesExistingComparison() {
        val root = Files.createTempDirectory("cmp-legacy-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val imported = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val books = imported.map { library.literatureBook(it.id) }
            val ids = books.map { it.id }
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "旧表迁移", CourseExamProfile(), ids).first
            }
            val table = requireNotNull(
                LiteratureComparisonInput(books).verify(comparisonReply(LiteratureComparisonInput(books).request(), outlineCount = 3), pageOcr).table,
            ).editClaim(books[0].id, "旧版表里的手改主张。")
            val digest = LiteratureComparisonStore.digest(ids)
            val nullDigest = LiteratureComparisonStore.digest(ids.drop(1))
            library.withCourseDatabase { db ->
                db.createStatement().use { sql ->
                    sql.executeUpdate(
                        """CREATE TABLE literature_comparisons(
                        course TEXT NOT NULL,
                        digest TEXT NOT NULL,
                        books TEXT NOT NULL,
                        result TEXT,
                        last_opened INTEGER NOT NULL,
                        PRIMARY KEY(course, digest))""",
                    )
                }
                db.prepareStatement(
                    "INSERT INTO literature_comparisons(course, digest, books, result, last_opened) VALUES(?,?,?,?,?)",
                ).use { sql ->
                    sql.setString(1, course)
                    sql.setString(2, digest)
                    sql.setString(3, JsonArray(ids.map(::JsonPrimitive)).toString())
                    sql.setString(4, LiteratureComparisonInput.toStoredJson(table).toString())
                    sql.setLong(5, 1_700_000_000_000L)
                    sql.executeUpdate()

                    sql.setString(1, course)
                    sql.setString(2, nullDigest)
                    sql.setString(3, JsonArray(ids.drop(1).map(::JsonPrimitive)).toString())
                    sql.setString(4, null)
                    sql.setLong(5, 1_699_000_000_000L)
                    sql.executeUpdate()
                }
            }
            val loaded = library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) }
            assertNotNull(loaded)
            assertTrue(loaded.edited)
            assertNull(loaded.candidate)
            assertNull(loaded.previousEdited)
            val restored = requireNotNull(LiteratureComparisonInput.restore(requireNotNull(loaded.stored), books))
            assertEquals("旧版表里的手改主张。", restored.rows[0].claim.text)
            val emptyLoaded = library.withCourseDatabase { LiteratureComparisonStore.load(it, course, nullDigest) }
            assertNotNull(emptyLoaded)
            assertFalse(emptyLoaded.edited)
            val cols = library.withCourseDatabase { BookSchemaMigration.tableColumns(it, "literature_comparisons") }
            assertTrue("edited" in cols && "candidate" in cols && "previous_edited" in cols)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun jumpToMockSourcePageRelocatesShiftedAndWrappedQuoteWithoutFallingBackToLineZero() {
        val root = Files.createTempDirectory("cmp-offset-relocate-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val pdfPath = root.resolve("headered-paper.pdf")
            PDDocument().use { pdf ->
                val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
                repeat(2) { pageIdx ->
                    val page = PDPage()
                    pdf.addPage(page)
                    PDPageContentStream(pdf, page).use { stream ->
                        fun line(y: Float, size: Float, text: String) {
                            stream.beginText()
                            stream.setFont(font, size)
                            stream.newLineAtOffset(45f, y)
                            stream.showText(text)
                            stream.endText()
                        }
                        line(770f, 9f, "Running Header [Page ${pageIdx + 1}]")
                        line(710f, 12f, "First sentence on page ${pageIdx + 1} states the baseline model.")
                        line(688f, 12f, "Second wrapped sentence explains why checksum validation")
                        line(672f, 12f, "catches corrupted header blocks immediately.")
                    }
                }
                pdf.save(pdfPath.toFile())
            }
            val imported = library.importBook(pdfPath)
            val lit = library.literatureBook(imported.id)
            val rawPage = requireNotNull(library.book(imported.id).page(1))
            val litPage = requireNotNull(lit.page(1))

            val singleLineQuote = "First sentence on page 1 states the baseline model."
            val litSingleStart = litPage.text.indexOf(singleLineQuote)
            val rawSingleStart = rawPage.text.indexOf(singleLineQuote)
            assertTrue(litSingleStart >= 0 && rawSingleStart > litSingleStart)

            val wrappedQuote = "Second wrapped sentence explains why checksum validation catches corrupted header blocks immediately."
            val litWrappedStart = litPage.text.indexOf("Second wrapped sentence")
            assertTrue(litWrappedStart >= 0)
            assertFalse(wrappedQuote in rawPage.text)

            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "偏移重定位", CourseExamProfile(), listOf(imported.id)).first
            }
            val controller = TextbookController(library)

            runBlocking {
                // 1) Exact quote whose offset differs between literatureBook and raw library.book
                controller.jumpToMockSourcePage(
                    course,
                    imported.id,
                    1,
                    singleLineQuote,
                    BookCompanionAnchor(1, "${imported.id}#p1-$litSingleStart", litSingleStart, litSingleStart + singleLineQuote.length, singleLineQuote),
                )
                val jump1 = assertNotNull(controller.state.value.pendingCourseJump)
                assertEquals(1, jump1.page)
                assertEquals(rawSingleStart, jump1.start)
                assertEquals(singleLineQuote, rawPage.text.substring(jump1.start, jump1.end))
                Loader.loadPDF(pdfPath.toFile()).use { pdf ->
                    val loc1 = locateCitedPdfRange(PdfPageTextExtraction.extract(pdf, 1), rawPage.text, jump1.start until jump1.end)
                    assertIs<Located.Found>(loc1.located)
                }

                // 2) Wrapped quote with space in literatureBook vs newline in raw library.book
                controller.jumpToMockSourcePage(
                    course,
                    imported.id,
                    1,
                    wrappedQuote,
                    BookCompanionAnchor(1, "${imported.id}#p1-$litWrappedStart", litWrappedStart, litWrappedStart + wrappedQuote.length, wrappedQuote),
                )
                val jump2 = assertNotNull(controller.state.value.pendingCourseJump)
                assertEquals(1, jump2.page)
                val sliced2 = rawPage.text.substring(jump2.start, jump2.end)
                assertTrue("checksum validation" in sliced2 && "corrupted header blocks immediately." in sliced2)
                Loader.loadPDF(pdfPath.toFile()).use { pdf ->
                    val loc2 = locateCitedPdfRange(PdfPageTextExtraction.extract(pdf, 1), rawPage.text, jump2.start until jump2.end)
                    assertIs<Located.Found>(loc2.located)
                }

                // 3) Missing quote must NOT fall back to line 0
                controller.jumpToMockSourcePage(
                    course,
                    imported.id,
                    1,
                    "This sentence is completely absent from page one.",
                    BookCompanionAnchor(1, "${imported.id}#p1-0", 0, 10, "This sentence is completely absent from page one."),
                )
                assertNull(controller.state.value.pendingCourseJump)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun restoreRelocatesShiftedCitationOffsetOnSamePage() {
        withPapers(2) { books ->
            val input = LiteratureComparisonInput(books)
            val table = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
            val rawJson = LiteratureComparisonInput.toStoredJson(table)
            val shiftedJson = buildJsonObject {
                rawJson.forEach { (k, v) ->
                    if (k == "rows") {
                        put("rows", buildJsonArray {
                            v.jsonArray.forEachIndexed { idx, rowElem ->
                                val row = rowElem.jsonObject
                                if (idx == 0) {
                                    val claim = row.getValue("claim").jsonObject
                                    val src = claim.getValue("source").jsonObject
                                    val shiftedSrc = buildJsonObject {
                                        src.forEach { (sk, sv) ->
                                            when (sk) {
                                                "startUtf16" -> put(sk, JsonPrimitive(sv.jsonPrimitive.content.toInt() + 17))
                                                "endUtf16" -> put(sk, JsonPrimitive(sv.jsonPrimitive.content.toInt() + 17))
                                                else -> put(sk, sv)
                                            }
                                        }
                                    }
                                    val shiftedClaim = buildJsonObject {
                                        claim.forEach { (ck, cv) ->
                                            if (ck == "source") put(ck, shiftedSrc) else put(ck, cv)
                                        }
                                    }
                                    add(buildJsonObject {
                                        row.forEach { (rk, rv) ->
                                            if (rk == "claim") put(rk, shiftedClaim) else put(rk, rv)
                                        }
                                    })
                                } else {
                                    add(rowElem)
                                }
                            }
                        })
                    } else {
                        put(k, v)
                    }
                }
            }
            val restored = requireNotNull(LiteratureComparisonInput.restore(shiftedJson, books))
            val restoredClaim = restored.rows[0].claim
            assertFalse(restoredClaim.pending)
            assertEquals(table.rows[0].claim.source?.anchor?.startUtf16, restoredClaim.source?.anchor?.startUtf16)
            assertEquals(table.rows[0].claim.source?.anchor?.quoteAnchor, restoredClaim.source?.anchor?.quoteAnchor)
        }
    }

    @Test fun editedDraftPreservedOnRegenerateAdoptRestoreAndLibraryExport() {
        val root = Files.createTempDirectory("cmp-draft-cycle-")
        val vault = Files.createTempDirectory("cmp-vault-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val imported = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val books = imported.map { library.literatureBook(it.id) }
            val ids = books.map { it.id }
            val digest = LiteratureComparisonStore.digest(ids)
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "手改保留", CourseExamProfile(), ids).first
            }
            val input = LiteratureComparisonInput(books)
            val g1 = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
            library.withCourseDatabase { LiteratureComparisonStore.saveGenerated(it, course, ids, g1) }

            val e1 = g1
                .editClaim(books[0].id, "手改第一篇主张保留稿")
                .editMethod(books[1].id, "手改第二篇方法保留稿")
                .editThesis(0, "手改综述论点一保留稿")
                .editThesis(1, "手改综述论点二保留稿")
            library.withCourseDatabase { LiteratureComparisonStore.saveEdited(it, course, ids, e1) }

            val g2 = requireNotNull(
                input.verify(
                    comparisonReply(input.request(), outlineCount = 3)
                        .withTextOverrides(claimText = "新候选稿主张标记XYZ", thesisPrefix = "新候选论点XYZ"),
                    pageOcr,
                ).table,
            )
            library.withCourseDatabase { LiteratureComparisonStore.saveCandidate(it, course, ids, g2) }

            val afterRegen = requireNotNull(library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) })
            assertTrue(afterRegen.edited)
            assertNotNull(afterRegen.candidate)
            assertNull(afterRegen.previousEdited)
            val activeE1 = requireNotNull(LiteratureComparisonInput.restore(requireNotNull(afterRegen.stored), books))
            assertEquals("手改第一篇主张保留稿", activeE1.rows[0].claim.text)
            assertEquals("手改第二篇方法保留稿", activeE1.rows[1].method.text)
            assertEquals("手改综述论点一保留稿", activeE1.outline[0].thesis)
            assertEquals("手改综述论点二保留稿", activeE1.outline[1].thesis)

            openLibraryCorpus(library.directory).use { conn ->
                syncLibraryCorpus(conn)
                assertEquals(1, searchLibrary(conn, LibraryQuery(text = "手改第一篇主张保留稿")).size)
                assertEquals(1, searchLibrary(conn, LibraryQuery(text = "手改第二篇方法保留稿")).size)
                assertTrue(searchLibrary(conn, LibraryQuery(text = "手改综述论点一保留稿")).isNotEmpty())
                assertTrue(searchLibrary(conn, LibraryQuery(text = "新候选稿主张标记XYZ")).isEmpty())
                exportObsidianVault(vault, listLibraryRecords(conn), listLibraryBooks(conn), Instant.parse("2026-11-29T12:00:00Z"))
            }
            val exportedE1 = Files.readString(vault.resolve("文献对比.md"))
            assertTrue("手改第一篇主张保留稿" in exportedE1)
            assertTrue("手改第二篇方法保留稿" in exportedE1)
            assertTrue("手改综述论点一保留稿" in exportedE1)
            assertTrue("手改综述论点二保留稿" in exportedE1)
            assertFalse("新候选稿主张标记XYZ" in exportedE1)

            library.withCourseDatabase {
                LiteratureComparisonStore.adoptCandidate(it, course, ids, e1, previousActiveEdited = true, candidate = g2)
            }
            val afterAdopt = requireNotNull(library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) })
            assertFalse(afterAdopt.edited)
            assertNull(afterAdopt.candidate)
            assertNotNull(afterAdopt.previousEdited)
            val activeG2 = requireNotNull(LiteratureComparisonInput.restore(requireNotNull(afterAdopt.stored), books))
            assertEquals("新候选稿主张标记XYZ", activeG2.rows[0].claim.text)

            openLibraryCorpus(library.directory).use { conn ->
                syncLibraryCorpus(conn)
                assertEquals(3, searchLibrary(conn, LibraryQuery(text = "新候选稿主张标记XYZ")).size)
                assertTrue(searchLibrary(conn, LibraryQuery(text = "手改第一篇主张保留稿")).isEmpty())
                exportObsidianVault(vault, listLibraryRecords(conn), listLibraryBooks(conn), Instant.parse("2026-11-29T12:05:00Z"))
            }
            val exportedG2 = Files.readString(vault.resolve("文献对比.md"))
            assertTrue("新候选稿主张标记XYZ" in exportedG2)
            assertFalse("手改第一篇主张保留稿" in exportedG2)

            library.withCourseDatabase {
                LiteratureComparisonStore.restorePreviousEdited(
                    db = it,
                    course = course,
                    bookIds = ids,
                    currentActive = g2,
                    currentActiveEdited = false,
                    previousEdited = e1,
                    existingCandidate = null,
                )
            }
            val afterRestore = requireNotNull(library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) })
            assertTrue(afterRestore.edited)
            assertNotNull(afterRestore.candidate)
            assertNull(afterRestore.previousEdited)
            val restoredE1 = requireNotNull(LiteratureComparisonInput.restore(requireNotNull(afterRestore.stored), books))
            assertEquals("手改第一篇主张保留稿", restoredE1.rows[0].claim.text)
            assertEquals("手改第二篇方法保留稿", restoredE1.rows[1].method.text)
            assertEquals("手改综述论点一保留稿", restoredE1.outline[0].thesis)
            assertEquals("手改综述论点二保留稿", restoredE1.outline[1].thesis)
            assertNotNull(restoredE1.rows[0].claim.source)
            assertNotNull(restoredE1.rows[1].method.source)
            assertNotNull(restoredE1.outline[0].supports.first().source)
            assertNotNull(restoredE1.outline[1].supports.first().source)

            openLibraryCorpus(library.directory).use { conn ->
                syncLibraryCorpus(conn)
                assertEquals(1, searchLibrary(conn, LibraryQuery(text = "手改第一篇主张保留稿")).size)
                exportObsidianVault(vault, listLibraryRecords(conn), listLibraryBooks(conn), Instant.parse("2026-11-29T12:10:00Z"))
            }
            val exportedRestored = Files.readString(vault.resolve("文献对比.md"))
            assertTrue("手改第一篇主张保留稿" in exportedRestored)
            assertTrue("手改综述论点二保留稿" in exportedRestored)
        } finally {
            root.toFile().deleteRecursively()
            vault.toFile().deleteRecursively()
        }
    }

    @Test fun regeneratingUneditedDraftStillKeepsPreviousEditedBackup() {
        val root = Files.createTempDirectory("cmp-keep-prev-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val imported = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val books = imported.map { library.literatureBook(it.id) }
            val ids = books.map { it.id }
            val digest = LiteratureComparisonStore.digest(ids)
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "备份保留", CourseExamProfile(), ids).first
            }
            val input = LiteratureComparisonInput(books)
            val g1 = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
            val e1 = g1.editClaim(books[0].id, "早先的手改主张")
            val g2 = requireNotNull(
                input.verify(comparisonReply(input.request(), outlineCount = 3).withTextOverrides(claimText = "第二份生成稿"), pageOcr).table,
            )
            val g3 = requireNotNull(
                input.verify(comparisonReply(input.request(), outlineCount = 3).withTextOverrides(claimText = "第三份生成稿"), pageOcr).table,
            )
            library.withCourseDatabase {
                LiteratureComparisonStore.saveEdited(it, course, ids, e1)
                LiteratureComparisonStore.adoptCandidate(it, course, ids, e1, previousActiveEdited = true, candidate = g2)
                LiteratureComparisonStore.saveGenerated(it, course, ids, g3)
            }
            val loaded = requireNotNull(library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) })
            assertFalse(loaded.edited)
            assertNull(loaded.candidate)
            assertNotNull(loaded.previousEdited)
            assertEquals("第三份生成稿", LiteratureComparisonInput.restore(requireNotNull(loaded.stored), books)?.rows?.first()?.claim?.text)
            assertEquals("早先的手改主张", LiteratureComparisonInput.restore(requireNotNull(loaded.previousEdited), books)?.rows?.first()?.claim?.text)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun restoringPreviousEditedAfterEditingAdoptedDraftKeepsBoth() {
        val root = Files.createTempDirectory("cmp-both-edited-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false, todayCardEnabled = false)
            val imported = (1..3).map { library.importBook(LiteratureGuideFixture.pdf(root, it)) }
            val books = imported.map { library.literatureBook(it.id) }
            val ids = books.map { it.id }
            val digest = LiteratureComparisonStore.digest(ids)
            val course = library.withCourseDatabase { db ->
                CourseStore.createCourse(db, "双份手改", CourseExamProfile(), ids).first
            }
            val input = LiteratureComparisonInput(books)
            val g1 = requireNotNull(input.verify(comparisonReply(input.request(), outlineCount = 3), pageOcr).table)
            val e1 = g1.editClaim(books[0].id, "第一轮手改主张")
            val g2 = requireNotNull(
                input.verify(comparisonReply(input.request(), outlineCount = 3).withTextOverrides(claimText = "第二份生成稿"), pageOcr).table,
            )
            val e2 = g2.editClaim(books[0].id, "第二轮手改主张")
            library.withCourseDatabase {
                LiteratureComparisonStore.saveEdited(it, course, ids, e1)
                LiteratureComparisonStore.adoptCandidate(it, course, ids, e1, previousActiveEdited = true, candidate = g2)
                LiteratureComparisonStore.saveEdited(it, course, ids, e2)
                LiteratureComparisonStore.restorePreviousEdited(
                    db = it,
                    course = course,
                    bookIds = ids,
                    currentActive = e2,
                    currentActiveEdited = true,
                    previousEdited = e1,
                    existingCandidate = null,
                )
            }
            val loaded = requireNotNull(library.withCourseDatabase { LiteratureComparisonStore.load(it, course, digest) })
            assertTrue(loaded.edited)
            assertEquals("第一轮手改主张", LiteratureComparisonInput.restore(requireNotNull(loaded.stored), books)?.rows?.first()?.claim?.text)
            assertEquals("第二轮手改主张", LiteratureComparisonInput.restore(requireNotNull(loaded.previousEdited), books)?.rows?.first()?.claim?.text)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun JsonObject.withTextOverrides(claimText: String, thesisPrefix: String = "新候选论点"): JsonObject = buildJsonObject {
        put("rows", buildJsonArray {
            getValue("rows").jsonArray.forEach { elem ->
                val row = elem.jsonObject
                add(buildJsonObject {
                    row.forEach { (k, v) ->
                        if (k == "claim") {
                            val claimObj = v.jsonObject
                            put("claim", buildJsonObject {
                                put("text", claimText)
                                put("ref", claimObj.getValue("ref"))
                            })
                        } else {
                            put(k, v)
                        }
                    }
                })
            }
        })
        put("outline", buildJsonArray {
            getValue("outline").jsonArray.forEachIndexed { idx, elem ->
                val pt = elem.jsonObject
                add(buildJsonObject {
                    pt.forEach { (k, v) ->
                        if (k == "thesis") put("thesis", "$thesisPrefix ${idx + 1}：新对比结论。")
                        else put(k, v)
                    }
                })
            }
        })
    }

    private fun withPapers(count: Int, block: (List<Textbook>) -> Unit) {
        val root = Files.createTempDirectory("cmp-pdf-")
        try {
            val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
            val books = (1..count).map { index ->
                library.literatureBook(library.importBook(LiteratureGuideFixture.pdf(root, index)).id)
            }
            block(books)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}

internal fun comparisonReply(
    request: JsonObject,
    failMethodOf: String? = null,
    copyClaimOf: String? = null,
    outlineCount: Int = 4,
    writeRelation: (Int) -> Boolean = { true },
    failRelationOf: String? = null,
    badTermOf: String? = null,
    relationKind: ((index: Int) -> String)? = null,
): JsonObject {
    val blocks = request.getValue("blocks").jsonArray.map { it.jsonObject }
    val byBook = blocks.groupBy { it.getValue("bookId").jsonPrimitive.content }
    val ids = request.getValue("papers").jsonArray.map { it.jsonObject.getValue("bookId").jsonPrimitive.content }
    val usable = ids.filter { byBook[it].orEmpty().isNotEmpty() }
    return buildJsonObject {
        put("rows", buildJsonArray {
            ids.forEachIndexed { index, id ->
                val refs = byBook[id].orEmpty()
                if (refs.isEmpty()) {
                    add(buildJsonObject {
                        put("bookId", id)
                        put("claim", buildJsonObject {
                            put("text", "模型仍给这一篇写了主张。")
                            put("ref", 0)
                        })
                        put("method", buildJsonObject {
                            put("text", "模型仍给这一篇写了方法。")
                            put("ref", 0)
                        })
                        put("concepts", buildJsonArray {
                            add(buildJsonObject {
                                put("text", "模型仍给这一篇写了概念。")
                                put("ref", 0)
                            })
                        })
                        put("relations", buildJsonArray {})
                    })
                    return@forEachIndexed
                }
                val claimRef = refs.first()
                val methodRef = refs.getOrElse(1) { claimRef }
                val other = ids[(index + 1) % ids.size]
                val claimText = when {
                    id == badTermOf -> "模型把这群人叫做虚拳客。"
                    id == copyClaimOf -> claimRef.getValue("text").jsonPrimitive.content
                    else -> "这篇用自己的话概括了主张，不复述原句。"
                }
                add(buildJsonObject {
                    put("bookId", id)
                    put("claim", buildJsonObject {
                        put("text", claimText)
                        put("ref", claimRef.getValue("ref"))
                    })
                    put("method", buildJsonObject {
                        put("text", "方法是对照样本并记录差异。")
                        put("ref", if (id == failMethodOf) JsonPrimitive(9999) else methodRef.getValue("ref"))
                    })
                    put("concepts", buildJsonArray {
                        add(buildJsonObject {
                            put("text", "遮阴下的生长")
                            put("ref", refs.last().getValue("ref"))
                        })
                    })
                    put("relations", buildJsonArray {
                        if (!writeRelation(index)) return@buildJsonArray
                        add(buildJsonObject {
                            put("otherBookId", other)
                            put("kind", relationKind?.invoke(index) ?: when (index % 3) {
                                0 -> "support"
                                1 -> "refute"
                                else -> "supplement"
                            })
                            put("text", "它和另一篇在证据上互相参照。")
                            put("ref", if (id == failRelationOf) JsonPrimitive(9999) else claimRef.getValue("ref"))
                        })
                    })
                })
            }
        })
        put("outline", buildJsonArray {
            if (usable.isEmpty()) return@buildJsonArray
            repeat(outlineCount) { n ->
                val left = usable[n % usable.size]
                val right = usable[(n + 1) % usable.size]
                add(buildJsonObject {
                    put("thesis", "论点 ${n + 1}：样本条件改变了生长速度。")
                    put("supports", buildJsonArray {
                        add(buildJsonObject {
                            put("bookId", left)
                            put("ref", byBook.getValue(left).first().getValue("ref"))
                        })
                    })
                    put("opposes", buildJsonArray {
                        add(buildJsonObject {
                            put("bookId", right)
                            put("ref", byBook.getValue(right).first().getValue("ref"))
                        })
                    })
                })
            }
        })
    }
}
