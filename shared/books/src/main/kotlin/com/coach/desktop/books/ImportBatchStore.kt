package com.coach.desktop.books

import java.nio.file.Path
import java.sql.Connection
import java.util.UUID

internal data class ImportBatchItem(
    val id: Long,
    val name: String,
    val source: Path?,
    val bookId: String?,
    val error: String?,
)

internal data class ImportBatch(val id: String, val items: List<ImportBatchItem>) {
    val successes get() = items.mapNotNull { it.bookId }
    val failures get() = items.filter { it.bookId == null }
    val summary get() = "成功 ${successes.size} 份，失败 ${failures.size} 份"
}

/** One local receipt per drop. A content hash written before staging links an interrupted
 * item to its committed book even if the picker has already released the source. */
internal class ImportBatchStore(private val library: TextbookLibrary) {
    companion object {
        fun install(db: Connection) {
            db.createStatement().use { it.execute("""
                CREATE TABLE IF NOT EXISTS import_batch_items(
                    id INTEGER PRIMARY KEY, batch TEXT NOT NULL, name TEXT NOT NULL,
                    source TEXT, candidate TEXT, book_id TEXT, error TEXT
                )
            """) }
            // A book may have committed just before the application closed. Complete its
            // receipt once, so a later deletion cannot turn a past success into a failure.
            db.createStatement().use { it.executeUpdate("""
                UPDATE import_batch_items SET book_id=candidate, candidate=NULL, source=NULL
                WHERE candidate IS NOT NULL AND candidate IN (SELECT id FROM books)
            """) }
        }
    }

    fun start(paths: List<Path>): String = library.withCourseDatabase { db ->
        val batch = UUID.randomUUID().toString()
        db.autoCommit = false
        db.prepareStatement("INSERT INTO import_batch_items(batch,name,source) VALUES(?,?,?)").use { sql ->
            for (path in paths) {
                sql.setString(1, batch)
                sql.setString(2, path.fileName.toString())
                sql.setString(3, path.toAbsolutePath().toString())
                sql.addBatch()
            }
            sql.executeBatch()
        }
        db.commit()
        batch
    }

    fun prepare(id: Long, path: Path) = library.withCourseDatabase { db ->
        db.prepareStatement("UPDATE import_batch_items SET name=?, source=?, candidate=NULL, error=NULL WHERE id=?").use {
            it.setString(1, path.fileName.toString())
            it.setString(2, path.toAbsolutePath().toString())
            it.setLong(3, id)
            it.executeUpdate()
        }
    }

    fun hashed(id: Long, digest: String) = library.withCourseDatabase { db ->
        db.prepareStatement("UPDATE import_batch_items SET candidate=? WHERE id=?").use {
            it.setString(1, digest)
            it.setLong(2, id)
            it.executeUpdate()
        }
    }

    fun finish(id: Long, book: String?, error: String?) = library.withCourseDatabase { db ->
        db.prepareStatement("""UPDATE import_batch_items SET candidate=NULL, book_id=?, error=?,
            source=CASE WHEN ? IS NULL THEN source ELSE NULL END WHERE id=?""").use {
            it.setString(1, book)
            it.setString(2, error)
            it.setString(3, book)
            it.setLong(4, id)
            it.executeUpdate()
        }
    }

    fun read(): List<ImportBatch> = library.withCourseDatabase { db ->
        val groups = linkedMapOf<String, MutableList<ImportBatchItem>>()
        db.createStatement().use { sql ->
            sql.executeQuery("""SELECT i.id, i.batch, i.name, i.source, COALESCE(i.book_id, b.id), i.error
                FROM import_batch_items i LEFT JOIN books b ON b.id=i.candidate ORDER BY i.id""").use { rows ->
                while (rows.next()) {
                    val book = rows.getString(5)
                    val item = ImportBatchItem(rows.getLong(1), rows.getString(3),
                        rows.getString(4)?.let { Path.of(it) }, book,
                        if (book == null) rows.getString(6) ?: "上次导入中断，可以继续导入这份文件。" else null)
                    groups.getOrPut(rows.getString(2)) { mutableListOf() }.add(item)
                }
            }
        }
        groups.map { ImportBatch(it.key, it.value) }.asReversed()
    }
}
