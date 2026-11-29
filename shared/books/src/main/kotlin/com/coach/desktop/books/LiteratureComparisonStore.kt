package com.coach.desktop.books

import java.security.MessageDigest
import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class StoredComparison(
    val bookIds: List<String>,
    val stored: JsonObject?,
    val edited: Boolean = false,
    val candidate: JsonObject? = null,
    val previousEdited: JsonObject? = null,
)

/** Local comparison tables. Separate from literature_guides so the one-page guide store stays untouched. */
internal object LiteratureComparisonStore {
    private fun prepare(db: Connection) {
        db.createStatement().use {
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS literature_comparisons(
                course TEXT NOT NULL,
                digest TEXT NOT NULL,
                books TEXT NOT NULL,
                result TEXT,
                last_opened INTEGER NOT NULL,
                edited INTEGER NOT NULL DEFAULT 0,
                candidate TEXT,
                previous_edited TEXT,
                PRIMARY KEY(course, digest))""",
            )
        }
        val cols = BookSchemaMigration.tableColumns(db, "literature_comparisons")
        if ("edited" !in cols) {
            db.createStatement().use {
                it.executeUpdate("ALTER TABLE literature_comparisons ADD COLUMN edited INTEGER NOT NULL DEFAULT 0")
                it.executeUpdate("UPDATE literature_comparisons SET edited = 1 WHERE result IS NOT NULL")
            }
        }
        if ("candidate" !in cols) {
            db.createStatement().use { it.executeUpdate("ALTER TABLE literature_comparisons ADD COLUMN candidate TEXT") }
        }
        if ("previous_edited" !in cols) {
            db.createStatement().use { it.executeUpdate("ALTER TABLE literature_comparisons ADD COLUMN previous_edited TEXT") }
        }
    }

    fun digest(bookIds: List<String>): String {
        val canonical = bookIds.distinct().sorted().joinToString("\n")
        val bytes = MessageDigest.getInstance("SHA-256").digest("literature-comparison:v1\n$canonical".toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun latest(db: Connection, course: String): StoredComparison? {
        prepare(db)
        return db.prepareStatement(
            "SELECT books, result, edited, candidate, previous_edited FROM literature_comparisons WHERE course=? ORDER BY last_opened DESC, rowid DESC LIMIT 1",
        ).use { sql ->
            sql.setString(1, course)
            sql.executeQuery().use { rows ->
                if (rows.next()) read(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4), rows.getString(5))
                else null
            }
        }
    }

    fun load(db: Connection, course: String, key: String): StoredComparison? {
        prepare(db)
        return db.prepareStatement(
            "SELECT books, result, edited, candidate, previous_edited FROM literature_comparisons WHERE course=? AND digest=?",
        ).use { sql ->
            sql.setString(1, course)
            sql.setString(2, key)
            sql.executeQuery().use { rows ->
                if (rows.next()) read(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4), rows.getString(5))
                else null
            }
        }
    }

    fun save(db: Connection, course: String, bookIds: List<String>, table: LiteratureComparison, edited: Boolean = false) {
        prepare(db)
        db.prepareStatement(
            """INSERT INTO literature_comparisons(course, digest, books, result, last_opened, edited) VALUES(?,?,?,?,?,?)
            ON CONFLICT(course, digest) DO UPDATE SET books=excluded.books, result=excluded.result, last_opened=excluded.last_opened, edited=excluded.edited""",
        ).use { sql ->
            sql.setString(1, course)
            sql.setString(2, digest(bookIds))
            sql.setString(3, JsonArray(bookIds.map(::JsonPrimitive)).toString())
            sql.setString(4, LiteratureComparisonInput.toStoredJson(table).toString())
            sql.setLong(5, System.currentTimeMillis())
            sql.setInt(6, if (edited) 1 else 0)
            sql.executeUpdate()
        }
    }

    fun saveEdited(db: Connection, course: String, bookIds: List<String>, table: LiteratureComparison) {
        save(db, course, bookIds, table, edited = true)
    }

    fun saveGenerated(db: Connection, course: String, bookIds: List<String>, table: LiteratureComparison) {
        prepare(db)
        db.prepareStatement(
            """INSERT INTO literature_comparisons(course, digest, books, result, last_opened, edited, candidate) VALUES(?,?,?,?,?,0,NULL)
            ON CONFLICT(course, digest) DO UPDATE SET books=excluded.books, result=excluded.result, last_opened=excluded.last_opened, edited=0, candidate=NULL""",
        ).use { sql ->
            sql.setString(1, course)
            sql.setString(2, digest(bookIds))
            sql.setString(3, JsonArray(bookIds.map(::JsonPrimitive)).toString())
            sql.setString(4, LiteratureComparisonInput.toStoredJson(table).toString())
            sql.setLong(5, System.currentTimeMillis())
            sql.executeUpdate()
        }
    }

    fun saveCandidate(db: Connection, course: String, bookIds: List<String>, candidate: LiteratureComparison) {
        prepare(db)
        val updated = db.prepareStatement(
            "UPDATE literature_comparisons SET candidate=?, last_opened=? WHERE course=? AND digest=?",
        ).use { sql ->
            sql.setString(1, LiteratureComparisonInput.toStoredJson(candidate).toString())
            sql.setLong(2, System.currentTimeMillis())
            sql.setString(3, course)
            sql.setString(4, digest(bookIds))
            sql.executeUpdate()
        }
        if (updated == 0) {
            saveGenerated(db, course, bookIds, candidate)
        }
    }

    fun adoptCandidate(
        db: Connection,
        course: String,
        bookIds: List<String>,
        previousActive: LiteratureComparison,
        previousActiveEdited: Boolean,
        candidate: LiteratureComparison,
    ) {
        prepare(db)
        val key = digest(bookIds)
        val existing = load(db, course, key)
        val savedPreviousEdited = if (previousActiveEdited) {
            LiteratureComparisonInput.toStoredJson(previousActive).toString()
        } else {
            existing?.previousEdited?.toString()
        }
        upsertDraftState(
            db = db,
            course = course,
            key = key,
            bookIds = bookIds,
            resultJson = LiteratureComparisonInput.toStoredJson(candidate).toString(),
            edited = false,
            candidateJson = null,
            previousEditedJson = savedPreviousEdited,
        )
    }

    fun restorePreviousEdited(
        db: Connection,
        course: String,
        bookIds: List<String>,
        currentActive: LiteratureComparison,
        currentActiveEdited: Boolean,
        previousEdited: LiteratureComparison,
        existingCandidate: LiteratureComparison?,
    ) {
        prepare(db)
        val key = digest(bookIds)
        val nextCandidate = if (!currentActiveEdited) {
            LiteratureComparisonInput.toStoredJson(currentActive).toString()
        } else {
            existingCandidate?.let { LiteratureComparisonInput.toStoredJson(it).toString() }
        }
        val nextPreviousEdited = if (currentActiveEdited) {
            LiteratureComparisonInput.toStoredJson(currentActive).toString()
        } else {
            null
        }
        upsertDraftState(
            db = db,
            course = course,
            key = key,
            bookIds = bookIds,
            resultJson = LiteratureComparisonInput.toStoredJson(previousEdited).toString(),
            edited = true,
            candidateJson = nextCandidate,
            previousEditedJson = nextPreviousEdited,
        )
    }

    private fun upsertDraftState(
        db: Connection,
        course: String,
        key: String,
        bookIds: List<String>,
        resultJson: String,
        edited: Boolean,
        candidateJson: String?,
        previousEditedJson: String?,
    ) {
        db.prepareStatement(
            """INSERT INTO literature_comparisons(course, digest, books, result, last_opened, edited, candidate, previous_edited)
            VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(course, digest) DO UPDATE SET
                books=excluded.books,
                result=excluded.result,
                last_opened=excluded.last_opened,
                edited=excluded.edited,
                candidate=excluded.candidate,
                previous_edited=excluded.previous_edited""",
        ).use { sql ->
            sql.setString(1, course)
            sql.setString(2, key)
            sql.setString(3, JsonArray(bookIds.map(::JsonPrimitive)).toString())
            sql.setString(4, resultJson)
            sql.setLong(5, System.currentTimeMillis())
            sql.setInt(6, if (edited) 1 else 0)
            sql.setString(7, candidateJson)
            sql.setString(8, previousEditedJson)
            sql.executeUpdate()
        }
    }

    /** A book left the library: drop every comparison that cited it. */
    fun forgetBook(db: Connection, bookId: String) {
        db.prepareStatement(
            "DELETE FROM literature_comparisons WHERE EXISTS (SELECT 1 FROM json_each(books) WHERE value=?)",
        ).use {
            it.setString(1, bookId)
            it.executeUpdate()
        }
    }

    private fun read(
        booksJson: String,
        resultJson: String?,
        editedFlag: Int,
        candidateJson: String?,
        previousEditedJson: String?,
    ): StoredComparison {
        val bookIds = runCatching {
            Json.parseToJsonElement(booksJson).jsonArray.map { it.jsonPrimitive.content }
        }.getOrDefault(emptyList())
        fun parseObj(raw: String?): JsonObject? = raw?.let {
            runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
        }
        return StoredComparison(
            bookIds = bookIds,
            stored = parseObj(resultJson),
            edited = editedFlag != 0,
            candidate = parseObj(candidateJson),
            previousEdited = parseObj(previousEditedJson),
        )
    }
}
