package com.coach.desktop.books

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/** Reads the expected genre only after the client has resolved the imported book. */
internal object BookStanceCorpusReport {
    fun run(corpus: Path, cache: Path) {
        val library = TextbookLibrary(cache.resolve("library"), lazyPdfExtras = true, todayCardEnabled = false)
        val metas = Files.walk(corpus).use { paths ->
            paths.filter { it.fileName.toString() == "meta.json" }.sorted().toList()
        }
        val report = cache.resolve("classification.tsv")
        var hits = 0
        var requiredHits = 0
        val required = mapOf(
            "openstax-economics-2e" to "knowledge/-/-", "origin-of-species" to "knowledge/-/-",
            "walden" to "life/-/-", "franklin-autobiography" to "life/-/-",
            "lunyu" to "classic/-/-", "daodejing-wangbi" to "classic/-/-", "tianyanlun" to "classic/knowledge/-",
            "zhouyi" to "esoteric/classic/esoteric", "kybalion" to "esoteric/-/esoteric",
            "pride-and-prejudice" to "original/-/fiction", "sherlock-holmes-adventures" to "original/-/fiction",
            "meditations" to "life/classic/-",
        )
        Files.newBufferedWriter(report).use { writer ->
            writer.appendLine("book\tgenre\tstance\tsecondary\tguards\treason\tmatch")
            for (metaPath in metas) {
                val dir = metaPath.parent
                val meta = Json.parseToJsonElement(Files.readString(metaPath)).jsonObject
                val file = meta.getValue("files").jsonArray.first().jsonObject.getValue("name").jsonPrimitive.content
                val book = library.stageBookImportTier0(dir.resolve(file)).book
                val stance = BookStanceSources.forLibrary(library).resolve(book) as BookStanceResolution.Determined
                check(stance.source == "auto")
                val primary = stance.defaultStance.wire
                val secondary = stance.secondaryStance?.wire ?: "-"
                val guards = stance.guards.joinToString(",") { it.wire }.ifEmpty { "-" }
                val expected = meta.getValue("genre").jsonArray.map { it.jsonPrimitive.content }
                val hit = primary in expected || (primary == "original" && guards == "fiction" && "fiction" in expected)
                if (hit) hits++
                val key = dir.fileName.toString()
                if (required[key] == "$primary/$secondary/$guards") requiredHits++
                val row = listOf(meta.getValue("title").jsonPrimitive.content, expected.joinToString(","), primary, secondary, guards, stance.reason, hit)
                writer.appendLine(row.joinToString("\t"))
                writer.flush()
                println("$key  $primary/$secondary/$guards  hit=$hit")
            }
        }
        println("genre=$hits/${metas.size} required=$requiredHits/${required.size}")
        check(metas.size == 42 && hits >= 40 && requiredHits == required.size)
    }
}
