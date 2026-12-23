package com.gernalix.personalhub.notifications.capsules.archive

import android.database.sqlite.SQLiteDatabase

/** Global archive choice, never an Android grant or a per-profile preference. */
internal object CollectorSettings {
    fun install(db: SQLiteDatabase, missingChoice: () -> Boolean): Boolean {
        val present = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='collector_settings'", null)
            .use { it.moveToFirst() }
        if (!present) {
            val enabled = missingChoice()
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE collector_settings(id INTEGER PRIMARY KEY CHECK(id=1), continuity_enabled INTEGER NOT NULL CHECK(continuity_enabled IN (0,1)))")
                db.execSQL("INSERT INTO collector_settings(id,continuity_enabled) VALUES(1,?)", arrayOf(if (enabled) 1 else 0))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        enabled(db) // Existing empty/invalid settings are corruption, not a fresh migration.
        return !present
    }

    fun enabled(db: SQLiteDatabase): Boolean = db.rawQuery(
        "SELECT id,continuity_enabled,typeof(continuity_enabled) FROM collector_settings", null,
    ).use {
        check(it.moveToFirst() && it.getLong(0) == 1L && it.getString(2) == "integer" && it.getLong(1) in 0L..1L) {
            "Invalid notification collector settings"
        }
        val enabled = it.getLong(1) == 1L
        check(!it.moveToNext()) { "Invalid notification collector settings" }
        enabled
    }

    fun setEnabled(db: SQLiteDatabase, enabled: Boolean): Boolean {
        if (this.enabled(db) == enabled) return false
        db.compileStatement("UPDATE collector_settings SET continuity_enabled=? WHERE id=1").use {
            it.bindLong(1, if (enabled) 1L else 0L)
            check(it.executeUpdateDelete() == 1)
        }
        return true
    }
}
