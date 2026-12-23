package com.gernalix.personalhub.core.database.capsules.identity

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject

/** Cross-module merge contract. Run only inside the owning Room transaction. */
class PlaceCanonicalMerge(context: Context) {
    private val spec = context.assets.open("place-canonical-merge.json").bufferedReader().use { JSONObject(it.readText()) }
    private val checks = spec.getJSONArray("checks")
    private val updates = spec.getJSONArray("updates")

    private fun args(sql: String, target: String, source: String, now: Long): Array<Any> =
        arrayOf<Any>(target, source, now).take(if ("?3" in sql) 3 else if ("?2" in sql) 2 else 1).toTypedArray()

    fun conflict(db: SupportSQLiteDatabase, target: String, source: String): String? {
        for (i in 0 until checks.length()) {
            val check = checks.getJSONObject(i)
            val sql = check.getString("sql")
            if (db.query(sql, args(sql, target, source, 0)).use { it.moveToFirst() }) return check.getString("reason")
        }
        return null
    }

    fun apply(db: SupportSQLiteDatabase, target: String, source: String, now: Long) {
        check(db.inTransaction()) { "Place merge requires a transaction" }
        require(conflict(db, target, source) == null) { "Conflicting place data" }
        for (i in 0 until updates.length()) {
            val sql = updates.getString(i)
            db.execSQL(sql, args(sql, target, source, now))
        }
        check(!db.query("PRAGMA foreign_key_check").use { it.moveToFirst() }) { "Place merge foreign key check failed" }
    }
}
