package ru.megadrive.kotlin.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Запись локальной библиотеки игр. uri — сохранённый Android Document URI, не путь файловой системы. */
data class GameLibraryEntry(
    val id: Long,
    val displayName: String,
    val documentUri: String,
    val extension: String,
    val sizeBytes: Long,
    val addedAt: Long,
    val lastPlayedAt: Long?
)

/** Небольшая локальная SQLite-база; не требует Room, KSP или сетевых разрешений. */
class GameLibraryDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE $TABLE_GAMES (
                $COLUMN_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COLUMN_NAME TEXT NOT NULL,
                $COLUMN_URI TEXT NOT NULL UNIQUE,
                $COLUMN_EXTENSION TEXT NOT NULL,
                $COLUMN_SIZE INTEGER NOT NULL DEFAULT 0,
                $COLUMN_ADDED INTEGER NOT NULL,
                $COLUMN_PLAYED INTEGER
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX idx_games_last_played ON $TABLE_GAMES($COLUMN_PLAYED DESC, $COLUMN_ADDED DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Пока существует только версия 1. Будущие изменения добавлять через миграции,
        // не удаляя сохранённую пользователем библиотеку.
    }

    fun addOrUpdate(displayName: String, documentUri: String, extension: String, sizeBytes: Long): Long {
        require(displayName.isNotBlank())
        require(documentUri.isNotBlank())
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val existingId = db.rawQuery(
            "SELECT $COLUMN_ID FROM $TABLE_GAMES WHERE $COLUMN_URI = ?",
            arrayOf(documentUri)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        val values = ContentValues().apply {
            put(COLUMN_NAME, displayName)
            put(COLUMN_URI, documentUri)
            put(COLUMN_EXTENSION, extension.trim().removePrefix(".").lowercase())
            put(COLUMN_SIZE, sizeBytes.coerceAtLeast(0L))
            put(COLUMN_PLAYED, now)
        }
        return if (existingId == null) {
            values.put(COLUMN_ADDED, now)
            db.insertOrThrow(TABLE_GAMES, null, values)
        } else {
            // Preserve the original add date and last-played timestamp on re-import.
            db.update(TABLE_GAMES, values, "$COLUMN_ID = ?", arrayOf(existingId.toString()))
            existingId
        }
    }

    fun getAll(): List<GameLibraryEntry> {
        val result = ArrayList<GameLibraryEntry>()
        readableDatabase.query(
            TABLE_GAMES,
            arrayOf(COLUMN_ID, COLUMN_NAME, COLUMN_URI, COLUMN_EXTENSION, COLUMN_SIZE, COLUMN_ADDED, COLUMN_PLAYED),
            null, null, null, null,
            "COALESCE($COLUMN_PLAYED, $COLUMN_ADDED) DESC, $COLUMN_NAME COLLATE NOCASE ASC"
        ).use { cursor ->
            val id = cursor.getColumnIndexOrThrow(COLUMN_ID)
            val name = cursor.getColumnIndexOrThrow(COLUMN_NAME)
            val uri = cursor.getColumnIndexOrThrow(COLUMN_URI)
            val extension = cursor.getColumnIndexOrThrow(COLUMN_EXTENSION)
            val size = cursor.getColumnIndexOrThrow(COLUMN_SIZE)
            val added = cursor.getColumnIndexOrThrow(COLUMN_ADDED)
            val played = cursor.getColumnIndexOrThrow(COLUMN_PLAYED)
            while (cursor.moveToNext()) {
                result += GameLibraryEntry(
                    id = cursor.getLong(id),
                    displayName = cursor.getString(name),
                    documentUri = cursor.getString(uri),
                    extension = cursor.getString(extension),
                    sizeBytes = cursor.getLong(size),
                    addedAt = cursor.getLong(added),
                    lastPlayedAt = if (cursor.isNull(played)) null else cursor.getLong(played)
                )
            }
        }
        return result
    }

    fun markPlayed(id: Long) {
        val values = ContentValues().apply { put(COLUMN_PLAYED, System.currentTimeMillis()) }
        writableDatabase.update(TABLE_GAMES, values, "$COLUMN_ID = ?", arrayOf(id.toString()))
    }

    fun remove(id: Long): Boolean = writableDatabase.delete(
        TABLE_GAMES, "$COLUMN_ID = ?", arrayOf(id.toString())
    ) > 0

    companion object {
        private const val DATABASE_NAME = "megadrive_game_library.db"
        private const val DATABASE_VERSION = 1
        private const val TABLE_GAMES = "games"
        private const val COLUMN_ID = "id"
        private const val COLUMN_NAME = "display_name"
        private const val COLUMN_URI = "document_uri"
        private const val COLUMN_EXTENSION = "extension"
        private const val COLUMN_SIZE = "size_bytes"
        private const val COLUMN_ADDED = "added_at"
        private const val COLUMN_PLAYED = "last_played_at"
    }
}
