package com.coach.desktop.books

import com.coach.desktop.DesktopConnectionSettings
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

/** TON-2015: the section guide drops stand-alone link and funding lines at its entry, and only there. */
class SectionGuideEntryTest {
    private fun block(text: String) = SourceBlock("b:p2:0", 2, 0, text.length, false, text)

    @Test fun aClaimThatCitesADoiMidSentenceIsKept() {
        assertFalse(isHeaderLikeBlock(block("Tidal levels at the northern pier rose 4 cm per decade (doi:10.0000/example.2), twice the regional mean.")))
        assertFalse(isHeaderLikeBlock(block("Earlier gauges (https://doi.org/10.0000/example.3) showed the same seasonal swing in every survey year.")))
        assertFalse(isHeaderLikeBlock(block("北码头潮位每十年上升四厘米（doi:10.0000/example.4），是区域平均值的两倍。")))
        assertFalse(isHeaderLikeBlock(block("Mortality (doi:10.1000/example) fell by 50%.")))
        assertFalse(isHeaderLikeBlock(block("该研究（https://doi.org/10.1000/example）发现干预组患者的死亡率降低了一半，且组间差异具有统计学意义。")))
        assertFalse(isHeaderLikeBlock(block("Data are available at https://doi.org/10.1000/example.6")))
        assertTrue(isHeaderLikeBlock(block("Archive Example https://doi.org/10.0000/EXAMPLE/")))
        assertTrue(isHeaderLikeBlock(block("JOURNAL ONE https://doi.org/10.0000/journal.example.7")))
        assertTrue(isHeaderLikeBlock(block("DOI: 10.0000/example.8")))
        assertTrue(isHeaderLikeBlock(block("来源：https://doi.org/10.0000/example.9")))
        assertTrue(isHeaderLikeBlock(block("https://doi.org/10.0000/example.5")))
    }

    @Test fun lengthCheckRequestAndSourceReceiptUseTheSameFilteredBlocks(): Unit = runBlocking {
        val root = Files.createTempDirectory("guide-entry-").toRealPath()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        server.createContext("/") { exchange ->
            val input = exchange.requestBody.use { it.readBytes().decodeToString() }
            val reply = when (exchange.requestURI.path) {
                "/v1/pair" -> """{"deviceId":"guide-entry","token":"${"a".repeat(43)}"}"""
                "/v1/hello" -> """{"epoch":"test","lastSeq":0,"backedUpThroughSeq":0,"lastSeqBefore":0}"""
                "/v1/library/explain" -> {
                    val wire = Json.parseToJsonElement(input).jsonObject
                    received += wire
                    val id = wire.getValue("blocks").jsonArray.first().jsonObject.getValue("id").jsonPrimitive.content
                    val page = id.substringAfter(":p").substringBefore(':').toInt()
                    """{"text":"The section follows the tide record.【S1】","sources":[{"docId":"$id","pdfPage":$page,"anchor":"S1"}]}"""
                }
                else -> "{}"
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val stub = "Archive Example https://doi.org/10.0000/EXAMPLE/"
            val funding = "Funding: The authors received no specific funding for this work."
            val claim = "Tidal levels at the northern pier rose 4 cm per decade (doi:10.0000/example.2), twice the regional mean."
            val prose = (1..4).map { "Self authored paragraph $it describes how the harbour survey was planned and run." }
            val library = TextbookLibrary(root.resolve("library"))
            val file = root.resolve("guide-entry.txt")
            Files.writeString(file, (listOf(prose[0], stub, claim, funding) + prose.drop(1)).joinToString("\n\n"))
            val book = library.importBook(file)
            val all = book.lessons.first().blocks.filterNot { it.heading }
            assertTrue(all.any { it.text == stub } && all.any { it.text == funding } && all.any { it.text == claim })
            val settings = DesktopConnectionSettings(home = root, environment = { null }, mac = false,
                property = { if (it == "jpackage.app-path") "Coach.exe" else null })
            val explainer = BookExplainer(settings, library)
            assertTrue(explainer.pair("http://127.0.0.1:${server.address.port}", "123456"))
            ExplainConsent(library.directory).allow(book.id)

            val section = ExplainSectionContext("Guide entry", null, null, book.lessons.first().blocks)
            assertIs<SectionGuideResult.Done>(explainer.explainSectionGuide(section, book.pages.size))
            val wire = received.single()
            val sent = wire.getValue("blocks").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
            assertEquals(all.map { it.text }.filterNot { it == stub || it == funding }, sent)
            assertTrue(claim in sent, "A claim with an inline DOI still goes out")
            assertTrue("localSource" in wire, "The source receipt is built for the blocks that go out")

            val onlyNotes = ExplainSectionContext("Notes only", null, null, all.filter { it.text == stub || it.text == funding })
            val refused = assertIs<SectionGuideResult.Refused>(explainer.explainSectionGuide(onlyNotes, book.pages.size))
            assertEquals(ExplainWire.GUIDE_NO_BODY, refused.message)
            assertEquals(1, received.size, "A section with nothing left to explain sends nothing")
        } finally { server.stop(0); root.toFile().deleteRecursively() }
    }
}
