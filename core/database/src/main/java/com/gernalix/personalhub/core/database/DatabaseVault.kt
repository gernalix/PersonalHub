package com.gernalix.personalhub.core.database

import android.annotation.SuppressLint
import androidx.core.net.toUri
import com.gernalix.personalhub.core.database.capsules.sync.*
import com.gernalix.personalhub.core.database.capsules.backup.*
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventCapture
import android.content.Context
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.SystemClock
import android.os.Trace
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Whole-database transfer capsule. Neither feature code nor UI replaces database files. */
class ImportRolledBack(cause: Throwable) : IllegalStateException("Import rolled back; reopening the previous database", cause)

class DatabaseImportRequiresRestart(cause: Throwable, val committed: Boolean) :
    IllegalStateException(
        if (committed) "Database import committed; app restart required" else "Database import recovery requires an app restart",
        cause,
    )

class ProfileSwitchRequiresRestart(cause: Throwable, val committed: Boolean) :
    IllegalStateException(
        if (committed) "Profile switch committed; app restart required" else "Profile recovery requires an app restart",
        cause,
    )

class DatabaseReplacementPending internal constructor() :
    IllegalStateException("Restart required before changing database storage")

internal val BACKUP_EXTENSION_TABLES = setOf(
    "personalhub_backup_profile", FinanceAttachmentBackup.FILES, FinanceAttachmentBackup.CHUNKS,
)

internal val LEGACY_TIMER_SYNC_TABLES = setOf("sync_meta", "sync_queue", "sync_shadow")

// Recovery/export metadata must be durable before file handoff; retain explicit rollback boundaries.
@SuppressLint("UseKtx", "ApplySharedPref")
object DatabaseVault {
    private val operations = ReentrantLock(true)
    internal val preserveOnCorruption = DatabaseErrorHandler { }
    private const val STARTUP_SCHEMA_FINGERPRINT = "startup_gate_schema_fingerprint"
    /** Acquire this before DatabaseGate when a transfer needs both locks. */
    internal fun <T> withOperations(block: () -> T): T {
        // The startup worker itself needs this lock for interrupted-import recovery.
        DatabaseStartupGate.awaitApplicationStartup()
        return operations.withLock(block)
    }
    private const val PRE_IMPORT_BACKUP_PREFIX = "personalhub-pre-import-"
    private const val PRE_IMPORT_BACKUP_SUFFIX = ".db"
    private const val TRANSIENT_BACKUP_NAME = "personalhub-backup.db"
    private const val LEGACY_TRANSIENT_BACKUP_PREFIX = "personalhub-backup-"
    private const val STARTUP_ROLLBACK_PREFIX = "personalhub-startup-v"
    internal const val CANONICAL_DOCUMENT_URI = "canonical_document_uri"
    internal const val BACKUP_DOCUMENT_URI = "backup_document_uri"
    private val noTransferHooks = object : TransferHooks {}
    private var transferHooks: TransferHooks = noTransferHooks
    private var exportPublisherFactory: (Context, Uri) -> ExportPublisher = { context, uri -> DocumentFileExportPublisher(context, uri) }
    private var directorySyncForTests: ((File) -> Unit)? = null
    private fun rootPreferences(context: Context) =
        context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)

    internal fun preferences(context: Context) = profilePreferences(context, DatabaseProfiles.activeProfileId(context))

    private fun profilePreferences(context: Context, profileId: String) = context.getSharedPreferences(
        if (profileId == DatabaseProfiles.DEFAULT_PROFILE_ID) "personalhub_transfer" else "personalhub_transfer_$profileId",
        Context.MODE_PRIVATE,
    )
    internal fun setTransferHooksForTests(hooks: TransferHooks?) {
        transferHooks = hooks ?: noTransferHooks
    }
    fun setExportPublisherFactoryForTests(factory: ((Context, Uri) -> ExportPublisher)?) {
        exportPublisherFactory = factory ?: { context, uri -> DocumentFileExportPublisher(context, uri) }
    }
    internal fun completeBackupPublisher(context: Context, uri: Uri): ExportPublisher = exportPublisherFactory(context, uri)
    internal fun setDirectorySyncForTests(sync: ((File) -> Unit)?) {
        directorySyncForTests = sync
    }
    fun folder(context: Context): String? = rootPreferences(context).getString("tree_uri", null)
    fun error(context: Context): String? = preferences(context).getString("error", null)
    fun lastExport(context: Context): Long = preferences(context).getLong("exported_at", 0)
    fun exportedGeneration(context: Context): Long = preferences(context).getLong("exported_generation", -1)
    fun currentGeneration(context: Context): Long =
        readGeneration(PersonalHubDatabase.get(context).openHelper.readableDatabase)

    internal fun readGeneration(db: SupportSQLiteDatabase): Long =
        db.query("SELECT generation FROM hub_generation WHERE id=1").use { cursor ->
            require(cursor.moveToFirst()) { "Missing database generation" }
            cursor.getLong(0)
        }
    fun autoExportStatus(context: Context): AutoExportStatus {
        val current = currentGeneration(context)
        val exported = exportedGeneration(context)
        return AutoExportStatus(
            folderConfigured = folder(context) != null,
            currentGeneration = current,
            exportedGeneration = exported,
            lastSuccessfulExportAt = CompleteBackupExport.lastExport(context),
            lastError = CompleteBackupExport.error(context),
            stale = CompleteBackupExport.dirty(context),
        )
    }
    fun recordAutoExportFailure(context: Context, error: Throwable) {
        preferences(context).edit().putString("error", error.message ?: error.javaClass.simpleName).commit()
    }
    internal fun fileHash(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    internal fun syncCopy(source: File, target: File) {
        source.inputStream().use { input -> FileOutputStream(target).use { out -> input.copyTo(out); out.fd.sync() } }
    }
    internal fun atomicMove(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // Ensure rename durability as well as file-content durability.
        syncDirectory(to.parentFile!!)
    }
    internal fun syncDirectory(directory: File) {
        directorySyncForTests?.let { sync ->
            sync(directory)
            return
        }
        val fd = android.system.Os.open(directory.path, android.system.OsConstants.O_RDONLY, 0)
        try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
    }
    private fun sidecars(file: File) { listOf("-wal", "-shm", "-journal").forEach { File(file.path + it).delete() } }
    private fun marker(context: Context) = File(context.filesDir, "personalhub-import.pending")
    private fun damagedMarker(context: Context) = File(context.filesDir, "personalhub-import.pending.damaged")
    private fun databaseDir(context: Context) = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!

    internal fun hasPendingImport(context: Context): Boolean =
        marker(context).exists() || hasAmbiguousProfileRecovery(context)

    private fun hasAmbiguousProfileRecovery(context: Context): Boolean =
        damagedMarker(context).exists() && DatabaseProfiles.hasPendingSwitch(context)

    internal fun hasReplacementBarrier(context: Context): Boolean =
        DatabaseGate.isReplacementFrozen() || hasPendingImport(context) || BundleRestoreCoordinator.hasPending(context)

    /** Check before retiring profile runtime. File changes recheck under the operations lock. */
    fun requireReplacementAvailable(context: Context) {
        if (hasReplacementBarrier(context)) throw DatabaseReplacementPending()
    }

    private fun cleanupLegacyTransientBackups(context: Context) {
        if (marker(context).exists() || damagedMarker(context).exists()) return
        databaseDir(context).listFiles()
            ?.filter {
                it.isFile &&
                    it.name.startsWith(LEGACY_TRANSIENT_BACKUP_PREFIX) &&
                    it.name.endsWith(".db")
            }
            ?.forEach { backup ->
                sidecars(backup)
                backup.delete()
            }
    }

    private fun cleanupCompletedStartupRollbacks(context: Context) {
        if (damagedMarker(context).exists()) return
        databaseDir(context).listFiles()
            ?.filter {
                it.isFile &&
                    it.name.startsWith(STARTUP_ROLLBACK_PREFIX) &&
                    it.name.endsWith(".db")
            }
            ?.forEach { backup ->
                sidecars(backup)
                backup.delete()
            }
    }

    private fun validPendingBackup(context: Context, marker: File): File? {
        val expectedDir = databaseDir(context).canonicalFile
        val raw = runCatching { marker.readText().trim() }.getOrElse { "" }
        if (raw.isBlank()) return null
        return runCatching {
            File(raw).canonicalFile.takeIf { backup ->
                backup.isFile && (backup.parentFile == expectedDir || DatabaseRecoveryImage.isStandaloneManifest(context, backup))
            }
        }.getOrNull()
    }
    private fun writeImportMarker(context: Context, backup: File) {
        syncDirectory(backup.parentFile!!)
        val final = marker(context)
        val temp = File(context.filesDir, "${final.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(backup.canonicalPath.toByteArray())
                out.fd.sync()
            }
            transferHooks.beforeImportMarkerPublish(temp, final)
            atomicMove(temp, final)
        } finally {
            temp.delete()
        }
    }
    internal fun writeImportMarkerForTests(context: Context, backup: File) = writeImportMarker(context, backup)
    private fun retireInvalidImportMarker(context: Context, marker: File) {
        runCatching {
            val previous = damagedMarker(context)
            val damaged = if (previous.exists()) File(previous.parentFile, "${previous.name}.${UUID.randomUUID()}")
                else previous
            atomicMove(marker, damaged)
        }.getOrElse {
            preferences(context).edit().putString("error", "Invalid interrupted import marker; recovery backups were preserved").commit()
            return
        }
        preferences(context).edit().putString("error", "Invalid interrupted import marker was preserved; recovery backups were preserved").commit()
    }

    /**
     * Removes only backups that cannot be needed for an in-progress import.
     * If a marker cannot be read or validated, it is deliberately treated as pending: preserving
     * an extra recovery copy is safer than deleting the only copy that can roll back a swap.
     */
    fun cleanupOrphanedPreImportBackups(context: Context) = withOperations {
        if (damagedMarker(context).exists()) return@withOperations
        val pendingMarker = marker(context)
        val databaseDir = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile ?: return@withOperations
        val protected = when {
            !pendingMarker.exists() -> null
            else -> validPendingBackup(context, pendingMarker) ?: return@withOperations
        }
        databaseDir.listFiles()
            ?.filter { it.name.startsWith(PRE_IMPORT_BACKUP_PREFIX) && it.name.endsWith(PRE_IMPORT_BACKUP_SUFFIX) }
            ?.filter { it.canonicalFile != protected }
            ?.forEach { backup ->
                sidecars(backup)
                backup.delete()
            }
    }

    /** Run before any feature/database initialization. An interrupted replacement restores the last good DB. */
    fun recoverInterruptedImport(context: Context): Unit = withOperations {
        check(!BundleRestoreCoordinator.hasPending(context)) { "Complete restore must be recovered first" }
        cleanupLegacyTransientBackups(context)
        val marker = marker(context)
        if (!marker.exists()) {
            // A process can die after the profile intent is persisted but before the database
            // replacement journal exists. In that window neither the canonical DB nor the active
            // profile has changed, so only the orphaned intent needs to be retired. The same rule
            // is safe after the journal commit point, where both already refer to the target.
            check(!hasAmbiguousProfileRecovery(context)) { "Interrupted profile switch needs recovery" }
            DatabaseProfiles.clearPendingSwitch(context)
            return@withOperations
        }
        val backup = validPendingBackup(context, marker)
        if (backup == null) {
            retireInvalidImportMarker(context, marker)
            check(!DatabaseProfiles.hasPendingSwitch(context)) { "Interrupted profile switch needs recovery" }
            return@withOperations
        }
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        if (DatabaseRecoveryImage.isStandaloneManifest(context, backup)) {
            DatabaseRecoveryImage.restore(backup, target)
        } else {
            val recovery = File(target.parentFile, "personalhub-recover-${UUID.randomUUID()}.tmp")
            try {
                syncCopy(backup, recovery)
                // Legacy rollback images can precede the current Room schema.
                require(recovery.length() >= 100L) { "Invalid SQLite rollback image" }
                SQLiteDatabase.openDatabase(recovery.path, null, SQLiteDatabase.OPEN_READWRITE, preserveOnCorruption).use { db ->
                    // Android's FTS4 check needs a writable connection, even for verification.
                    db.beginTransactionNonExclusive()
                    try {
                        db.rawQuery("PRAGMA integrity_check", null).use { rows ->
                            require(rows.moveToFirst() && rows.getString(0) == "ok" && !rows.moveToNext()) {
                                "SQLite rollback image failed integrity check"
                            }
                        }
                    } finally {
                        db.endTransaction()
                    }
                }
                DatabaseRecoveryImage.retireSidecars(target)
                atomicMove(recovery, target)
            } finally {
                sidecars(recovery)
                recovery.delete()
            }
        }
        DatabaseProfiles.rollbackPendingSwitch(context)
        preferences(context).edit().remove("startup_gate_schema").remove("startup_gate_app_version")
            .remove(STARTUP_SCHEMA_FINGERPRINT).commit()
        check(marker.delete())
        syncDirectory(context.filesDir)
        preferences(context).edit().putString("error", "Interrupted import was rolled back").commit()
        cleanupOrphanedPreImportBackups(context)
    }

    /** Only explicitly registered and tested Room migrations may bypass the strict version gate. */
    fun supportsStartupUpgrade(version: Int?): Boolean =
        version == 25 && PersonalHubDatabase.SCHEMA_VERSION == 26

    private fun migrateStagedDatabaseIfSupported(context: Context, stage: File) {
        val version = SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val version = db.version
            require(version == PersonalHubDatabase.SCHEMA_VERSION || supportsStartupUpgrade(version)) { "Unsupported database schema $version" }
            if (version != PersonalHubDatabase.SCHEMA_VERSION) {
                val asset = "com.gernalix.personalhub.core.database.PersonalHubDatabase/$version.json"
                val entities = JSONObject(context.assets.open(asset).bufferedReader().use { it.readText() })
                    .getJSONObject("database").getJSONArray("entities")
                val tables = (0 until entities.length()).map { entities.getJSONObject(it).getString("tableName") }.toSet()
                validateExecutableTriggers(context, db, tables, ValidationSchema(db))
                val names = db.rawQuery("SELECT name FROM sqlite_master WHERE type='trigger'", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                }
                // Derived capture SQL is regenerated for the migrated column layout.
                HubActivityCapture.dropActivityTriggers(names) { db.execSQL(it) }
            }
            version
        }
        if (version == PersonalHubDatabase.SCHEMA_VERSION) return
        PersonalHubDatabase.openStaging(context, stage.absolutePath).let { staging ->
            try { staging.openHelper.writableDatabase } finally { staging.close() }
        }
    }

    /**
     * Room commits the schema before onOpen installs the triggers and generation row.
     * A killed first launch must leave either no live file or a complete database.
     * The operations lock is held throughout, including the final absence check.
     */
    private fun publishInitialDatabase(context: Context, target: File) {
        val stage = File(target.parentFile, "personalhub-first-open.tmp")
        val suffixes = listOf("-wal", "-shm", "-journal", "")
        fun requireVacantTarget() {
            check(suffixes.none { File(target.path + it).exists() }) { "Database storage is not empty" }
        }
        fun discardStage() {
            // This reserved path is never a profile, backup or import preimage.
            suffixes.forEach { Files.deleteIfExists(File(stage.path + it).toPath()) }
        }

        requireVacantTarget()
        discardStage()
        try {
            // This uses the same Room callbacks and full validation as a new profile.
            createEmptyProfileDatabase(context, stage)
            check(File(stage.path + "-wal").length() == 0L && File(stage.path + "-journal").length() == 0L) {
                "Initial database is not self-contained"
            }
            FileOutputStream(stage, true).use { it.fd.sync() }
            transferHooks.beforeInitialDatabasePublish(stage)
            requireVacantTarget()
            atomicMove(stage, target)
        } finally {
            discardStage()
        }
    }

    /** Validates the canonical database before feature code can write to it. */
    fun ensureStartupReady(context: Context): Boolean = withOperations {
        if (hasReplacementBarrier(context)) {
            preferences(context).edit().putString("error", "Database replacement needs startup recovery").commit()
            return@withOperations false
        }
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val prefs = preferences(context)
        val appVersion = runCatching {
            androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(
                context.packageManager.getPackageInfo(context.packageName, 0),
            )
        }.getOrDefault(0L)
        val cachedFingerprint = prefs.getString(STARTUP_SCHEMA_FINGERPRINT, null)
        if (
            prefs.getInt("startup_gate_schema", -1) == PersonalHubDatabase.SCHEMA_VERSION &&
            prefs.getLong("startup_gate_app_version", -1L) == appVersion && target.isFile &&
            cachedFingerprint != null &&
            runCatching {
                SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY, preserveOnCorruption).use { db ->
                    db.version == PersonalHubDatabase.SCHEMA_VERSION &&
                        PersonalHubDatabase.schemaFingerprint { db.rawQuery(it, null) } == cachedFingerprint
                }
            }.getOrDefault(false)
        ) {
            cleanupCompletedStartupRollbacks(context)
            return@withOperations true
        }

        fun validateAndRemember() = prefs.edit()
            .putInt("startup_gate_schema", PersonalHubDatabase.SCHEMA_VERSION)
            .putLong("startup_gate_app_version", appVersion)
            .putString(STARTUP_SCHEMA_FINGERPRINT, checkNotNull(validateFile(context, target, fingerprint = true).fingerprint))
            .remove("error")
            .commit()
        fun fail(message: String): Boolean {
            prefs.edit().remove("startup_gate_schema").remove("startup_gate_app_version")
                .remove(STARTUP_SCHEMA_FINGERPRINT)
                .putString("error", message).commit()
            return false
        }

        if (!target.exists()) {
            return@withOperations runCatching {
                publishInitialDatabase(context, target)
                PersonalHubDatabase.get(context).openHelper.writableDatabase
                validateAndRemember()
            }.getOrElse { fail("Database startup check failed; existing data was preserved") }
        }

        val sourceVersion = runCatching {
            SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY, preserveOnCorruption).use { it.version }
        }.getOrElse { return@withOperations fail("Database is unreadable; existing data was preserved") }
        if (supportsStartupUpgrade(sourceVersion)) {
            return@withOperations runCatching {
                // Preserve the complete original database before Room touches the schema.
                // Its WAL must be checkpointed before a byte-for-byte recovery snapshot.
                SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE, preserveOnCorruption).use { source ->
                    source.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { cursor ->
                        require(cursor.moveToFirst() && cursor.getInt(0) == 0 &&
                            cursor.getInt(1) == cursor.getInt(2)) { "Cannot checkpoint database safely" }
                    }
                }
                val backup = File(target.parentFile,
                    "$STARTUP_ROLLBACK_PREFIX$sourceVersion-${UUID.randomUUID()}.db")
                syncCopy(target, backup)
                try {
                    writeImportMarker(context, backup)
                    // AutoMigration(25 -> 26) is transactional and Room validates its schema.
                    PersonalHubDatabase.get(context).openHelper.writableDatabase
                    check(validateAndRemember()) { "Cannot persist successful schema migration" }
                    check(marker(context).delete()) { "Cannot finish schema migration safely" }
                    syncDirectory(context.filesDir)
                    cleanupCompletedStartupRollbacks(context)
                    true
                } catch (error: Throwable) {
                    PersonalHubDatabase.closeInstance()
                    if (marker(context).exists()) recoverInterruptedImport(context)
                    throw error
                }
            }.getOrElse {
                fail("Automatic database migration from schema $sourceVersion failed (${it.javaClass.simpleName}); original data was preserved")
            }
        }
        if (sourceVersion != PersonalHubDatabase.SCHEMA_VERSION) {
            return@withOperations fail("Database schema $sourceVersion is unsupported; schema ${PersonalHubDatabase.SCHEMA_VERSION} is required. Existing data was preserved")
        }
        return@withOperations runCatching {
            validateAndRemember().also { ready -> if (ready) cleanupCompletedStartupRollbacks(context) }
        }.getOrElse { fail("Database validation failed; existing data was preserved") }
    }

    private data class ValidatedFile(val generation: Long, val fingerprint: String?)

    private data class ValidationColumn(
        val affinity: String,
        val notNull: Boolean,
        val primaryKeyPosition: Int,
    )

    private class ValidationTable(val columns: Map<String, ValidationColumn>) {
        val columnNames = columns.keys.toList()
        val primaryKey = columns.entries
            .filter { it.value.primaryKeyPosition > 0 }
            .sortedBy { it.value.primaryKeyPosition }
            .map { it.key }
    }

    private class ValidationSchema(private val db: SQLiteDatabase) {
        val tableNames = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
            null,
        ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

        private val tableInfo = mutableMapOf<String, ValidationTable>()

        fun table(name: String): ValidationTable = tableInfo.getOrPut(name) {
            val quotedName = "`" + name.replace("`", "``") + "`"
            val columns = db.rawQuery("PRAGMA table_info($quotedName)", null).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(cursor.getString(1), ValidationColumn(
                            affinity = cursor.getString(2).uppercase(),
                            notNull = cursor.getInt(3) != 0,
                            primaryKeyPosition = cursor.getInt(5),
                        ))
                    }
                }
            }
            ValidationTable(columns)
        }
    }

    fun validate(context: Context, file: File): Long = validateFile(context, file, fingerprint = false).generation

    private fun validateFile(context: Context, file: File, fingerprint: Boolean): ValidatedFile = traceValidation("PH.db.validate") {
        require(file.isFile && file.length() >= 100) { "Invalid SQLite file" }
        file.inputStream().use { input -> val header = ByteArray(16); java.io.DataInputStream(input).readFully(header); require(header.contentEquals("SQLite format 3\u0000".toByteArray())) { "Invalid SQLite header" } }
        // FTS4 integrity checking uses its write-command API internally. Permit it only
        // in a transaction that is always rolled back; never commit validation writes.
        traceValidation("PH.db.validate.open") {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE, preserveOnCorruption)
        }.use { db ->
            traceValidation("PH.db.validate.beginTransaction") { db.beginTransactionNonExclusive() }
            try {
                require(db.version == PersonalHubDatabase.SCHEMA_VERSION) { "Incompatible database version" }
                val asset = "com.gernalix.personalhub.core.database.PersonalHubDatabase/${db.version}.json"
                val schema = JSONObject(context.assets.open(asset).bufferedReader().use { it.readText() }).getJSONObject("database")
                val entities = schema.getJSONArray("entities")
                val tables = (0 until entities.length()).map { entities.getJSONObject(it).getString("tableName") }.toSet()
                val actualSchema = ValidationSchema(db)
                traceValidation("PH.db.validate.triggers") {
                    validateExecutableTriggers(context, db, tables, actualSchema)
                }
                traceValidation("PH.db.validate.snapshotRevisions") {
                    com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions.validateIfPresent(db)
                }
                traceValidation("PH.db.validate.quickCheck") {
                    db.rawQuery("PRAGMA quick_check", null).use { c ->
                        val checks = buildList { while(c.moveToNext()) add(c.getString(0)) }
                        require(checks == listOf("ok")) { "SQLite integrity check failed: ${checks.take(5).joinToString()}" }
                    }
                }
                traceValidation("PH.db.validate.foreignKeys") {
                    db.rawQuery("PRAGMA foreign_key_check", null).use { require(!it.moveToFirst()) { "Invalid database relationships" } }
                }
                traceValidation("PH.db.validate.tableContracts") {
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val table = entity.getString("tableName")
                        val actual = actualSchema.table(table).columns
                        val fields = entity.getJSONArray("fields")
                        require(actual.size == fields.length()) { "Incompatible table: $table" }
                        val primary = entity.getJSONObject("primaryKey").getJSONArray("columnNames")
                        for (j in 0 until fields.length()) {
                            val f = fields.getJSONObject(j); val column = f.getString("columnName")
                            val pk = (0 until primary.length()).indexOfFirst { primary.getString(it) == column } + 1
                            val expected = ValidationColumn(f.getString("affinity"), f.optBoolean("notNull", false), pk)
                            require(actual[column] == expected) { "Incompatible column: $table.$column" }
                        }
                        val expectedKeys = mutableSetOf<String>()
                        val keys = entity.optJSONArray("foreignKeys") ?: org.json.JSONArray()
                        for (j in 0 until keys.length()) {
                            val fk = keys.getJSONObject(j); val columns = fk.getJSONArray("columns"); val referenced = fk.getJSONArray("referencedColumns")
                            for (k in 0 until columns.length()) expectedKeys.add(listOf(fk.getString("table"), columns.getString(k), referenced.getString(k), fk.getString("onUpdate"), fk.getString("onDelete")).joinToString("|"))
                        }
                        val actualKeys = db.rawQuery("PRAGMA foreign_key_list(`$table`)", null).use { c -> buildSet { while (c.moveToNext()) add((2..6).joinToString("|") { c.getString(it) }) } }
                        require(expectedKeys == actualKeys) { "Incompatible foreign keys: $table" }
                        val indexes = entity.optJSONArray("indices") ?: org.json.JSONArray()
                        val actualIndexes = db.rawQuery("PRAGMA index_list(`$table`)", null).use { c -> buildMap { while (c.moveToNext()) put(c.getString(1), c.getInt(2) != 0) } }
                        for (j in 0 until indexes.length()) {
                            val index = indexes.getJSONObject(j); val name = index.getString("name")
                            require(actualIndexes[name] == index.optBoolean("unique", false)) { "Missing or incompatible index: $name" }
                            val actualColumns = db.rawQuery("PRAGMA index_info(`$name`)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(2)) } }
                            val columns = index.getJSONArray("columnNames")
                            require(actualColumns == (0 until columns.length()).map { columns.getString(it) }) { "Incompatible index columns: $name" }
                        }
                    }
                }
                traceValidation("PH.db.validate.legacyRows") {
                    // Room validates every table PersonalHub owns above. Extra tables are intentionally
                    // tolerated: real databases can retain inert legacy tables, and an
                    // extra table cannot affect app data unless it has a trigger. The executable
                    // schema check above applies to those triggers as well.
                    val databaseTables = actualSchema.tableNames
                    require(databaseTables.none { it.startsWith("health_") }) { "PersonalHub database still contains Salute tables" }
                    fun requireNoSaluteRows(table: String, predicate: String) {
                        if (table !in databaseTables) return
                        db.rawQuery("SELECT 1 FROM `$table` WHERE $predicate LIMIT 1", null).use { rows ->
                            require(!rows.moveToFirst()) { "PersonalHub database still contains Salute records" }
                        }
                    }
                    requireNoSaluteRows("hub_entity_bindings", "module_id='salute'")
                    requireNoSaluteRows("hub_activity_log", "module_id='salute' OR source_table LIKE 'health_%'")
                    requireNoSaluteRows("hub_sync_pending", "table_name LIKE 'health_%'")
                    requireNoSaluteRows("hub_sync_known", "table_name LIKE 'health_%'")
                    requireNoSaluteRows("hub_tags", "namespace='salute'")
                }
                traceValidation("PH.db.validate.identities") {
                    com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule.validate(context, db)
                }
                traceValidation("PH.db.validate.photoHashes") {
                    validatePeoplePhotoHashes(db)
                }
                traceValidation("PH.db.validate.attachments") {
                    FinanceAttachmentBackup.validate(db)
                }
                val generation = db.rawQuery("SELECT generation FROM hub_generation WHERE id=1", null).use { c ->
                    require(c.moveToFirst()) { "Missing database generation" }
                    c.getLong(0)
                }
                val schemaFingerprint = if (fingerprint) {
                    PersonalHubDatabase.schemaFingerprint { db.rawQuery(it, null) }
                } else null
                ValidatedFile(generation, schemaFingerprint)
            } finally {
                traceValidation("PH.db.validate.rollback") { db.endTransaction() }
            }
        }
    }

    private inline fun <T> traceValidation(section: String, block: () -> T): T {
        Trace.beginSection(section)
        return try {
            block()
        } finally {
            Trace.endSection()
        }
    }

    /** Verify executable schema before any migration or validation can write. */
    private fun validateExecutableTriggers(
        context: Context,
        db: SQLiteDatabase,
        tables: Set<String>,
        schema: ValidationSchema,
    ) {
        val databaseTables = schema.tableNames
        val tableColumns = tables.associateWith { schema.table(it).columnNames }
        val localHistory = com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
        val localHistoryTables = localHistory.captureTables(tables)
        val sqlWhitespace = Regex("\\s+")
        fun normalizedTrigger(sql: String): String =
            sql.replace("IF NOT EXISTS ", "").replace(sqlWhitespace, " ").trim()

        val activityTriggers = HubActivityCapture.expectedSql(tableColumns)
        val countTriggers = mutableSetOf<String>()
        val historySearchTriggers = com.gernalix.personalhub.core.database.capsules.history.HistorySearchIndex.expectedSql()
        val snapshotRevisionTriggers = com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions.expectedSql()
        val mutationTriggers = MutationEventCapture.expectedSql(databaseTables)
        val identityTriggers = org.json.JSONArray(context.assets.open("canonical-identity-triggers.json").bufferedReader().use { it.readText() }).let { array ->
            (0 until array.length()).associate { i -> val sql = array.getString(i); sql.substringAfter("EXISTS `").substringBefore("`") to sql }
        }
        val canonicalCapsule = com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
        val extraIdentityTriggers = mapOf(canonicalCapsule.MUTATION_TRIGGER to canonicalCapsule.mutationTriggerSql)
        db.rawQuery("SELECT name, tbl_name, sql FROM sqlite_master WHERE type='trigger'", null).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0); val table = c.getString(1)
                val sql = normalizedTrigger(c.getString(2))
                if (name in PlaceCheckInCounts.triggers) {
                    require(c.getString(2) == PlaceCheckInCounts.triggers.getValue(name)) {
                        "Incompatible place check-in trigger: $name"
                    }
                    countTriggers += name
                    continue
                }
                if (name in snapshotRevisionTriggers) {
                    val expected = snapshotRevisionTriggers.getValue(name).replace(sqlWhitespace, " ").trim()
                    require(sql == expected && table == "snapshot") { "Incompatible snapshot revision trigger: $name" }
                    continue
                }
                if (name in identityTriggers || name in extraIdentityTriggers) {
                    val expected = normalizedTrigger(identityTriggers[name] ?: extraIdentityTriggers.getValue(name))
                    require(sql == expected) { "Incompatible identity trigger: $name" }
                    continue
                }
                if (name in historySearchTriggers) {
                    val expected = historySearchTriggers.getValue(name).replace(sqlWhitespace, " ").trim()
                    require(sql == expected) { "Incompatible History index trigger: $name" }
                    continue
                }
                if (name in mutationTriggers) {
                    val expected = mutationTriggers.getValue(name)
                    require(sql == expected.replace(sqlWhitespace, " ").trim()) { "Incompatible database trigger: $name" }
                    continue
                }
                if (name.startsWith(localHistory.TRIGGER_PREFIX)) {
                    require(table in localHistoryTables) { "Unexpected local history source: $table" }
                    val metadata = schema.table(table)
                    val operation = name.substringAfterLast('_')
                    val expected = localHistory.triggerSql(table, metadata.columnNames, metadata.primaryKey, operation)
                    require(name == "${localHistory.TRIGGER_PREFIX}${table}_$operation" && sql == normalizedTrigger(expected)) {
                        "Incompatible local history trigger: $name"
                    }
                    continue
                }
                val op = name.substringAfterLast('_')
                if (name.startsWith("hub_activity_")) {
                    require(table in tables && HubActivityCapture.acceptsTrigger(sql, activityTriggers[name])) { "Incompatible activity trigger: $name" }
                    continue
                }
                require(table in databaseTables && op in listOf("INSERT", "UPDATE", "DELETE")) { "Unexpected database trigger: $name" }
                val expected = when (name) {
                    "hub_dirty_${table}_$op" -> {
                        // Older Timer sync tables can retain valid generation triggers from
                        // before they were excluded from new trigger installation. Validate
                        // their exact SQL here; Room removes them on the next database open.
                        require(table !in SyncJournal.excluded || table in LEGACY_TIMER_SYNC_TABLES || table in BACKUP_EXTENSION_TABLES || table == "finance_cards")
                        "CREATE TRIGGER `hub_dirty_${table}_$op` AFTER $op ON `$table` BEGIN UPDATE hub_generation SET generation=generation+1 WHERE id=1; END"
                    }
                    "hub_sync_${table}_$op" -> {
                        require(table !in SyncJournal.excluded)
                        SyncJournal.trigger(table, schema.table(table).primaryKey, op)
                    }
                    "hub_git_dirty_${table}_$op" -> {
                        require(table !in GitDataTracking.operationalTables && table !in SyncJournal.excluded)
                        val metadata = schema.table(table)
                        GitDataTracking.trigger(table, metadata.columnNames, metadata.primaryKey, op)
                    }
                    else -> error("Unexpected database trigger: $name")
                }
                require(sql == expected) { "Incompatible database trigger: $name" }
            }
        }
        PlaceCheckInCounts.validateIfPresent(db, countTriggers)
    }

    private const val PHOTO_HASH_CHUNK_BYTES = 256 * 1024

    /**
     * Original People photos can be larger than Android's CursorWindow.
     * Hash each BLOB in bounded 256 KiB pieces, preserving the original SHA-256
     * integrity requirement for export and import without loading it into a cursor.
     * SQLite substr offsets are one-based; the third argument is a byte COUNT.
     */
    private fun validatePeoplePhotoHashes(db: SQLiteDatabase) {
        db.rawQuery("SELECT field_id, length(bytes), sha256 FROM people_photos", null).use { photos ->
            while (photos.moveToNext()) {
                val photoId = photos.getLong(0)
                val totalBytes = photos.getLong(1)
                val expectedHash = photos.getString(2)
                require(totalBytes >= 0L) { "Photo integrity check failed" }
                val digest = MessageDigest.getInstance("SHA-256")
                var offset = 1L
                while (offset <= totalBytes) {
                    val count = minOf(PHOTO_HASH_CHUNK_BYTES.toLong(), totalBytes - offset + 1).toInt()
                    db.rawQuery(
                        "SELECT substr(bytes, ?, ?) FROM people_photos WHERE field_id=?",
                        arrayOf(offset.toString(), count.toString(), photoId.toString()),
                    ).use { chunk ->
                        require(chunk.moveToFirst()) { "Photo integrity check failed" }
                        val bytes = chunk.getBlob(0)
                        require(bytes != null && bytes.size == count) { "Photo integrity check failed" }
                        digest.update(bytes)
                    }
                    offset += count
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                require(actual == expectedHash) { "Photo integrity check failed" }
            }
        }
    }

    fun configureFolder(context: Context, uri: Uri) = withOperations {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(DocumentFile.fromTreeUri(context, uri)?.canWrite() == true) { "Export folder is not writable" }
        // Invalidate per-profile identities before publishing the new destination. A failed
        // commit leaves the old destination usable and forces its next export to recheck.
        DatabaseProfiles.list(context).forEach { profile ->
            check(profilePreferences(context, profile.id).edit()
                .putLong("exported_generation", -1)
                .putLong("exported_auxiliary_revision", -1)
                .remove(CANONICAL_DOCUMENT_URI)
                .remove(BACKUP_DOCUMENT_URI)
                .commit())
        }
        check(rootPreferences(context).edit().putString("tree_uri", uri.toString()).commit())
        HubAutoExport.requestAfterSave(context)
    }

    /** Checkpoint plus writer exclusion works on every supported Android SQLite version, including API 29. */
    internal fun snapshot(context: Context, target: File): Long = DatabaseGate.access {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c -> require(c.moveToFirst() && c.getInt(0) == 0) { "Database busy; export will retry" } }
        syncCopy(context.getDatabasePath(PersonalHubDatabase.DB_NAME), target)
        validateDetachedSnapshot(context, target)
    }

    private fun validateDetachedSnapshot(context: Context, target: File): Long {
        // Only the detached snapshot changes journal mode: it must travel without sidecars.
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE, preserveOnCorruption).use { copy ->
            copy.rawQuery("PRAGMA journal_mode=DELETE", null).use { c -> require(c.moveToFirst() && c.getString(0).equals("delete", true)) }
        }
        return validate(context, target)
    }

    /** Take the preimage before replacing storage under the database gate. */
    internal fun replacementPreimage(context: Context, snapshotFile: File, recoveryDirectory: File): File {
        val current = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        if (!DatabaseRecoveryImage.exists(current) || PersonalHubDatabase.hasOpenInstance() &&
            !DatabaseStartupGate.requiresDatabaseRecovery()
        ) {
            snapshot(context, snapshotFile)
            return snapshotFile
        }
        PersonalHubDatabase.closeInstance()
        if (current.isFile && !DatabaseRecoveryImage.hasSidecars(current) &&
            current.canonicalFile == File(current.parentFile!!.canonicalFile, current.name)
        ) {
            // A healthy closed database still takes the ordinary rollback path.
            syncCopy(current, snapshotFile)
            try {
                validateDetachedSnapshot(context, snapshotFile)
                return snapshotFile
            } catch (error: Exception) {
                Files.deleteIfExists(snapshotFile.toPath())
                sidecars(snapshotFile)
                if (error !is IllegalArgumentException && error !is SQLiteException) throw error
            }
        }
        return DatabaseRecoveryImage.capture(current, recoveryDirectory)
    }

    fun backupCurrent(context: Context): File = withOperations {
        requireReplacementAvailable(context)
        cleanupLegacyTransientBackups(context)
        File(context.cacheDir, TRANSIENT_BACKUP_NAME).also { target ->
            sidecars(target)
            target.delete()
            snapshot(context, target)
        }
    }

    private fun verifyExportFile(
        context: Context,
        publisher: ExportPublisher,
        source: File,
        exported: ExportFile,
        generation: Long,
    ) {
        val verify = File(context.cacheDir, "personalhub-verify-${UUID.randomUUID()}.db")
        try {
            publisher.readTo(exported, verify)
            // Android can change SQLite journal metadata when opening the detached file.
            // Compare the provider's original bytes before opening it for schema validation.
            val sameBytes = source.length() == verify.length() && fileHash(source) == fileHash(verify)
            require(validate(context, verify) == generation) { "Export generation differs" }
            require(sameBytes) { "Export readback differs" }
        } finally {
            verify.delete()
            sidecars(verify)
        }
    }

    private fun canonicalExportName(context: Context) = DatabaseProfiles.exportStem(context) + ".db"
    private fun legacyBackupExportName(context: Context) = canonicalExportName(context) + ".bak"
    private fun stagedExportName(context: Context) = canonicalExportName(context) + ".tmp"
    private fun previousExportName(context: Context) = canonicalExportName(context) + ".old.tmp"

    private fun documentUriPreference(context: Context, name: String) = when (name) {
        canonicalExportName(context) -> CANONICAL_DOCUMENT_URI
        else -> error("Unsupported stable export name: $name")
    }

    private fun retireLegacyExportBackup(
        context: Context,
        prefs: android.content.SharedPreferences,
        publisher: ExportPublisher,
    ) {
        val backupName = legacyBackupExportName(context)
        val seen = mutableSetOf<String>()
        fun remove(file: ExportFile?) {
            if (file == null || !seen.add(file.identity)) return
            require(file.name == backupName) { "Stored backup identity now names ${file.name}" }
            require(file.delete()) { "Cannot delete obsolete auto-export backup $backupName" }
        }
        prefs.getString(BACKUP_DOCUMENT_URI, null)?.let { identity ->
            remove(publisher.open(identity))
        }
        remove(publisher.find(backupName))
        require(prefs.edit().remove(BACKUP_DOCUMENT_URI).commit()) {
            "Cannot retire obsolete auto-export backup identity"
        }
    }

    private fun retireLegacyExportArtifacts(context: Context, publisher: ExportPublisher) {
        val canonicalName = canonicalExportName(context)
        val stem = canonicalName.removeSuffix(".db")
        publisher.list().filter { file ->
            val name = file.name ?: return@filter false
            (name.startsWith("$stem-") && name.endsWith(".tmp")) ||
                (name.startsWith("$stem (") && name.endsWith(").db") &&
                    name.removePrefix("$stem (").removeSuffix(").db").all(Char::isDigit))
        }.forEach { file ->
            require(file.delete()) { "Cannot delete obsolete auto-export artifact ${file.name}" }
        }
    }

    private fun persistCanonicalExportIdentity(
        prefs: android.content.SharedPreferences,
        file: ExportFile,
    ) {
        require(
            prefs.edit().putString(CANONICAL_DOCUMENT_URI, file.identity).commit()
        ) { "Cannot persist canonical export identity" }
    }

    private fun createNamedExportFile(publisher: ExportPublisher, name: String): ExportFile {
        val created = publisher.create(name)
        if (created.name != name) {
            runCatching { created.delete() }
            error("Provider created ${created.name ?: "an unnamed document"} instead of $name")
        }
        return created
    }

    /**
     * Repairs a publish interrupted while only transient SAF documents existed.
     * Steady state is exactly one canonical database document.
     */
    private fun recoverInterruptedExport(
        context: Context,
        prefs: android.content.SharedPreferences,
        publisher: ExportPublisher,
    ): ExportFile? {
        val canonicalName = canonicalExportName(context)
        val stageName = stagedExportName(context)
        val oldName = previousExportName(context)
        val stored = prefs.getString(CANONICAL_DOCUMENT_URI, null)?.let(publisher::open)
        if (stored != null && stored.name != canonicalName) {
            require(prefs.edit().remove(CANONICAL_DOCUMENT_URI).commit()) {
                "Cannot retire stale canonical export identity"
            }
        }
        val canonical = publisher.find(canonicalName)
            ?: stored?.takeIf { it.name == canonicalName }
        val old = publisher.find(oldName)
        val staged = publisher.find(stageName)

        if (canonical != null) {
            if (old != null) require(old.delete()) { "Cannot delete stale previous export" }
            if (staged != null) require(staged.delete()) { "Cannot delete stale staged export" }
            persistCanonicalExportIdentity(prefs, canonical)
            return canonical
        }

        if (old != null) {
            val restored = publisher.rename(old, canonicalName)
            if (staged != null) require(staged.delete()) { "Cannot delete stale staged export" }
            persistCanonicalExportIdentity(prefs, restored)
            return restored
        }

        if (staged != null) {
            val verify = File(context.cacheDir, "personalhub-export-recovery-${UUID.randomUUID()}.db")
            try {
                publisher.readTo(staged, verify)
                validate(context, verify)
                val promoted = publisher.rename(staged, canonicalName)
                persistCanonicalExportIdentity(prefs, promoted)
                return promoted
            } catch (_: Throwable) {
                runCatching { staged.delete() }
            } finally {
                verify.delete()
            }
        }

        require(prefs.edit().remove(CANONICAL_DOCUMENT_URI).commit()) {
            "Cannot clear missing canonical export identity"
        }
        return null
    }

    private fun existingStableExportFile(
        context: Context,
        prefs: android.content.SharedPreferences,
        publisher: ExportPublisher,
        name: String,
    ): ExportFile? {
        val preference = documentUriPreference(context, name)
        prefs.getString(preference, null)?.let { identity ->
            publisher.open(identity)?.let { stored ->
                require(stored.name == name) { "Stored $name identity now names ${stored.name}" }
                return stored
            }
            require(prefs.edit().remove(preference).commit()) { "Cannot retire missing $name identity" }
        }
        val found = publisher.find(name) ?: return null
        require(found.name == name) { "Provider resolved ${found.name} instead of $name" }
        require(prefs.edit().putString(preference, found.identity).commit()) { "Cannot persist $name identity" }
        return found
    }

    private fun stableExportFile(
        context: Context,
        prefs: android.content.SharedPreferences,
        publisher: ExportPublisher,
        name: String,
    ): ExportFile {
        existingStableExportFile(context, prefs, publisher, name)?.let { return it }
        val created = publisher.create(name)
        if (created.name != name) {
            runCatching { created.delete() }
            error("Provider created ${created.name ?: "an unnamed document"} instead of $name")
        }
        require(prefs.edit().putString(documentUriPreference(context, name), created.identity).commit()) {
            "Cannot persist $name identity"
        }
        return created
    }

    private fun refreshedStableExportFile(publisher: ExportPublisher, file: ExportFile, name: String): ExportFile {
        val refreshed = requireNotNull(publisher.open(file.identity)) { "Provider lost $name identity" }
        require(refreshed.name == name) { "Provider renamed $name to ${refreshed.name}" }
        return refreshed
    }

    private fun validateAuxiliary(name: String, file: File) {
        require(file.isFile && file.length() > 0) { "Auxiliary SQLite snapshot missing" }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("PRAGMA quick_check", null).use {
                val status = if (it.moveToFirst()) it.getString(0) else "no result"
                require(status == "ok") { "Auxiliary SQLite quick_check: $status" }
            }
            db.rawQuery("PRAGMA foreign_key_check", null).use {
                require(!it.moveToFirst()) { "Auxiliary SQLite foreign keys failed" }
            }
            if (name == "notifications.sqlite") {
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('events','messages','people_mappings')", null)
                    .use { require(it.count == 3) { "Notification archive tables missing" } }
            }
        }
    }

    /** Publish a detached copy only after verifying the provider's readback. */
    private fun publishDetached(
        context: Context,
        publisher: ExportPublisher,
        name: String,
        stage: File,
        validate: (File) -> Unit,
    ) {
        val stageName = "$name.tmp"
        val oldName = "$name.old.tmp"
        fun verify(file: ExportFile, original: File) {
            val readback = File(context.cacheDir, "personalhub-export-check-${UUID.randomUUID()}.db")
            try {
                publisher.readTo(file, readback)
                require(original.length() == readback.length() && fileHash(original) == fileHash(readback)) {
                    "Export readback differs"
                }
                // Validate the detached copy after hashing: FTS4 checks can open
                // internal writable structures on Android even for a read-only query.
                validate(readback)
            } finally { readback.delete(); sidecars(readback) }
        }

        fun validPublishedCopy(document: ExportFile): Boolean {
            val probe = File(context.cacheDir, "personalhub-export-recovery-${UUID.randomUUID()}.db")
            try {
                // Provider I/O errors must leave both copies untouched for a future retry.
                publisher.readTo(document, probe)
                return runCatching { validate(probe) }.isSuccess
            } finally {
                probe.delete()
                sidecars(probe)
            }
        }

        var previous = publisher.find(name)
        publisher.find(oldName)?.let { abandoned ->
            val current = previous
            if (current != null && validPublishedCopy(current)) {
                require(abandoned.delete()) { "Cannot retire previous export" }
            } else {
                require(validPublishedCopy(abandoned)) { "Previous export cannot be validated" }
                if (current != null) require(current.delete()) { "Cannot retire damaged export" }
                previous = publisher.rename(abandoned, name)
            }
        }
        publisher.find(stageName)?.let { require(it.delete()) { "Cannot retire auxiliary stage" } }

        validate(stage)
        val staged = createNamedExportFile(publisher, stageName)
        try {
            publisher.writeFrom(stage, staged)
            verify(staged, stage)
            previous?.let { publisher.rename(it, oldName) }
            val canonical = publisher.rename(staged, name)
            verify(canonical, stage)
            publisher.find(oldName)?.let { require(it.delete()) { "Cannot retire previous export" } }
        } catch (error: Throwable) {
            runCatching {
                val old = publisher.find(oldName)
                if (old != null) {
                    publisher.find(name)?.let { require(it.delete()) }
                    publisher.rename(old, name)
                } else if (previous == null) {
                    publisher.find(name)?.delete()
                }
                publisher.find(stageName)?.delete()
            }
            throw error
        }
    }

    private fun exportAuxiliary(
        context: Context,
        publisher: ExportPublisher,
        source: AuxiliaryDatabaseExport,
    ): Long {
        val name = source.fileName
        require(name.matches(Regex("[a-zA-Z0-9_-]+\\.sqlite")))
        val stage = File(context.cacheDir, "personalhub-aux-${UUID.randomUUID()}.sqlite")
        try {
            val revision = source.snapshot(context, stage)
            require(revision >= 0) { "Invalid auxiliary revision" }
            publishDetached(context, publisher, name, stage) { validateAuxiliary(name, it) }
            return revision
        } finally {
            stage.delete()
            sidecars(stage)
        }
    }

    // Inactive profiles are immutable between switches and must also reach a newly configured folder.
    private fun inactiveProfiles(context: Context): List<DatabaseProfile> {
        val active = DatabaseProfiles.activeProfileId(context)
        return DatabaseProfiles.list(context).filter { it.id != active }
    }

    private fun inactiveFingerprint(folder: String, profile: DatabaseProfile, file: File): String =
        if (file.isFile) org.json.JSONArray(listOf(folder, profile.name, file.length(), file.lastModified())).toString()
        else ""

    internal fun inactiveProfilesDirty(context: Context): Boolean {
        val folder = folder(context) ?: return false
        return inactiveProfiles(context).any { profile ->
            val fingerprint = inactiveFingerprint(folder, profile, DatabaseProfiles.databaseFile(context, profile.id))
            fingerprint.isEmpty() || fingerprint != rootPreferences(context).getString("profile_export_${profile.id}", null)
        }
    }

    internal fun invalidateInactiveProfileExport(context: Context, id: String) {
        check(rootPreferences(context).edit().remove("profile_export_$id").commit())
    }

    fun exportInactiveProfiles(context: Context, force: Boolean = false): Boolean = withOperations {
        if (hasReplacementBarrier(context)) return@withOperations false
        val folder = folder(context) ?: return@withOperations false
        val prefs = rootPreferences(context)
        val publisher = exportPublisherFactory(context, Uri.parse(folder))
        inactiveProfiles(context).forEach { profile ->
            val file = DatabaseProfiles.databaseFile(context, profile.id)
            val fingerprint = inactiveFingerprint(folder, profile, file)
            require(fingerprint.isNotEmpty()) { "Inactive profile database missing" }
            val key = "profile_export_${profile.id}"
            if (!force && fingerprint == prefs.getString(key, null)) return@forEach
            val stage = File(context.cacheDir, "personalhub-profile-export-${UUID.randomUUID()}.db")
            try {
                syncCopy(file, stage)
                migrateStagedDatabaseIfSupported(context, stage)
                validate(context, stage)
                retireBackupExtensionTriggers(stage)
                val captured = FinanceAttachmentBackup.populate(context, stage)
                writeProfileIdentity(stage, profile)
                require(readProfileIdentity(stage) == profile) { "Profile metadata differs" }
                publishDetached(context, publisher, DatabaseProfiles.exportFileName(profile.id), stage) {
                    validate(context, it)
                }
                if (captured) {
                    val retained = File(file.parentFile, "attachments-${UUID.randomUUID()}.tmp")
                    try {
                        syncCopy(stage, retained)
                        atomicMove(retained, file)
                    } finally { retained.delete() }
                }
                check(prefs.edit().putString(key, inactiveFingerprint(folder, profile, file)).commit())
            } finally {
                stage.delete()
                sidecars(stage)
            }
        }
        true
    }

    private fun retireBackupExtensionTriggers(file: File) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            BACKUP_EXTENSION_TABLES.forEach { table ->
                listOf("INSERT", "UPDATE", "DELETE").forEach { op ->
                    db.execSQL("DROP TRIGGER IF EXISTS `hub_dirty_${table}_$op`")
                }
            }
        }
    }

    private fun writeProfileIdentity(file: File, profile: DatabaseProfile) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS personalhub_backup_profile(id TEXT NOT NULL, name TEXT NOT NULL)")
                db.execSQL("DELETE FROM personalhub_backup_profile")
                db.execSQL("INSERT INTO personalhub_backup_profile(id,name) VALUES(?,?)", arrayOf(profile.id, profile.name))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    internal fun readProfileIdentity(file: File): DatabaseProfile =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT id,name FROM personalhub_backup_profile", null).use { rows ->
                require(rows.moveToFirst()) { "Backup profile identity missing" }
                val profile = DatabaseProfile(rows.getString(0), rows.getString(1))
                require(!rows.moveToNext()) { "Backup contains multiple profile identities" }
                profile
            }
        }

    fun restoreInactiveProfile(context: Context, uri: Uri): DatabaseProfile = withOperations {
        requireReplacementAvailable(context)
        val stage = File(context.cacheDir, "personalhub-profile-restore-${UUID.randomUUID()}.db")
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                FileOutputStream(stage).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            migrateStagedDatabaseIfSupported(context, stage)
            validate(context, stage)
            val profile = readProfileIdentity(stage)
            DatabaseProfiles.requireRestorable(context, profile)
            DatabaseProfiles.finishPendingDeletion(context, profile.id)
            val destination = DatabaseProfiles.databaseFile(context, profile.id)
            // Some older full restores left the removed profile's files in this slot.
            val recovery = File(context.noBackupFilesDir.canonicalFile, "profile-restore-recovery")
            DatabaseProfiles.preserveDetachedStorage(context, profile.id, File(recovery, "detached-${profile.id}-${UUID.randomUUID()}"))
            check(destination.parentFile!!.mkdirs() || destination.parentFile!!.isDirectory)
            val pending = File(destination.parentFile, "restore-${UUID.randomUUID()}.tmp")
            try {
                syncCopy(stage, pending)
                atomicMove(pending, destination)
                try {
                    DatabaseProfiles.registerRestored(context, profile)
                } catch (error: Throwable) {
                    destination.delete()
                    throw error
                }
            } finally { pending.delete() }
            HubAutoExport.requestAfterSave(context)
            profile
        } finally {
            stage.delete()
            sidecars(stage)
        }
    }

    /** All registered database snapshots in one private portable archive; no SAF publication. */
    fun prepareDatabaseBundle(context: Context): File = withOperations {
        requireReplacementAvailable(context)
        val profiles = DatabaseProfiles.list(context)
        val active = DatabaseProfiles.activeProfileId(context)
        val directory = File(context.cacheDir, "database-bundle-${UUID.randomUUID()}")
        check(directory.mkdir()) { "Cannot create private database bundle staging" }
        try {
            val files = linkedMapOf<String, File>()
            val attachments = mutableListOf<BundleAttachment>()
            val capturedProfiles = profiles.map { profile ->
                val path = DatabaseBackupBundle.profilePath(profile.id)
                val stage = File(directory, "profile-${files.size}.db")
                if (profile.id == active) snapshot(context, stage)
                else {
                    val source = DatabaseProfiles.databaseFile(context, profile.id)
                    require(source.isFile) { "Inactive profile database missing" }
                    require(File(source.path + "-wal").length() == 0L) { "Inactive profile has pending WAL data" }
                    syncCopy(source, stage)
                    migrateStagedDatabaseIfSupported(context, stage)
                }
                retireBackupExtensionTriggers(stage)
                HubAutoExport.prepareSnapshot(context, profile.id, stage)
                FinanceAttachmentBackup.populate(context, stage)
                writeProfileIdentity(stage, profile)
                val generation = validate(context, stage)
                files[path] = stage
                attachments += ExternalFileSnapshot.capture(context, stage, profile.id, directory, files)
                BundleProfile(profile.id, profile.name, generation)
            }
            val archives = HubAutoExport.auxiliary()?.let { source ->
                val path = DatabaseBackupBundle.archivePath(source.fileName)
                val stage = File(directory, "archive.sqlite")
                val revision = source.snapshot(context, stage)
                require(revision >= 0) { "Invalid auxiliary revision" }
                validateAuxiliary(source.fileName, stage)
                files[path] = stage
                listOf(BundleArchive(source.fileName, revision))
            }.orEmpty()
            DatabaseBackupBundle.create(context,
                BundleMetadata(active, System.currentTimeMillis(), capturedProfiles, archives, attachments), files)
        } finally { directory.deleteRecursively() }
    }

    internal fun invalidateBundleExportState(context: Context) {
        check(rootPreferences(context).edit().remove("bundle_export_fingerprint").commit())
        DatabaseProfiles.list(context).forEach { profile ->
            check(profilePreferences(context, profile.id).edit().putLong("exported_generation", -1)
                .putLong("exported_auxiliary_revision", -1).remove("startup_gate_schema")
                .remove(STARTUP_SCHEMA_FINGERPRINT)
                .remove("startup_gate_app_version").commit())
        }
    }

    fun exportNow(context: Context): Boolean = withOperations {
        if (hasReplacementBarrier(context)) return@withOperations false
        val uri = folder(context)?.let(Uri::parse) ?: return@withOperations false
        val prefs = preferences(context)
        val stage = File(context.cacheDir, "personalhub-export-${UUID.randomUUID()}.db")
        val canonicalName = canonicalExportName(context)
        val stageName = stagedExportName(context)
        val oldName = previousExportName(context)
        try {
            val generation = snapshot(context, stage)
            retireBackupExtensionTriggers(stage)
            if (FinanceAttachmentBackup.populate(context, stage)) {
                FinanceAttachmentBackup.retainCaptured(context, stage)
            }
            writeProfileIdentity(stage, DatabaseProfiles.active(context))
            val publisher = exportPublisherFactory(context, uri)
            val previous = recoverInterruptedExport(context, prefs, publisher)
            val staged = createNamedExportFile(publisher, stageName)
            var old: ExportFile? = null
            try {
                publisher.writeFrom(stage, staged)
                verifyExportFile(context, publisher, stage, staged, generation)
                if (previous != null) {
                    old = publisher.rename(previous, oldName)
                }
                val canonical = publisher.rename(staged, canonicalName)
                verifyExportFile(context, publisher, stage, canonical, generation)
                if (old != null) {
                    require(old.delete()) { "Cannot retire previous canonical export" }
                    old = null
                }
                retireLegacyExportBackup(context, prefs, publisher)
                retireLegacyExportArtifacts(context, publisher)
                persistCanonicalExportIdentity(prefs, canonical)
                require(prefs.edit().putLong("exported_generation", generation)
                    .putLong("exported_at", System.currentTimeMillis()).remove("error").commit()
                ) { "Cannot persist successful export state" }
                true
            } catch (error: Throwable) {
                runCatching {
                    val previousNow = old ?: publisher.find(oldName)
                    if (previousNow != null) {
                        publisher.find(canonicalName)?.let { require(it.delete()) }
                        val restored = publisher.rename(previousNow, canonicalName)
                        persistCanonicalExportIdentity(prefs, restored)
                    } else if (previous == null) {
                        // First-ever export: a failed readback must not leave a corrupt canonical.
                        publisher.find(canonicalName)?.delete()
                    }
                    publisher.find(stageName)?.delete()
                }
                throw error
            }
        } catch (error: Throwable) {
            prefs.edit().putString("error", error.message ?: error.javaClass.simpleName).commit()
            throw error
        } finally { stage.delete() }
    }

    /** Export a separate SQLite archive without needlessly rewriting the unchanged main database. */
    fun exportAuxiliaryNow(context: Context, source: AuxiliaryDatabaseExport): Boolean = withOperations {
        if (hasReplacementBarrier(context)) return@withOperations false
        val uri = folder(context)?.let(Uri::parse) ?: return@withOperations false
        val prefs = preferences(context)
        try {
            val revision = exportAuxiliary(context, exportPublisherFactory(context, uri), source)
            require(prefs.edit()
                .putLong("exported_auxiliary_revision", revision)
                .putLong("exported_auxiliary_at", System.currentTimeMillis())
                .remove("auxiliary_error").commit()
            ) { "Could not persist auxiliary export revision" }
            true
        } catch (error: Throwable) {
            prefs.edit().putString("auxiliary_error", error.message ?: error.javaClass.simpleName).commit()
            throw error
        }
    }

    /**
     * Returns after verified replacement. The caller must restart before allowing further edits.
     * @throws DatabaseImportRequiresRestart if post-commit work fails or startup must retry recovery.
     */
    fun importDatabase(context: Context, uri: Uri) = withOperations {
        requireReplacementAvailable(context)
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        target.parentFile!!.mkdirs()
        val stage = File(target.parentFile, "personalhub-import-${UUID.randomUUID()}.db")
        val journal = marker(context)
        var committed = false
        try {
            context.contentResolver.openInputStream(uri).use { input -> FileOutputStream(stage).use { out -> requireNotNull(input).copyTo(out); out.fd.sync() } }
            migrateStagedDatabaseIfSupported(context, stage)
            validate(context, stage)
            DatabaseGate.replace {
                val backup = File(target.parentFile, "$PRE_IMPORT_BACKUP_PREFIX${UUID.randomUUID()}$PRE_IMPORT_BACKUP_SUFFIX")
                var opaquePreimage = false
                try {
                    val preimage = replacementPreimage(context, backup, File(DatabaseRecoveryImage.standaloneRoot(context), UUID.randomUUID().toString()))
                    opaquePreimage = preimage != backup
                    // The backup owns its history, including unsent legacy event payloads.
                    // Only an abandoned edit context is process-local and cannot be resumed.
                    SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { imported ->
                        if (rawTableExists(imported, "main", GitDataTracking.CONTEXT_TABLE)) {
                            imported.execSQL("DELETE FROM `${GitDataTracking.CONTEXT_TABLE}`")
                        }
                    }
                    PersonalHubDatabase.closeInstance()
                    writeImportMarker(context, preimage)
                    DatabaseRecoveryImage.retireSidecars(target)
                    atomicMove(stage, target)
                    PersonalHubDatabase.get(context).openHelper.writableDatabase
                    validate(context, target)
                    check(preferences(context).edit().putLong("exported_generation", -1).remove("error").commit()) {
                        "Could not invalidate the previous export generation"
                    }
                    check(journal.delete())
                    committed = true
                    syncDirectory(context.filesDir)
                    cleanupOrphanedPreImportBackups(context)
                } catch (error: Throwable) {
                    if (committed) throw error
                    try {
                        PersonalHubDatabase.closeInstance()
                        if (journal.exists()) {
                            checkNotNull(validPendingBackup(context, journal)) { "The import rollback backup is unavailable" }
                            recoverInterruptedImport(context)
                        }
                        if (!opaquePreimage) {
                            PersonalHubDatabase.get(context).openHelper.writableDatabase
                            DatabaseGate.resume()
                        }
                    } catch (recoveryError: Throwable) {
                        if (recoveryError !== error) error.addSuppressed(recoveryError)
                        throw DatabaseImportRequiresRestart(error, committed = false)
                    }
                    throw ImportRolledBack(error)
                }
            }
            HubAutoExport.requestAfterSave(context)
        } catch (error: Throwable) {
            if (committed) throw DatabaseImportRequiresRestart(error, committed = true)
            throw error
        } finally {
            try {
                stage.delete()
                sidecars(stage)
            } catch (cleanupError: Exception) {
                Log.w("DatabaseVault", "Could not remove an unused import stage", cleanupError)
            }
        }
    }

    internal fun snapshotProfileCopy(context: Context, file: File) = withOperations {
        file.parentFile?.mkdirs()
        snapshot(context, file)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
            listOf(
                "hub_sync_pending", "hub_sync_known", "sync_queue", "sync_shadow", "sync_meta",
                GitDataTracking.TABLE, GitDataTracking.CONTEXT_TABLE,
            ).forEach { table ->
                if (rawTableExists(copy, "main", table)) copy.execSQL("DELETE FROM `$table`")
            }
        }
        validate(context, file)
    }

    internal fun createEmptyProfileDatabase(context: Context, file: File) = withOperations {
        require(!file.exists()) { "Profile database already exists" }
        file.parentFile?.mkdirs()
        val temporary = PersonalHubDatabase.openStaging(context, file.absolutePath)
        try {
            temporary.openHelper.writableDatabase
        } finally {
            temporary.close()
        }
        validate(context, file)
    }

    /**
     * Saves the current profile and atomically mounts the target profile as personalhub.db.
     * Unlike a normal import, sync identities are never copied across profiles.
     */
    internal fun switchProfileDatabase(
        context: Context,
        currentProfileFile: File,
        targetProfileFile: File,
    ) = withOperations {
                require(targetProfileFile.isFile) { "Profile database is missing" }
                val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
                val stage = File(target.parentFile, "personalhub-profile-${UUID.randomUUID()}.db")
                try {
                    syncCopy(targetProfileFile, stage)
                    migrateStagedDatabaseIfSupported(context, stage)
                    validate(context, stage)
                    DatabaseGate.replace {
                        val backup = File(
                            target.parentFile,
                            "$PRE_IMPORT_BACKUP_PREFIX${UUID.randomUUID()}$PRE_IMPORT_BACKUP_SUFFIX",
                        )
                        var committed = false
                        try {
                            currentProfileFile.parentFile?.mkdirs()
                            transferHooks.beforeProfileSnapshot()
                            snapshot(context, currentProfileFile)
                            invalidateInactiveProfileExport(context, DatabaseProfiles.activeProfileId(context))
                            transferHooks.afterProfileSnapshot()
                            snapshot(context, backup)
                            PersonalHubDatabase.closeInstance()
                            writeImportMarker(context, backup)
                            sidecars(target)
                            transferHooks.beforeProfileDatabaseRename()
                            atomicMove(stage, target)
                            transferHooks.afterProfileDatabaseRename()
                            validate(context, target)
                            transferHooks.beforeActiveProfileUpdate()
                            DatabaseProfiles.markPendingTargetActive(context)
                            transferHooks.afterActiveProfileUpdate()
                            transferHooks.beforeProfileMarkerRetirement()
                            check(marker(context).delete())
                            committed = true
                            transferHooks.afterProfileMarkerRetirement()
                            syncDirectory(context.filesDir)
                            cleanupOrphanedPreImportBackups(context)
                        } catch (error: Throwable) {
                            if (committed) throw ProfileSwitchRequiresRestart(error, committed = true)
                            try {
                                PersonalHubDatabase.closeInstance()
                                if (marker(context).exists()) recoverInterruptedImport(context)
                                DatabaseGate.resume()
                            } catch (recoveryError: Throwable) {
                                if (recoveryError !== error) error.addSuppressed(recoveryError)
                                // Leave the gate and recovery journal to the next process.
                                throw ProfileSwitchRequiresRestart(error, committed = false)
                            }
                            throw ImportRolledBack(error)
                        }
                    }
                } finally {
                    stage.delete()
                    sidecars(stage)
                }
    }

    fun importDatabaseFile(context: Context, file: File) {
        require(file.isFile) { "Database import source is missing" }
        importDatabase(context, Uri.fromFile(file))
    }

    private fun rawTableExists(
        db: SQLiteDatabase,
        schema: String,
        table: String,
    ): Boolean {
        require(schema == "main" || schema == "previous")
        return db.rawQuery(
            "SELECT 1 FROM $schema.sqlite_master WHERE type='table' AND name=? LIMIT 1",
            arrayOf(table),
        ).use { it.moveToFirst() }
    }

    internal interface TransferHooks {
        fun beforeInitialDatabasePublish(stage: File) = Unit
        fun beforeImportMarkerPublish(temp: File, final: File) = Unit
        fun beforeProfileSnapshot() = Unit
        fun afterProfileSnapshot() = Unit
        fun beforeProfileDatabaseRename() = Unit
        fun afterProfileDatabaseRename() = Unit
        fun beforeActiveProfileUpdate() = Unit
        fun afterActiveProfileUpdate() = Unit
        fun beforeProfileMarkerRetirement() = Unit
        fun afterProfileMarkerRetirement() = Unit
    }

    interface ExportFile {
        val identity: String
        val name: String?
        fun delete(): Boolean
    }

    interface ExportPublisher {
        fun create(name: String): ExportFile
        fun open(identity: String): ExportFile?
        fun find(name: String): ExportFile?
        fun list(): List<ExportFile>
        fun rename(source: ExportFile, newName: String): ExportFile
        fun writeFrom(source: File, target: ExportFile)
        fun openRead(source: ExportFile): InputStream

        fun readTo(source: ExportFile, target: File) {
            openRead(source).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
        }
    }

    private class DocumentFileExportPublisher(private val context: Context, private val treeUri: Uri) : ExportPublisher {
        private val resolver = context.contentResolver
        private val rootDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        private val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId)
        private val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocumentId)
        private val metadataColumns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )

        private fun queryDocument(uri: Uri): DocumentExportFile? {
            repeat(2) { attempt ->
                resolver.query(uri, metadataColumns, null, null, null).use { cursor ->
                    if (cursor != null && cursor.moveToFirst()) {
                        val id = cursor.getString(0)
                        val name = if (cursor.isNull(1)) null else cursor.getString(1)
                        return DocumentExportFile(uri, id, name)
                    }
                }
                if (attempt == 0) SystemClock.sleep(50)
            }
            return null
        }

        override fun create(name: String): ExportFile {
            val uri = requireNotNull(
                DocumentsContract.createDocument(resolver, rootUri, "application/octet-stream", name)
            ) { "Provider returned no URI for $name" }
            return requireNotNull(queryDocument(uri)) { "Provider returned an unreadable URI for $name" }
        }

        override fun open(identity: String): ExportFile? {
            val uri = identity.toUri()
            val storedRoot = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            if (uri.authority != treeUri.authority || storedRoot != rootDocumentId) return null
            return queryDocument(uri)
        }

        override fun find(name: String): ExportFile? {
            if (treeUri.authority == "com.android.externalstorage.documents") {
                val directId = "$rootDocumentId/$name"
                val directUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, directId)
                runCatching { queryDocument(directUri) }.getOrNull()?.let { direct ->
                    if (direct.name == name) return direct
                }
            }
            resolver.query(childrenUri, metadataColumns, null, null, null).use { cursor ->
                if (cursor == null) return null
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(1) && cursor.getString(1) == name) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                        return queryDocument(uri)
                    }
                }
            }
            return null
        }

        override fun list(): List<ExportFile> = resolver.query(
            childrenUri, metadataColumns, null, null, null,
        ).use { cursor ->
            if (cursor == null) return emptyList()
            buildList {
                while (cursor.moveToNext()) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                    queryDocument(uri)?.let(::add)
                }
            }
        }

        override fun rename(source: ExportFile, newName: String): ExportFile {
            val file = source as DocumentExportFile
            val renamedUri = requireNotNull(
                DocumentsContract.renameDocument(resolver, file.uri, newName)
            ) { "Provider could not rename ${file.name} to $newName" }
            val renamed = requireNotNull(queryDocument(renamedUri)) {
                "Provider returned an unreadable URI after renaming to $newName"
            }
            require(renamed.name == newName) {
                "Provider renamed ${file.name} to ${renamed.name} instead of $newName"
            }
            return renamed
        }

        override fun writeFrom(source: File, target: ExportFile) {
            val file = target as DocumentExportFile
            resolver.openOutputStream(file.uri, "wt").use { out ->
                source.inputStream().use { it.copyTo(requireNotNull(out)) }
            }
        }
        override fun openRead(source: ExportFile): InputStream {
            val file = source as DocumentExportFile
            return requireNotNull(resolver.openInputStream(file.uri)) { "Provider returned no backup stream" }
        }
        private inner class DocumentExportFile(
            val uri: Uri,
            @Suppress("unused") val documentId: String,
            override val name: String?,
        ) : ExportFile {
            override val identity: String get() = uri.toString()
            override fun delete() = DocumentsContract.deleteDocument(resolver, uri)
        }
    }
}

data class AutoExportStatus(
    val folderConfigured: Boolean,
    val currentGeneration: Long,
    val exportedGeneration: Long,
    val lastSuccessfulExportAt: Long,
    val lastError: String?,
    val stale: Boolean,
)
