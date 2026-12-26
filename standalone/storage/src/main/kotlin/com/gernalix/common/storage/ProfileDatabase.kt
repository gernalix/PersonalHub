package com.gernalix.common.storage

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** The only open/close boundary. No live SQLite handles survive the caller's block. */
internal class ProfileDatabase(
    private val appId: String,
    private val schema: ProductSchema,
    private val directory: File,
) {
    private val preserve = DatabaseErrorHandler { error("Database corruption requires recovery") }

    private fun open(path: File, mode: Int): SQLiteDatabase =
        SQLiteDatabase.openDatabase(path.path, null, mode or SQLiteDatabase.NO_LOCALIZED_COLLATORS, preserve)

    private fun SQLiteDatabase.prepareWrite() {
        rawQuery("PRAGMA journal_mode=DELETE", null).use { check(it.moveToFirst() && it.getString(0) == "delete") }
        // Raw SQLite exports also copy free pages. Wipe removed payloads as each row is updated or deleted.
        rawQuery("PRAGMA secure_delete=ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
        setForeignKeyConstraintsEnabled(true)
    }

    private fun create(path: File, profile: Profile) {
        require(schema.version > 0 && !path.exists())
        open(path, SQLiteDatabase.CREATE_IF_NECESSARY).use { db ->
            db.prepareWrite()
            db.transaction {
                execSQL("""CREATE TABLE local_identity(
                    singleton INTEGER PRIMARY KEY CHECK(singleton=1), product TEXT NOT NULL,
                    profile TEXT NOT NULL, name TEXT NOT NULL, generation INTEGER NOT NULL CHECK(generation>=0))""")
                execSQL("INSERT INTO local_identity VALUES (1, ?, ?, ?, 0)", arrayOf(appId, profile.id, profile.name))
                execSQL("""CREATE TABLE local_history(
                    id TEXT PRIMARY KEY NOT NULL, recorded_at_ms INTEGER NOT NULL CHECK(typeof(recorded_at_ms)='integer'), description TEXT NOT NULL)""")
                execSQL("CREATE INDEX history_time ON local_history(recorded_at_ms DESC, id)")
                execSQL("CREATE TABLE local_settings(name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
                ProfileDocuments.create(this)
                schema.create(this)
                TimestampColumns.validate(this, installGuards = true)
                version = schema.version
            }
        }
    }

    private fun structure(db: SQLiteDatabase): List<List<String?>> =
        db.rawQuery("SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT GLOB 'sqlite_*' ORDER BY type, name", null).use {
            buildList { while (it.moveToNext()) add(List(4) { i -> it.getString(i) }) }
        }

    private val reference by lazy {
        val path = File(directory, "schema-" + UUID.randomUUID())
        try {
            create(path, Profile.create("Reference"))
            open(path, SQLiteDatabase.OPEN_READONLY).use { structure(it) }
        } finally {
            SQLiteDatabase.deleteDatabase(path)
        }
    }

    private fun identity(db: SQLiteDatabase): SnapshotInfo =
        db.rawQuery("SELECT product, profile, name, generation, singleton FROM local_identity", null).use {
            require(it.moveToFirst() && it.getString(0) == appId && it.getLong(3) >= 0L && it.getLong(4) == 1L)
            val info = SnapshotInfo(Profile(it.getString(1), it.getString(2)), it.getLong(3))
            require(!it.moveToNext())
            info
        }

    fun initialize(path: File, profile: Profile) {
        create(path, profile)
        check(inspect(path).profile == profile)
    }

    /** Only a file selected by the private catalog may need SQLite crash recovery. External
     * candidates are always detached and opened read-only by inspect(). */
    fun inspectManaged(path: File): SnapshotInfo {
        require(path.parentFile == directory && path.isFile)
        if (File(path.path + "-journal").exists()) {
            open(path, SQLiteDatabase.OPEN_READWRITE).use { db ->
                identity(db)
                db.prepareWrite()
            }
        }
        return inspect(path)
    }

    fun inspect(path: File): SnapshotInfo {
        requireStandalone(path)
        return open(path, SQLiteDatabase.OPEN_READONLY).use { db ->
            require(db.version == schema.version && structure(db) == reference)
            db.rawQuery("PRAGMA quick_check", null).use { require(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) }
            db.rawQuery("PRAGMA foreign_key_check", null).use { require(!it.moveToFirst()) }
            db.rawQuery("""SELECT 1 FROM local_history WHERE
                typeof(id) <> 'text' OR length(id) <> 36 OR typeof(recorded_at_ms) <> 'integer' OR
                typeof(description) <> 'text' OR length(description) NOT BETWEEN 1 AND 512
                LIMIT 1""", null).use { require(!it.moveToFirst()) }
            TimestampColumns.validate(db)
            ProfileDocuments.validate(db)
            schema.validate(db)
            identity(db)
        }
    }

    fun <T> read(path: File, expected: Profile, block: SQLiteDatabase.() -> T): T =
        open(path, SQLiteDatabase.OPEN_READONLY).use { db ->
            check(db.version == schema.version && identity(db).profile == expected)
            db.block()
        }

    fun generation(path: File, expected: Profile) = read(path, expected) { identity(this).generation }

    fun <T> write(
        path: File,
        expected: Profile,
        description: String,
        resultProfile: Profile = expected,
        block: SQLiteDatabase.() -> T,
    ): T = open(path, SQLiteDatabase.OPEN_READWRITE).use { db ->
        db.prepareWrite()
        db.transaction {
            require(description.isNotBlank() && description.length <= 512)
            val before = identity(this)
            check(version == schema.version && before.profile == expected)
            val result = block()
            check(inTransaction() && identity(this) == before)
            execSQL("UPDATE local_identity SET generation=?, profile=?, name=? WHERE singleton=1",
                arrayOf<Any>(Math.addExact(before.generation, 1L), resultProfile.id, resultProfile.name))
            execSQL("INSERT INTO local_history VALUES (?, ?, ?)",
                arrayOf<Any>(UUID.randomUUID().toString(), EpochMillis.now(), description))
            result
        }
    }

    fun duplicate(original: File, target: File): SnapshotInfo {
        requireStandalone(original)
        check(target.createNewFile())
        original.inputStream().use { input ->
            FileOutputStream(target).use { output ->
                check(input.copyTo(output) == original.length())
                output.fd.sync()
            }
        }
        return inspect(target)
    }

    private fun requireStandalone(path: File) {
        require(path.isFile && path.length() > 0)
        // Reject an incomplete external copy. Managed writers use DELETE mode and close under the store lock.
        for (suffix in listOf("-wal", "-journal", "-shm")) require(!File(path.path + suffix).exists())
    }

    private inline fun <T> SQLiteDatabase.transaction(block: SQLiteDatabase.() -> T): T {
        beginTransaction()
        try {
            val result = block()
            setTransactionSuccessful()
            return result
        } finally { endTransaction() }
    }
}
