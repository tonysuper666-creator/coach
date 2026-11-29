package com.coach.desktop.books

import com.coach.protocol.BookStance
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.TreeSet

/** Bottom-k sketch of overlapping normalized passages, independent of pagination and filename. */
internal fun editionSketch(book: Textbook): Set<Long> {
    val window = LongArray(64)
    val hashes = TreeSet<Long>()
    var outgoing = 1L
    repeat(window.size) { outgoing *= 31 }
    var hash = 0L
    var length = 0
    for (page in book.pages) for (char in page.text) {
        if (!char.isLetterOrDigit()) continue
        val slot = length % window.size
        val next = char.lowercaseChar().code.toLong()
        hash = hash * 31 + next - window[slot] * outgoing
        window[slot] = next
        length++
        if (length < window.size) continue
        val mixed = (hash xor (hash ushr 33)) * -49064778989728563L
        if (hashes.size < 64 || mixed < hashes.last()) {
            hashes.add(mixed)
            if (hashes.size > 64) hashes.pollLast()
        }
    }
    return if (length >= 512) hashes else emptySet()
}

internal object BookStanceLocks {
    // A separate record in the existing chapter stream keeps concurrent exercise drafts independent.
    const val NODE = "coach:book-answer-stance"
    private const val FIELD = "answerStance"
    private val editionSuffix = Regex("""(?i)\b(?:\d+(?:st|nd|rd|th)?[\s-]*(?:edition|ed|e)|(?:first|second|third|fourth) edition)\b|第[一二三四五六七八九十\d]+版""")
    private val headingPrefix = Regex("""(?i)^(?:(?:chapter|section|part)\s+[\divxlc]+|第[一二三四五六七八九十百\d]+[章节篇]|\d+(?:\.\d+)*)(?:[\p{P}\s]*)""")
    private fun workTitle(book: Textbook) = editionSuffix.replace(book.title.replace('-', ' '), "")
        .lowercase().filter(Char::isLetterOrDigit)

    private val genericHeadings = setOf("introduction", "conclusion", "contents", "exercises", "references")
    private fun outlineKeys(book: Textbook): Set<Int> = book.tocNodes.asSequence()
        .filter { it.kind == TocNodeKind.CHAPTER }.map {
            headingPrefix.replace(it.title.trim(), "").lowercase().filter(Char::isLetter)
        }.filter { it.length >= 8 && it !in genericHeadings }
        .map(String::hashCode).distinct().sorted().take(64).toSet()

    private fun matches(book: Textbook, record: JsonObject): Boolean {
        val saved = record["sketch"] as? JsonArray ?: return false
        val current = book.stanceEditionSketch
        val title = workTitle(book)
        val sameTitle = title.length >= 4 && title == (record["titleKey"] as? JsonPrimitive)?.content
        val overlap = saved.count { (it as? JsonPrimitive)?.content?.toLongOrNull() in current }
        if (overlap >= (if (sameTitle) 32 else 48)) return true
        // At first open a large PDF can have a complete outline before its body has finished indexing.
        if (!sameTitle) return false
        val previous = (record["outline"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }.toSet()
        val outline = outlineKeys(book)
        val common = previous.intersect(outline).size
        return common >= 5 && common * 3 >= maxOf(previous.size, outline.size) * 2
    }

    fun read(library: TextbookLibrary, book: Textbook): BookStance? = library.withCourseDatabase { db ->
        db.prepareStatement(
            """SELECT book_id, json_extract(practice_draft_json, '$.answerStance')
               FROM book_chapter_progress
               WHERE toc_node_id=? ORDER BY updated_at DESC, book_id""",
        ).use { sql ->
            sql.setString(1, NODE)
            sql.executeQuery().use { rows ->
                while (rows.next()) {
                    val raw = rows.getString(2) ?: continue
                    val record = Json.parseToJsonElement(raw) as? JsonObject ?: continue
                    if (rows.getString(1) == book.id || matches(book, record)) {
                        return@withCourseDatabase BookStance.fromWire((record["stance"] as? JsonPrimitive)?.contentOrNull)
                    }
                }
                null
            }
        }
    }

    /** Write only our key. Opening a panel or saving an exercise never resets a book lock. */
    fun write(library: TextbookLibrary, book: Textbook, stance: BookStance?) {
        val now = System.currentTimeMillis()
        val patch = buildJsonObject {
            put(FIELD, buildJsonObject {
                stance?.let { put("stance", it.wire) }
                put("titleKey", workTitle(book))
                put("outline", buildJsonArray { outlineKeys(book).forEach { add(JsonPrimitive(it)) } })
                put("sketch", buildJsonArray { book.stanceEditionSketch.forEach { add(JsonPrimitive(it.toString())) } })
            })
        }
        library.withCourseDatabase { db ->
            db.prepareStatement(
                """INSERT INTO book_chapter_progress(book_id,toc_node_id,pages_total,practice_draft_json,updated_at)
                   SELECT ?,?,1,?,MAX(?,COALESCE(MAX(updated_at)+1,0))
                   FROM book_chapter_progress WHERE toc_node_id=?
                   ON CONFLICT(book_id,toc_node_id) DO UPDATE SET
                   practice_draft_json=excluded.practice_draft_json, updated_at=excluded.updated_at""",
            ).use { sql ->
                sql.setString(1, book.id)
                sql.setString(2, NODE)
                sql.setString(3, patch.toString())
                sql.setLong(4, now)
                sql.setString(5, NODE)
                sql.executeUpdate()
            }
        }
        library.stanceRevision.intValue++
    }
}
