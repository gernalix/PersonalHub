package com.gernalix.personalhub.notifications.capsules.archive

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import com.gernalix.personalhub.core.database.HubAutoExport
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.io.InputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val ARCHIVE_PAGE_SIZE = 100
private const val NORMALIZATION_BATCH_SIZE = 100
private val searchTokens = Regex("[\\p{L}\\p{N}_]+")

/** An empty pattern allows browsing. A nonblank query without searchable terms has no matches. */
internal fun archivePrefixMatch(search: String): String? {
    if (search.isBlank()) return ""
    return searchTokens.findAll(search).joinToString(" ") { "\"${it.value}*\"" }.takeIf { it.isNotEmpty() }
}

internal data class ArchiveEvent(val id: Long, val kind: String, val snapshot: JSONObject, val reason: Int?)

internal class ArchiveStore(context: Context) : SQLiteOpenHelper(context,
    File(context.noBackupFilesDir, "notifications.sqlite").absolutePath, null, 2) {
    private val applicationContext = context.applicationContext

    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, package TEXT NOT NULL, nkey TEXT NOT NULL, captured TEXT NOT NULL, payload TEXT NOT NULL, reason INTEGER)")
        db.execSQL("CREATE INDEX events_time ON events(captured DESC,id DESC)")
        db.execSQL("CREATE INDEX events_app_time ON events(package,captured DESC)")
        db.execSQL("CREATE INDEX events_key ON events(nkey,id DESC)")
        db.execSQL("CREATE TABLE active(nkey TEXT PRIMARY KEY)")
        db.execSQL("CREATE VIRTUAL TABLE event_search USING fts4(content)")
        db.execSQL("CREATE TRIGGER immutable_update BEFORE UPDATE ON events BEGIN SELECT RAISE(ABORT,'immutable event'); END")
        db.execSQL("CREATE TRIGGER immutable_delete BEFORE DELETE ON events BEGIN SELECT RAISE(ABORT,'immutable event'); END")
        NormalizedArchive.create(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        NormalizedArchive.create(db)
    }
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // Additive metadata; retain user_version=2 so the previous installed APK
        // can reopen this archive after a safe APK rollback.
        VisualAssets.create(db)
        db.beginTransaction()
        try {
            val added = CollectorSettings.install(db) {
                applicationContext.getSharedPreferences("notification_status", Context.MODE_PRIVATE)
                    .all["continuity_enabled"] as? Boolean ?: true
            }
            installBackupRevision(db)
            if (added) db.execSQL("UPDATE export_revision SET revision=revision+1 WHERE id=1")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun installBackupRevision(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS export_revision(id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL)")
        db.execSQL("INSERT OR IGNORE INTO export_revision VALUES(1,0)")
        if (db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='backup_dirty_collector_settings_DELETE'",
                null,
            ).use { it.moveToFirst() }
        ) return
        // All persistent non-FTS tables, including mappings and normalization metadata.
        // FTS shadow tables are derived from the event/message writes already captured.
        val tables = listOf("events", "active", "conversations", "notification_threads",
            "identities", "messages", "message_sources", "people_mappings", "normalization_state", "visual_assets", "collector_settings")
        tables.forEach { table ->
            listOf("INSERT", "UPDATE", "DELETE").forEach { op ->
                db.execSQL("CREATE TRIGGER IF NOT EXISTS backup_dirty_${table}_$op " +
                    "AFTER $op ON $table BEGIN UPDATE export_revision SET revision=revision+1 WHERE id=1; END")
            }
        }
    }
    @Synchronized fun backupRevision(): Long = readableDatabase.rawQuery(
        "SELECT revision FROM export_revision WHERE id=1", null,
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }

    @Synchronized fun continuityEnabled(): Boolean = CollectorSettings.enabled(readableDatabase)

    fun setContinuityEnabled(enabled: Boolean) {
        val changed = synchronized(this) {
            CollectorSettings.setEnabled(writableDatabase, enabled).also { saved ->
                if (saved) continuityRevision.update { it + 1 }
            }
        }
        if (changed) requestBackup()
    }

    /** A coherent local image and the exact revision represented by it. */
    @Synchronized fun backupSnapshot(target: File): Long {
        val revision = backupRevision()
        require(!target.exists()) { "Backup destination already exists" }
        writableDatabase.execSQL("VACUUM INTO ?", arrayOf(target.absolutePath))
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use(::validateIntegrity)
        return revision
    }

    private fun validateIntegrity(db: SQLiteDatabase) {
        VisualAssets.validate(db)
        CollectorSettings.enabled(db)
        db.rawQuery("PRAGMA quick_check", null).use {
            check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) {
                "Notification archive integrity check failed"
            }
        }
        db.rawQuery("PRAGMA foreign_key_check", null).use {
            check(!it.moveToFirst()) { "Notification archive foreign keys failed" }
        }
    }

    private fun archiveSchema(db: SQLiteDatabase) = db.rawQuery(
        """SELECT type, name, sql FROM sqlite_master
            WHERE sql IS NOT NULL AND name NOT GLOB 'sqlite_*'
              AND name != 'export_revision' AND name NOT GLOB 'backup_dirty_*'
            ORDER BY type, name""", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(3) { cursor.getString(it) })
        }
    }

    /** The coordinator acquires DatabaseVault/DatabaseGate before this owner lock. */
    fun <T> withRestoreLock(block: () -> T): T = synchronized(this) { block() }

    private fun validateRestoreCandidate(candidate: SQLiteDatabase) {
        val expectedSchema = archiveSchema(readableDatabase)
        VisualAssets.create(candidate)
        // Old backups had no portable choice. Retain the current archive's choice,
        // not a stale legacy preference; add compatibility metadata only to the copy.
        CollectorSettings.install(candidate) { continuityEnabled() }
        require(candidate.version == 2 && archiveSchema(candidate) == expectedSchema) {
            "Incompatible notification archive"
        }
        validateIntegrity(candidate)
        VisualAssets.validate(candidate, verifyBytes = true)
    }

    /** Preflight may add compatibility metadata only to its disposable private copy. */
    @Synchronized fun validateRestoreSnapshot(source: File) {
        val stage = File.createTempFile("notifications-preflight-", ".sqlite", applicationContext.cacheDir)
        try {
            source.inputStream().use { input ->
                FileOutputStream(stage).use { output -> input.copyTo(output); output.fd.sync() }
            }
            SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use(::validateRestoreCandidate)
        } finally {
            stage.delete(); archiveSidecars(stage).forEach(File::delete)
        }
    }

    /** Keep a coherent recovery copy before atomically replacing the live archive. */
    @Synchronized fun restoreSnapshot(input: InputStream) {
        val live = File(databaseName)
        val stage = File.createTempFile("notifications-restore-", ".sqlite", live.parentFile)
        val rollback = File.createTempFile("notifications-rollback-", ".sqlite", live.parentFile)
        try {
            FileOutputStream(stage).use { input.copyTo(it) }
            val currentRevision = backupRevision()
            SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { candidate ->
                validateRestoreCandidate(candidate)
                // Rebuild our own revision metadata and leave the backup visibly dirty.
                candidate.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'backup_dirty_*'", null,
                ).use { rows ->
                    buildList { while (rows.moveToNext()) add(rows.getString(0)) }
                }.forEach { name -> candidate.execSQL("DROP TRIGGER \"" + name.replace("\"", "\"\"") + "\"") }
                candidate.execSQL("DROP TABLE IF EXISTS export_revision")
                installBackupRevision(candidate)
                candidate.execSQL("UPDATE export_revision SET revision=? WHERE id=1",
                    arrayOf(Math.addExact(currentRevision, 1L)))
            }
            java.io.RandomAccessFile(stage, "rw").use { it.fd.sync() }
            check(rollback.delete())
            backupSnapshot(rollback)
            java.io.RandomAccessFile(rollback, "rw").use { it.fd.sync() }
            replaceFile(rollback, File(live.path + ".pre-restore"))
            close()
            val journal = File(live.path + "-journal")
            // Android may keep a zero-length journal in TRUNCATE mode. It has no
            // rollback pages and is safe to retire after closing the only owner.
            if (journal.isFile && journal.length() == 0L) check(journal.delete())
            check(archiveSidecars(live).none(File::exists)) {
                "Notification archive still has active SQLite sidecars"
            }
            replaceFile(stage, live)
            continuityRevision.update { it + 1 }
            invalidateConversations()
            changes.update { it + 1 }
        } finally {
            stage.delete()
            rollback.delete()
            (archiveSidecars(stage) + archiveSidecars(rollback)).forEach(File::delete)
        }
    }

    private fun archiveSidecars(file: File): List<File> =
        listOf("-wal", "-shm", "-journal").map { File(file.path + it) }

    private fun replaceFile(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // The cross-database commit marker may be durable only after this rename is durable.
        java.nio.channels.FileChannel.open(to.parentFile!!.toPath(), java.nio.file.StandardOpenOption.READ).use {
            it.force(true)
        }
    }

    fun <T> read(block: (SQLiteDatabase) -> T): T = synchronized(this) { block(readableDatabase) }

    @Synchronized fun visual(hash: String): ByteArray? = readableDatabase.rawQuery("SELECT data FROM visual_assets WHERE hash=?", arrayOf(hash)).use { if(it.moveToFirst())it.getBlob(0) else null }

    fun requestBackup() {
        runCatching { HubAutoExport.requestCoalesced(applicationContext) }
    }

    @Synchronized fun normalizePending(limit: Int = NORMALIZATION_BATCH_SIZE): Int {
        if (!NormalizedArchive.hasPending(readableDatabase)) return 0
        return normalizeBatch(limit).also { if (it > 0) requestBackup() }
    }

    suspend fun drainPendingNormalization() = withContext(Dispatchers.IO) {
        while (normalizePending() == NORMALIZATION_BATCH_SIZE) yield()
    }

    private fun normalizeBatch(limit: Int): Int {
        val batch = NormalizedArchive.process(writableDatabase, limit)
        if (batch.conversationsChanged) invalidateConversations()
        return batch.processed
    }

    fun recordCapture(snapshot: JSONObject, kind: String, reason: Int?, visuals: List<CapturedVisual>) {
        val normalization = synchronized(this) {
            append(snapshot, kind, reason, visuals)
            runCatching { normalizeBatch(NORMALIZATION_BATCH_SIZE) }
        }
        // The raw event is already durable even if its conversation transaction rolled back.
        requestBackup()
        normalization.getOrThrow()
    }

    // Immutable event insertion and change publication share this explicit transaction boundary.
    @SuppressLint("UseKtx")
    @Synchronized fun append(snapshot: JSONObject, requested: String, reason: Int? = null, visuals: List<CapturedVisual> = emptyList()): Long {
        val storedSnapshot = JSONObject(snapshot.toString()).apply { remove("visuals") }
        val db = writableDatabase
        db.beginTransaction()
        val id = try {
            val limited = VisualAssets.persist(db, visuals, storedSnapshot)
            if (limited) applicationContext.getSharedPreferences("notification_status",0).edit().putBoolean("visuals_limited",true).apply()
            val key = storedSnapshot.getString("key")
            val known = db.rawQuery("SELECT 1 FROM active WHERE nkey=?", arrayOf(key)).use { it.moveToFirst() }
            val kind = if (requested == "POSTED" && known) "UPDATED" else requested
            val id = db.insertOrThrow("events", null, ContentValues().apply {
                put("kind",kind); put("package", storedSnapshot.getString("package")); put("nkey",key)
                put("captured",utc(storedSnapshot.getString("captured"))); put("payload",storedSnapshot.toString())
                if (reason != null) put("reason",reason)
            })
            db.execSQL("INSERT INTO event_search(docid,content) VALUES(?,?)", arrayOf<Any>(id, searchable(storedSnapshot)))
            if (requested == "REMOVED") db.delete("active", "nkey=?", arrayOf(key))
            else db.execSQL("INSERT OR IGNORE INTO active(nkey) VALUES(?)", arrayOf(key))
            db.setTransactionSuccessful()
            id
        } finally { db.endTransaction() }
        changes.update { it + 1 }
        return id
    }
    /** Missing callbacks during a gap are not fabricated as REMOVED. */
    @Synchronized fun connected() { writableDatabase.delete("active",null,null) }
    @Synchronized fun event(id: Long): ArchiveEvent? = readableDatabase.rawQuery("SELECT id,kind,payload,reason FROM events WHERE id=?",arrayOf(id.toString())).use { c ->
        if (!c.moveToFirst()) null else ArchiveEvent(c.getLong(0),c.getString(1),JSONObject(c.getString(2)),if(c.isNull(3)) null else c.getInt(3))
    }
    @Synchronized fun query(search: String = "", app: String = "", from: String = "", until: String = "", before: Long = Long.MAX_VALUE): List<ArchiveEvent> =
        queryArchive(search, app, from, until, before, ARCHIVE_PAGE_SIZE)

    @Synchronized fun queryPage(search: String, app: String, from: String, until: String, before: Long? = null): ArchiveQueryPage<ArchiveEvent, Long> {
        val matches = queryArchive(search, app, from, until, before ?: Long.MAX_VALUE, ARCHIVE_PAGE_SIZE + 1)
        val events = matches.take(ARCHIVE_PAGE_SIZE)
        return ArchiveQueryPage(events, if (matches.size > events.size) events.last().id else null)
    }

    private fun queryArchive(search: String, app: String, from: String, until: String, before: Long, limit: Int): List<ArchiveEvent> {
        val clauses = mutableListOf("1=1"); val args = mutableListOf<String>()
        if(before != Long.MAX_VALUE) {
            clauses += "(captured < (SELECT captured FROM events WHERE id=?) OR (captured = (SELECT captured FROM events WHERE id=?) AND id<?))"
            args += listOf(before.toString(),before.toString(),before.toString())
        }
        if(app.isNotBlank()){clauses += "package=?";args+=app}
        if(from.isNotBlank()){clauses += "captured>=?";args+=utc(from)}
        if(until.isNotBlank()){clauses += "captured<?";args+=utc(until)}
        val match = archivePrefixMatch(search) ?: return emptyList()
        if (match.isNotEmpty()) {
            clauses += "id IN (SELECT docid FROM event_search WHERE content MATCH ?)"
            args += match
        }
        args += limit.toString()
        return readableDatabase.rawQuery("SELECT id,kind,payload,reason FROM events WHERE ${clauses.joinToString(" AND ")} ORDER BY captured DESC,id DESC LIMIT ?",args.toTypedArray()).use { c ->
            buildList { while(c.moveToNext())add(ArchiveEvent(c.getLong(0),c.getString(1),JSONObject(c.getString(2)),if(c.isNull(3)) null else c.getInt(3))) }
        }
    }
    @Synchronized fun apps(): List<String> = readableDatabase.rawQuery("SELECT DISTINCT package FROM events ORDER BY package",null).use { c -> buildList { while(c.moveToNext())add(c.getString(0)) } }
    /** Shares History's descending time/key cursor without attaching or exporting this database. */
    @Synchronized fun historyEvents(search: String, fromMs: Long?, toMs: Long?, beforeAt: Long?, beforeKey: String?, limit: Int, kind: String? = null): List<ArchiveEvent> {
        require(limit in 1..101 && (beforeAt == null) == (beforeKey == null))
        val clauses = mutableListOf("1=1")
        val args = mutableListOf<String>()
        kind?.let { clauses += "kind=?"; args += it }
        fun timestamp(value: Long) = utc(java.time.Instant.ofEpochMilli(value).toString())
        fromMs?.let { clauses += "captured>=?"; args += timestamp(it) }
        toMs?.let { clauses += "captured<=?"; args += timestamp(it) }
        beforeAt?.let {
            clauses += "(captured<? OR (captured=? AND ('notifications:'||printf('%020d',id))<?))"
            args += listOf(timestamp(it), timestamp(it), requireNotNull(beforeKey))
        }
        val match = archivePrefixMatch(search) ?: return emptyList()
        if (match.isNotEmpty()) {
            clauses += "id IN (SELECT docid FROM event_search WHERE content MATCH ?)"
            args += match
        }
        return readableDatabase.rawQuery("SELECT id,kind,payload,reason FROM events WHERE ${clauses.joinToString(" AND ")} ORDER BY captured DESC,id DESC LIMIT $limit", args.toTypedArray()).use { c ->
            buildList { while(c.moveToNext()) add(ArchiveEvent(c.getLong(0), c.getString(1), JSONObject(c.getString(2)), if(c.isNull(3)) null else c.getInt(3))) }
        }
    }
    /** VACUUM creates a coherent independent SQLite file; WAL/live files are never exported. */
    @Synchronized fun export(output: OutputStream) {
        val file = File(databaseName + ".export")
        try {
            file.delete()
            backupSnapshot(file)
            file.inputStream().use { it.copyTo(output) }
        } finally { file.delete() }
    }
    companion object {
        val changes = MutableStateFlow(0L)
        private val conversationRevision = MutableStateFlow(0L)
        val conversationChanges = conversationRevision.asStateFlow()
        fun invalidateConversations() = conversationRevision.update { it + 1 }
        private val continuityRevision = MutableStateFlow(0L)
        val continuityChanges = continuityRevision.asStateFlow()
        @Volatile private var instance: ArchiveStore? = null
        fun get(context: Context): ArchiveStore = instance ?: synchronized(this) { instance ?: ArchiveStore(context.applicationContext).also { instance=it } }
        private fun searchable(s: JSONObject): String = listOf("title","text","bigText","lines","messages","historicMessages").joinToString("\n") { s.optString(it) }
    }
}
