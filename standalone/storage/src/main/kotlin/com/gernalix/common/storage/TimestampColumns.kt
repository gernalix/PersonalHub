package com.gernalix.common.storage

import android.database.sqlite.SQLiteDatabase

/** Check product DDL on creation and actual storage classes on detached imports.
 * Calendar-only dates, recurring local times and durations are separate concepts. */
internal object TimestampColumns {
    private val instant = Regex(
        "(?:timestamp|(?:created|updated|recorded|started|ended|finished|deleted|saved|sent|opened|closed|" +
            "scheduled|visited|posted|delivered|received|checked|changed|occurred|fired|completed)_?at)" +
            "(?:_?utc)?(?:_?(?:ms|millis|seconds|s))?$", RegexOption.IGNORE_CASE,
    )

    private fun quote(identifier: String) = "\"" + identifier.replace("\"", "\"\"") + "\""

    fun validate(database: SQLiteDatabase, installGuards: Boolean = false) {
        val guards = mutableListOf<String>()
        database.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT GLOB 'sqlite_*'", null).use { tables ->
            while (tables.moveToNext()) {
                val table = quote(tables.getString(0))
                val selected = mutableListOf<String>()
                database.rawQuery("PRAGMA table_info($table)", null).use { columns ->
                    while (columns.moveToNext()) {
                        val name = columns.getString(1)
                        val type = columns.getString(2).orEmpty().trim().uppercase()
                        require(type !in setOf("DATETIME", "TIMESTAMP"))
                        if (instant.containsMatchIn(name)) require(name.endsWith("_ms"))
                        if (name.endsWith("_ms")) {
                            require(type == "INTEGER")
                            val field = quote(name)
                            selected += field
                        }
                    }
                }
                if (selected.isNotEmpty()) {
                    fun filter(prefix: String) = selected.joinToString(" OR ") { name ->
                        "($prefix$name IS NOT NULL AND typeof($prefix$name) <> 'integer')"
                    }
                    val invalidRow = filter("")
                    if (installGuards) {
                        val invalid = filter("NEW.")
                        for (event in listOf("INSERT", "UPDATE")) {
                            val name = quote("epoch_" + event + "_" + tables.getString(0))
                            guards += """CREATE TRIGGER $name BEFORE $event ON $table WHEN $invalid
                                BEGIN SELECT RAISE(ABORT, 'Integer milliseconds required'); END"""
                        }
                    }
                    database.rawQuery("SELECT 1 FROM $table WHERE $invalidRow LIMIT 1", null).use { require(!it.moveToFirst()) }
                }
            }
        }
        // Install only after closing the schema cursors, without a table scan on subsequent writes.
        guards.forEach { database.execSQL(it) }
    }
}
