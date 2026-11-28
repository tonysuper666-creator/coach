package com.coach.desktop.books

import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class QuizJobState(
    val status: String,
    val revision: Int,
    val notice: String = "",
    val gaps: List<String> = emptyList(),
)

/** Verified literature quizzes and in-flight/failed quiz batch states, kept apart from the one-pager JSON. */
internal object LiteratureQuizStore {
    const val STATUS_PENDING = "pending"
    const val STATUS_FAILED = "failed"
    const val STATUS_INCOMPLETE = "incomplete"

    private fun prepare(db: Connection) {
        db.createStatement().use {
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS literature_quizzes(
                course TEXT NOT NULL, digest TEXT NOT NULL, result TEXT NOT NULL, saved_at INTEGER NOT NULL,
                PRIMARY KEY(course, digest))""",
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS literature_quiz_jobs(
                course TEXT NOT NULL, digest TEXT NOT NULL, status TEXT NOT NULL,
                revision INTEGER NOT NULL DEFAULT 0, notice TEXT NOT NULL DEFAULT '',
                gaps TEXT NOT NULL DEFAULT '[]', updated_at INTEGER NOT NULL,
                PRIMARY KEY(course, digest))""",
            )
        }
    }

    fun cached(db: Connection, course: String, digest: String): JsonObject? {
        prepare(db)
        return db.prepareStatement("SELECT result FROM literature_quizzes WHERE course=? AND digest=?").use {
            it.setString(1, course)
            it.setString(2, digest)
            it.executeQuery().use { rows ->
                if (!rows.next()) return@use null
                runCatching { Json.parseToJsonElement(rows.getString(1)).jsonObject }.getOrNull()
            }
        }
    }

    fun jobState(db: Connection, course: String, digest: String): QuizJobState? {
        prepare(db)
        return db.prepareStatement(
            "SELECT status, revision, notice, gaps FROM literature_quiz_jobs WHERE course=? AND digest=?",
        ).use {
            it.setString(1, course)
            it.setString(2, digest)
            it.executeQuery().use { rows ->
                if (!rows.next()) return@use null
                val gaps = runCatching {
                    Json.parseToJsonElement(rows.getString(4)).jsonArray.map { el -> el.jsonPrimitive.content }
                }.getOrDefault(emptyList())
                QuizJobState(
                    status = rows.getString(1),
                    revision = rows.getInt(2).coerceAtLeast(0),
                    notice = rows.getString(3).orEmpty(),
                    gaps = gaps,
                )
            }
        }
    }

    fun saveJobState(
        db: Connection,
        course: String,
        digest: String,
        status: String,
        revision: Int,
        notice: String = "",
        gaps: List<String> = emptyList(),
    ) {
        prepare(db)
        db.prepareStatement(
            """INSERT INTO literature_quiz_jobs(course,digest,status,revision,notice,gaps,updated_at) VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(course,digest) DO UPDATE SET status=excluded.status, revision=excluded.revision,
                notice=excluded.notice, gaps=excluded.gaps, updated_at=excluded.updated_at""",
        ).use {
            it.setString(1, course)
            it.setString(2, digest)
            it.setString(3, status)
            it.setInt(4, revision.coerceAtLeast(0))
            it.setString(5, notice)
            it.setString(6, JsonArray(gaps.map(::JsonPrimitive)).toString())
            it.setLong(7, System.currentTimeMillis())
            it.executeUpdate()
        }
    }

    fun clearJobState(db: Connection, course: String, digest: String) {
        prepare(db)
        db.prepareStatement("DELETE FROM literature_quiz_jobs WHERE course=? AND digest=?").use {
            it.setString(1, course)
            it.setString(2, digest)
            it.executeUpdate()
        }
    }

    fun save(db: Connection, course: String, quiz: LiteratureQuizSet) {
        prepare(db)
        db.prepareStatement(
            """INSERT INTO literature_quizzes(course,digest,result,saved_at) VALUES(?,?,?,?)
            ON CONFLICT(course,digest) DO UPDATE SET result=excluded.result, saved_at=excluded.saved_at""",
        ).use {
            it.setString(1, course)
            it.setString(2, quiz.digest)
            it.setString(3, LiteratureQuiz.toStoredJson(quiz).toString())
            it.setLong(4, System.currentTimeMillis())
            it.executeUpdate()
        }
        clearJobState(db, course, quiz.digest)
    }

    fun dropDigests(db: Connection, digests: List<String>) {
        if (digests.isEmpty()) return
        prepare(db)
        val placeholders = digests.joinToString(",") { "?" }
        db.prepareStatement("DELETE FROM literature_quizzes WHERE digest IN ($placeholders)").use { statement ->
            digests.forEachIndexed { index, digest -> statement.setString(index + 1, digest) }
            statement.executeUpdate()
        }
        db.prepareStatement("DELETE FROM literature_quiz_jobs WHERE digest IN ($placeholders)").use { statement ->
            digests.forEachIndexed { index, digest -> statement.setString(index + 1, digest) }
            statement.executeUpdate()
        }
    }
}
