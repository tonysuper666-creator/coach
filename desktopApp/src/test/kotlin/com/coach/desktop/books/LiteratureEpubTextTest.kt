package com.coach.desktop.books

import kotlin.test.*

class LiteratureEpubTextTest {
    @Test fun dropsEndnoteParagraphsAndBraceNotes() {
        val page = listOf(
            "# Book I",
            "The greatest improvement in the productive powers of labour {see Note 4} was the effect of the division of labour.[3]",
            "1 Smith here follows Mandeville. Ibid.",
            "{Editor: the manuscript reads 'work'.}",
            "[2] See Hume, Essays, p. 12.",
        ).joinToString("\n\n")
        val text = LiteratureEpubText.clean(page).joinToString("\n\n") { it.text }
        assertTrue("division of labour." in text)
        assertFalse("{" in text || "}" in text)
        assertFalse("Mandeville" in text)
        assertFalse("Hume" in text)
        assertFalse("[3]" in text)
    }

    @Test fun notesSectionIsDroppedToEndOfPage() {
        val page = "Real body sentence here.\n\n## Notes\n\nPlain text that is only a note body."
        val text = LiteratureEpubText.clean(page).joinToString("\n\n") { it.text }
        assertEquals("Real body sentence here.", text)
    }

    @Test fun bodyParagraphStartingWithYearLikeNumberStays() {
        val p = "1776 was the year in which the book appeared, and its argument has been disputed ever since by many readers across several generations of scholars and critics alike, " +
            "so that no short note could describe it; the discussion fills the whole paragraph with long-form prose of the ordinary kind found in the body text of any classic."
        assertEquals(1, LiteratureEpubText.clean(p).size)
    }
}

class LiteratureEpubNoteTextTest {
    @Test fun dropsParagraphsMatchingEpubTypedEndnotes() {
        val dir = java.nio.file.Files.createTempDirectory("epub-notes")
        val file = dir.resolve("t.epub")
        val note = "Annius Verius was his grandfather's name, and there is no verb in this section connected with the word from."
        val xhtml = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
            <section epub:type="endnotes" role="doc-endnotes"><h2>Endnotes</h2><ol><li id="note-1" epub:type="endnote"><p>$note <a href="b.xhtml#r1">↩︎</a></p></li></ol></section></body></html>"""
        java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(file)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("text/endnotes.xhtml")); z.write(xhtml.toByteArray()); z.closeEntry()
        }
        val notes = LiteratureEpubText.noteTexts(file)
        assertEquals(1, notes.size)
        val page = "The body sentence stays in the guide.\n\n$note ↩︎\n\n${note.take(60)}"
        val text = LiteratureEpubText.clean(page, notes).joinToString("\n\n") { it.text }
        assertEquals("The body sentence stays in the guide.", text)
    }

    @Test fun dropsCiteInsideEndnoteListItemAndColophonImprintPages() {
        val dir = java.nio.file.Files.createTempDirectory("epub-endnote-cite")
        try {
            val file = dir.resolve("seneca-like.epub")
            val containerXml = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="epub/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
            val opf = """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" unique-identifier="uid" version="3.0">
                    <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Dialogues Sample</dc:title><dc:identifier id="uid">id-1</dc:identifier></metadata>
                    <manifest>
                        <item id="imprint" href="text/imprint.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="endnotes" href="text/endnotes.xhtml" media-type="application/xhtml+xml"/>
                        <item id="colophon" href="text/colophon.xhtml" media-type="application/xhtml+xml"/>
                        <item id="uncopyright" href="text/uncopyright.xhtml" media-type="application/xhtml+xml"/>
                    </manifest>
                    <spine>
                        <itemref idref="imprint"/>
                        <itemref idref="ch1"/>
                        <itemref idref="ch2"/>
                        <itemref idref="endnotes"/>
                        <itemref idref="colophon"/>
                        <itemref idref="uncopyright"/>
                    </spine>
                </package>""".trimIndent()
            val imprint = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body epub:type="frontmatter"><section epub:type="imprint"><h2>Imprint</h2><p>This ebook is the product of many hours of hard work by volunteers for Standard Ebooks.</p></section></body></html>"""
            val ch1 = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h2>Chapter I</h2><p>Time heals grief slowly when reason accompanies patience in daily life.</p></body></html>"""
            val ch2 = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h2>Chapter II</h2><p>A wise mind remains steady through changing fortune and public pressure.</p></body></html>"""
            val endnotes = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body epub:type="backmatter"><section epub:type="endnotes" role="doc-endnotes"><h2>Endnotes</h2><ol><li id="note-76" epub:type="endnote footnote"><p>Verse lines quoted in commentary.</p><blockquote><p>Thou would'st not be with others in the end.</p><cite>L. Annaeus Seneca, the Philosopher, translated into an English poem. Imprinted at London, by William Goldbird, for the Author.</cite></blockquote><p><a href="ch1.xhtml#r76" role="doc-backlink" epub:type="backlink">↩︎</a></p></li></ol></section></body></html>"""
            val colophon = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body epub:type="backmatter"><section epub:type="colophon" role="doc-colophon"><h2>Colophon</h2><p>The volunteer-driven Standard Ebooks project relies on readers like you.</p></section></body></html>"""
            val uncopyright = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body epub:type="backmatter"><section epub:type="copyright-page"><h2>Uncopyright</h2><p>May you find forgiveness for yourself and forgive others freely.</p></section></body></html>"""
            java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(file)).use { z ->
                fun put(name: String, content: String) {
                    z.putNextEntry(java.util.zip.ZipEntry(name))
                    z.write(content.toByteArray())
                    z.closeEntry()
                }
                put("META-INF/container.xml", containerXml)
                put("epub/package.opf", opf)
                put("epub/text/imprint.xhtml", imprint)
                put("epub/text/ch1.xhtml", ch1)
                put("epub/text/ch2.xhtml", ch2)
                put("epub/text/endnotes.xhtml", endnotes)
                put("epub/text/colophon.xhtml", colophon)
                put("epub/text/uncopyright.xhtml", uncopyright)
            }
            val library = TextbookLibrary(dir.resolve("lib"))
            val imported = library.importBook(file)
            val lit = library.literatureBook(imported.id)
            val candidates = LiteraturePassages.extractCandidates(lit).map { it.anchor.quoteAnchor }
            assertEquals(
                listOf(
                    "Time heals grief slowly when reason accompanies patience in daily life.",
                    "A wise mind remains steady through changing fortune and public pressure.",
                ),
                candidates,
            )
            assertFalse(LiteraturePassages.bodySentence("Imprinted at London, by William Goldbird, for the Author."))
            assertFalse(LiteraturePassages.bodySentence("The volunteer-driven Standard Ebooks project relies on readers like you."))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
