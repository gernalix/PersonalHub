package com.gernalix.common.backup

import com.gernalix.common.storage.EpochMillis

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.gernalix.common.storage.ProductSchema
import com.gernalix.common.storage.ProfileStore
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters

enum class RestoreAction { ALL_PROFILES, ACTIVE_DATABASE, INACTIVE_DATABASE, HISTORY }
enum class BackupError { PERMISSION, RECIPIENT, SNAPSHOT, PUBLICATION, RECEIPT, SCHEDULING }
data class BackupStatus(
    val folder: Uri?, val accessible: Boolean, val choice: BackupExportChoice,
    val lastSuccessAtMs: Long?, val copies: Int, val retainedBytes: Long, val cleanupPending: Boolean,
    val error: BackupError?, val monitoring: Boolean, val pending: Boolean,
)

/** Create exactly one per application, including launches initiated by WorkManager. All calls are I/O. */
class BackupEngine(context: Context, schema: ProductSchema) {
    private val app = context.applicationContext
    private val product = app.packageName
    private val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val transfer = Any()
    val profiles = ProfileStore(app, schema, ::request)
    private val cache = File(app.cacheDir, "local-transfers")
    private val folder get() = preferences.getString("tree", null)?.let(Uri::parse)

    companion object {
        private const val PREFS = "local_transfer"
        private const val WORK = "verified-copy"
        private const val RECOVERY = "recheck-copies"
        private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private const val INPUT_LIMIT = ArchiveCodec.MAX_BYTES + 64 * 1024 * 1024
        internal fun recentReceipt(context: Context): String? {
            val prefs = context.getSharedPreferences(PREFS, 0)
            val tree = prefs.getString("tree", null) ?: return null
            if (prefs.getString("last_tree", null) != tree || prefs.contains("failure")) return null
            val age = EpochMillis.now() - prefs.getLong("committed_at_ms", 0)
            return if (age in 0 until BackupRetentionPolicy.DAY_MS) prefs.getString("last_name", null) else null
        }
    }

    private fun access(uri: Uri): Boolean = app.contentResolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission && it.isWritePermission
    }

    private fun fingerprint(choice: BackupExportChoice, revision: String) = choice.revision.toString() + "/" + revision
    private fun pending(tree: String, choice: BackupExportChoice) =
        preferences.getString("last_tree", null) != tree ||
            preferences.getString("fingerprint", null) != fingerprint(choice, profiles.revision())

    fun status(): BackupStatus {
        val tree = folder
        val choice = BackupExportSettings.capture(app)
        val versions = tree?.let { BackupVersionInventory.load(app, it.toString()) }.orEmpty()
        val accessible = tree != null && access(tree)
        val error = when {
            tree != null && !accessible -> BackupError.PERMISSION
            tree != null && choice.mode == BackupProtectionMode.ENCRYPTED && choice.recipient == null -> BackupError.RECIPIENT
            else -> preferences.getString("failure", null)?.let { BackupError.valueOf(it) }
                ?.takeUnless { it == BackupError.RECIPIENT && choice.mode == BackupProtectionMode.PLAINTEXT }
        }
        return BackupStatus(tree, accessible, choice, versions.lastOrNull()?.createdAtMs, versions.size,
            versions.sumOf { it.bytes }, tree != null && BackupVersionInventory.warning(app, tree.toString()),
            error, BackupMonitoring.configured(app), tree != null && pending(tree.toString(), choice))
    }

    fun configureFolder(uri: Uri?) {
        synchronized(transfer) {
            val old = folder
            if (uri != null) {
                require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
                app.contentResolver.takePersistableUriPermission(uri, ACCESS)
                check(access(uri))
            }
            check(preferences.edit().putString("tree", uri?.toString()).remove("failure")
                .remove("fingerprint").commit())
            if (uri == null) BackupMonitoring.configure(app, "")
            if (old != null && old != uri) runCatching { app.contentResolver.releasePersistableUriPermission(old, ACCESS) }
        }
        schedule()
    }

    fun encryption(enabled: Boolean) {
        BackupExportSettings.setEncryptionEnabled(app, enabled)
        request()
    }
    fun recipient(publicKey: String) {
        BackupExportSettings.setRecipient(app, publicKey)
        request()
    }
    fun monitoring(url: String) {
        BackupMonitoring.configure(app, url)
        request()
    }

    /** Called once on application startup, before any worker or screen can begin a transfer. */
    fun start() {
        synchronized(transfer) {
            listOf(cache, File(app.cacheDir, "backup-protection")).forEach { directory ->
                if (directory.exists()) check(directory.deleteRecursively())
            }
        }
        schedule()
    }

    private fun schedule() {
        runCatching {
            val work = WorkManager.getInstance(app)
            if (folder == null) {
                work.cancelUniqueWork(WORK)
                work.cancelUniqueWork(RECOVERY)
            } else {
                work.enqueueUniquePeriodicWork(RECOVERY, ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<AutoBackupWorker>(15, TimeUnit.MINUTES).build())
                request()
            }
        }.onFailure { failed(BackupError.SCHEDULING) }
    }

    private fun request() {
        if (folder == null) return
        val choice = BackupExportSettings.capture(app)
        if (choice.mode == BackupProtectionMode.ENCRYPTED && choice.recipient == null) return
        try {
            WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<AutoBackupWorker>().setInitialDelay(1200, TimeUnit.MILLISECONDS).build())
        } catch (_: Exception) { failed(BackupError.SCHEDULING) }
    }

    private fun failed(problem: BackupError) {
        preferences.edit().putString("failure", problem.name).commit()
    }

    private inline fun <T> staged(block: (File) -> T): T {
        val directory = File(cache, UUID.randomUUID().toString())
        check(directory.mkdirs())
        try { return block(directory) }
        finally { directory.deleteRecursively() }
    }

    /** The policy is captured before waiting for a running transfer. No plaintext fallback. */
    fun exportNow(): Boolean {
        val choice = BackupExportSettings.capture(app)
        val verified = synchronized(transfer) { export(choice) }
        if (verified && BackupMonitoring.configured(app)) request()
        return verified
    }

    internal fun automatic(stopped: () -> Boolean): Boolean {
        val result = synchronized(transfer) {
            val tree = folder?.toString() ?: return true
            val choice = BackupExportSettings.capture(app)
            if (choice.mode == BackupProtectionMode.ENCRYPTED && choice.recipient == null) return true
            val last = BackupVersionInventory.load(app, tree).lastOrNull()
            val now = EpochMillis.now()
            if (stopped()) return false
            if (!pending(tree, choice) && !BackupMonitoring.due(app, last?.createdAtMs ?: 0L, now)) return@synchronized true
            if (last != null && now - last.createdAtMs in 0 until BackupRetentionPolicy.automaticInterval(last.bytes))
                return@synchronized true
            export(choice)
        }
        if (result && !stopped()) BackupMonitoring.deliver(app, stopped)
        return result
    }

    private fun export(choice: BackupExportChoice): Boolean {
        var failure = BackupError.PERMISSION
        return try {
            val uri = requireNotNull(folder)
            check(access(uri))
            val tree = uri.toString()
            if (choice.mode == BackupProtectionMode.ENCRYPTED) {
                failure = BackupError.RECIPIENT
                require(BackupFileProtection.validateRecipient(choice.recipient.orEmpty()))
            }
            failure = BackupError.SNAPSHOT
            val previous = BackupVersionInventory.load(app, tree)
            check(previous.size < BackupVersionInventory.MAX_RECORDS)
            val publisher = DocumentFileExportPublisher(app, uri)
            staged { directory ->
                val snapshot = profiles.capture(directory)
                val zip = File(directory, "content.zip")
                ArchiveCodec.encode(product, snapshot, zip)
                val stage = if (choice.mode == BackupProtectionMode.PLAINTEXT) ProtectedBackupStage(zip, choice.mode)
                    else zip.inputStream().use { BackupFileProtection.prepare(app, it, choice.mode, choice.recipient) }
                failure = BackupError.PUBLICATION
                val result = stage.use { VersionedBackupPublisher.publish(product, publisher, it) }
                failure = BackupError.RECEIPT
                val saved = previous + BackupVersion(result.name, result.identity, result.createdAtMs, result.bytes,
                    result.sha256, BackupVersionInventory.recoveryGroup(choice))
                val edit = preferences.edit().putString("last_tree", tree).putString("last_name", result.name)
                    .putLong("committed_at_ms", EpochMillis.now()).remove("failure")
                    .putString("fingerprint", fingerprint(choice, snapshot.revision))
                check(BackupVersionInventory.store(edit, tree, saved, pending = true).commit())
                BackupVersionInventory.prune(app, tree, publisher, saved, EpochMillis.now())
                true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed(failure); false }
    }

    /** Restore is always explicit. Inputs are first detached into private storage. */
    fun restore(
        uri: Uri, action: RestoreAction, expectedActive: String, key: String?,
        expectedRevision: String = profiles.revision(),
    ) {
        require(uri.scheme == "content")
        synchronized(transfer) {
            staged { directory ->
                val selected = File(directory, "selected")
                requireNotNull(app.contentResolver.openInputStream(uri)).use { source ->
                    selected.outputStream().use { output -> require(ArchiveCodec.copyLimited(source, output, INPUT_LIMIT) > 0) }
                }
                fun install(file: File) {
                    if (action == RestoreAction.INACTIVE_DATABASE || action == RestoreAction.ACTIVE_DATABASE) {
                        profiles.importProfile(file, action == RestoreAction.ACTIVE_DATABASE, expectedActive, expectedRevision)
                        return
                    }
                    val decoded = ArchiveCodec.decode(product, file, directory)
                    decoded.profiles.forEach { (id, database) -> require(profiles.inspectDetached(database).id == id) }
                    if (action == RestoreAction.HISTORY) {
                        profiles.mergeHistory(decoded.profiles.getValue(expectedActive), expectedActive, expectedRevision)
                    } else profiles.replaceAll(decoded.active, decoded.profiles.values.toList(), expectedActive, expectedRevision)
                }
                if (key.isNullOrBlank()) install(selected)
                else selected.inputStream().use { source ->
                    BackupFileProtection.decrypt(app, source, key, INPUT_LIMIT).use { install(it.file) }
                }
            }
        }
    }

    /** Explicit single-profile export for SQLite tools. The user must confirm the plaintext format. */
    fun exportDatabase(target: Uri, expectedActive: String) {
        require(target.scheme == "content")
        synchronized(transfer) {
            staged { directory ->
                val snapshot = profiles.capture(directory)
                require(snapshot.active == expectedActive)
                val file = snapshot.files.single { it.nameWithoutExtension == expectedActive }
                val required = file.inputStream().use { requireNotNull(backupSha256(it, file.length())) }
                requireNotNull(app.contentResolver.openOutputStream(target, "wt")).use { out ->
                    file.inputStream().use { check(it.copyTo(out) == file.length()) }
                }
                requireNotNull(app.contentResolver.openInputStream(target)).use {
                    check(required.contentEquals(backupSha256(it, file.length())))
                }
            }
        }
    }
}

interface BackupOwner { val backups: BackupEngine }

class AutoBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        val engine = (applicationContext as BackupOwner).backups
        if (engine.automatic { isStopped }) Result.success() else Result.retry()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { Result.retry() }
}
