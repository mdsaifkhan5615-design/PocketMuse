package com.pocketmuse.agent.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class MemoryFact(
    val id: Long,
    val category: String,
    val content: String,
    val source: String,
    val updatedAtMs: Long
)

/**
 * Permanent on-device SQLite memory for PocketMuse v4.0:
 * - Long-term user facts, preferences, corrections, and research notes
 * - Per-app UI element memory (remembers which Send/Input label worked in Antigravity, ChatGPT, etc.)
 */
class SmartMemoryDb(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                category TEXT NOT NULL,
                content TEXT NOT NULL,
                source TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mem_cat ON memories(category)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ui_maps (
                app_key TEXT NOT NULL,
                action_key TEXT NOT NULL,
                label TEXT NOT NULL,
                hits INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (app_key, action_key)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    fun rememberFact(content: String, category: String = "fact", source: String = "user"): Long {
        val clean = content.trim()
        if (clean.isEmpty()) return -1L
        val db = writableDatabase
        // Avoid exact duplicates; refresh timestamp if already present
        db.rawQuery(
            "SELECT id FROM memories WHERE LOWER(content) = LOWER(?) LIMIT 1",
            arrayOf(clean)
        ).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val cv = ContentValues().apply {
                    put("updated_at", System.currentTimeMillis())
                    put("category", category)
                }
                db.update("memories", cv, "id = ?", arrayOf(id.toString()))
                return id
            }
        }
        val cv = ContentValues().apply {
            put("category", category)
            put("content", clean.take(600))
            put("source", source)
            put("updated_at", System.currentTimeMillis())
        }
        return db.insert("memories", null, cv)
    }

    @Synchronized
    fun recallFacts(query: String = "", limit: Int = 8): List<MemoryFact> {
        val db = readableDatabase
        val out = mutableListOf<MemoryFact>()
        val terms = query.trim().lowercase()
            .split(Regex("""\s+"""))
            .filter { it.length >= 3 }
            .take(4)

        val sql: String
        val args: Array<String>
        if (terms.isEmpty()) {
            sql = "SELECT id, category, content, source, updated_at FROM memories ORDER BY updated_at DESC LIMIT ?"
            args = arrayOf(limit.toString())
        } else {
            val where = terms.joinToString(" OR ") { "LOWER(content) LIKE ?" }
            sql = "SELECT id, category, content, source, updated_at FROM memories WHERE $where ORDER BY updated_at DESC LIMIT ?"
            args = (terms.map { "%$it%" } + limit.toString()).toTypedArray()
        }

        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MemoryFact(
                        id = c.getLong(0),
                        category = c.getString(1),
                        content = c.getString(2),
                        source = c.getString(3),
                        updatedAtMs = c.getLong(4)
                    )
                )
            }
        }
        return out
    }

    @Synchronized
    fun countFacts(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM memories", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun recordUiSuccess(appKey: String, actionKey: String, label: String) {
        val ak = appKey.trim().lowercase()
        val act = actionKey.trim().lowercase()
        val lbl = label.trim()
        if (ak.isEmpty() || act.isEmpty() || lbl.isEmpty()) return
        val db = writableDatabase
        var hits = 0
        db.rawQuery(
            "SELECT hits FROM ui_maps WHERE app_key = ? AND action_key = ?",
            arrayOf(ak, act)
        ).use { c ->
            if (c.moveToFirst()) hits = c.getInt(0)
        }
        val cv = ContentValues().apply {
            put("app_key", ak)
            put("action_key", act)
            put("label", lbl)
            put("hits", hits + 1)
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("ui_maps", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun lookupUiLabel(appKey: String, actionKey: String): String? {
        readableDatabase.rawQuery(
            "SELECT label FROM ui_maps WHERE app_key = ? AND action_key = ? LIMIT 1",
            arrayOf(appKey.trim().lowercase(), actionKey.trim().lowercase())
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun countUiMaps(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM ui_maps", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun healthCheck(): Boolean = runCatching {
        readableDatabase.rawQuery("SELECT 1", null).use { it.moveToFirst() }
    }.getOrDefault(false)

    companion object {
        private const val DB_NAME = "pocketmuse_smart_memory.db"
        private const val DB_VERSION = 1
    }
}
