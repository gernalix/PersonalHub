package com.gernalix.personalhub.core.database.capsules.backup

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A short-lived capability for adding portable preferences to one detached copy. */
class ProfileBackupSnapshot private constructor(val profileId: String, private val database: SQLiteDatabase) {
    private var open = true

    /** Existing namespaces, including empty ones, always win. Values are acquired lazily. */
    fun seedPreferences(namespace: String, values: () -> Map<String, *>): Boolean {
        check(open) { "Snapshot preparation is finished" }
        require(namespace.isNotBlank() && namespace != "ui_prefs")
        val present = database.rawQuery("SELECT 1 FROM hub_preferences WHERE namespace=?", arrayOf(namespace))
            .use { it.moveToFirst() }
        if (present) return false
        val json = encode(values())
        database.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf(namespace, json.toString()))
        return true
    }

    /** Owner-controlled merge in the private copy, for state such as pending launcher remaps. */
    fun updatePreferences(namespace: String, update: (Map<String, *>) -> Map<String, *>): Boolean {
        check(open) { "Snapshot preparation is finished" }
        require(namespace.isNotBlank() && namespace != "ui_prefs")
        val original = database.rawQuery("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(namespace))
            .use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
        val before = original?.let { json -> json.keys().asSequence().associateWith { key ->
            when (val value = json.get(key)) {
                is JSONArray -> (0 until value.length()).map { value.getString(it) }.toSet()
                JSONObject.NULL -> null
                else -> value
            }
        } }.orEmpty()
        val after = update(before.toMap())
        if (original != null && before == after) return false
        val encoded = encode(after).toString()
        if (original == null) database.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?)", arrayOf(namespace, encoded))
        else database.execSQL("UPDATE hub_preferences SET json=? WHERE namespace=?", arrayOf(encoded, namespace))
        return true
    }

    private fun encode(values: Map<String, *>): JSONObject = JSONObject().apply {
        values.forEach { (key, value) ->
            require(value == null || value is String || value is Boolean || value is Int || value is Long ||
                value is Float || value is Double || value is Set<*>) { "Unsupported portable preference value" }
            put(key, when (value) {
                is Set<*> -> JSONArray(value.filterIsInstance<String>().sorted())
                null -> JSONObject.NULL
                else -> value
            })
        }
    }

    fun seedLegacyPreferences(context: Context, namespace: String, include: (String, Any?) -> Boolean): Boolean =
        seedPreferences(namespace) {
            context.applicationContext.getSharedPreferences(namespace, Context.MODE_PRIVATE).all
                .filter { (key, value) -> include(key, value) }
        }

    internal companion object {
        fun prepare(profileId: String, file: File, prepare: (ProfileBackupSnapshot) -> Unit) {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.beginTransaction()
                val snapshot = ProfileBackupSnapshot(profileId, database)
                try {
                    val previous = database.rawQuery("SELECT * FROM hub_git_edit_context", null).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) add(ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) })
                        }
                    }
                    database.execSQL("DELETE FROM hub_git_edit_context")
                    database.execSQL(
                        "INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,'system','backup_preparation','Acquire portable settings for snapshot',?)",
                        arrayOf("backup_prepare:${UUID.randomUUID()}"),
                    )
                    prepare(snapshot)
                    database.execSQL("DELETE FROM hub_git_edit_context")
                    previous.forEach { check(database.insertOrThrow("hub_git_edit_context", null, it) != -1L) }
                    database.setTransactionSuccessful()
                } finally {
                    snapshot.open = false
                    database.endTransaction()
                }
            }
        }
    }
}
