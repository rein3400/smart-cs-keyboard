package id.osee.smartcsime.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Offline SQLite FAQ cache with delta-sync upsert/tombstone support and instant wipe on remote revoke.
 */
class LocalFaqStore(context: Context) : SQLiteOpenHelper(context, "smart_cs_faqs.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE faqs (
                id TEXT PRIMARY KEY,
                shortcut TEXT NOT NULL,
                category TEXT NOT NULL,
                title TEXT NOT NULL,
                answer_text TEXT NOT NULL,
                version INTEGER NOT NULL,
                is_deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_faqs_shortcut ON faqs(shortcut)")
        db.execSQL("CREATE INDEX idx_faqs_category ON faqs(category)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS faqs")
        onCreate(db)
    }

    fun applyDelta(items: List<LocalFaq>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (item in items) {
                if (item.isDeleted) {
                    db.delete("faqs", "id = ?", arrayOf(item.id))
                } else {
                    val cv = ContentValues().apply {
                        put("id", item.id)
                        put("shortcut", item.shortcut)
                        put("category", item.category)
                        put("title", item.title)
                        put("answer_text", item.answerText)
                        put("version", item.version)
                        put("is_deleted", 0)
                    }
                    db.insertWithOnConflict("faqs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllActive(): List<LocalFaq> {
        val out = mutableListOf<LocalFaq>()
        readableDatabase.rawQuery(
            "SELECT id, shortcut, category, title, answer_text, version, is_deleted FROM faqs WHERE is_deleted = 0 ORDER BY shortcut ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    LocalFaq(
                        id = c.getString(0),
                        shortcut = c.getString(1),
                        category = c.getString(2),
                        title = c.getString(3),
                        answerText = c.getString(4),
                        version = c.getLong(5),
                        isDeleted = c.getInt(6) == 1,
                    )
                )
            }
        }
        return out
    }

    fun countActive(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM faqs WHERE is_deleted = 0", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun wipeAll() {
        writableDatabase.delete("faqs", null, null)
    }
}
