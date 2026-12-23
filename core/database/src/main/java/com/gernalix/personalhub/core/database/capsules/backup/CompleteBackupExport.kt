package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

enum class BackupFailure {
    SCHEDULING, STARTUP, RESTART_REQUIRED, RECOVERY_KEY, PREPARATION, DESTINATION, PUBLICATION, RECEIPT;

    companion object {
        fun fromStored(value: String): BackupFailure = entries.firstOrNull { it.name == value } ?: PUBLICATION
    }
}

data class CompleteBackupStatus(val lastSuccessfulAt: Long, val lastName: String?, val error: String?,
    val savedCopies: Int?, val savedBytes: Long?, val retentionWarning: Boolean)

/** Complete profile/archive/file backup, using the existing vault, SAF owner and scheduler. */
object CompleteBackupExport {
    const val AUTO_INTERVAL_MS = 15 * 60 * 1000L
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("personalhub_transfer", 0)
    fun lastExport(context: Context): Long {
        val folder = DatabaseVault.folder(context) ?: return 0
        val prefs = preferences(context)
        return if (prefs.getString("bundle_export_folder", null) == folder) prefs.getLong("bundle_exported_at", 0)
        else runCatching { BackupVersionInventory.load(context, folder).lastOrNull()?.createdAtMs ?: 0 }.getOrDefault(0)
    }
    fun error(context: Context): String? {
        val folder = DatabaseVault.folder(context) ?: return null
        val prefs = preferences(context)
        return if (prefs.getString("bundle_error_folder", null) == folder) prefs.getString("bundle_export_error", null) else null
    }
    fun recordFailure(context: Context, failure: BackupFailure = BackupFailure.PUBLICATION, error: Exception? = null) {
        Log.w("HubAutoExport", "Backup failed at $failure${error?.let { ": ${it.javaClass.simpleName}" }.orEmpty()}")
        check(preferences(context).edit().putString("bundle_error_folder", DatabaseVault.folder(context))
            .putString("bundle_export_error", failure.name).commit())
    }

    internal fun monitorReceipt(context: Context): String? {
        val folder = DatabaseVault.folder(context) ?: return null
        val prefs = preferences(context)
        if (prefs.getString("bundle_export_folder", null) != folder || error(context) != null) return null
        val age = System.currentTimeMillis() - prefs.getLong("bundle_exported_at", 0)
        return if (age in 0 until BackupRetentionPolicy.DAY_MS) prefs.getString("bundle_export_name", null) else null
    }

    internal fun automaticBackupNeeded(context: Context): Boolean = DatabaseVault.folder(context) != null &&
        (dirty(context) || BackupMonitoring.due(context, lastExport(context)))

    internal fun exportAutomatically(context: Context): Boolean = DatabaseVault.withOperations {
        if (!automaticBackupNeeded(context)) return@withOperations true
        if (nextAutoDelay(context) > 0) return@withOperations true
        export(context)
    }
    fun status(context: Context): CompleteBackupStatus {
        val folder = DatabaseVault.folder(context)
        val records = folder?.let { runCatching { BackupVersionInventory.load(context, it) }.getOrNull() }
        val last = lastExport(context)
        val name = if (preferences(context).getString("bundle_export_folder", null) == folder)
            preferences(context).getString("bundle_export_name", null) else records?.lastOrNull()?.name
        return CompleteBackupStatus(last, if (last > 0) name else null,
            error(context), records?.size, records?.sumOf { it.bytes },
            folder != null && (records == null || BackupVersionInventory.warning(context, folder)))
    }

    private fun fingerprint(context: Context, settingsRevision: Long): String {
        val active = DatabaseProfiles.activeProfileId(context)
        val state = JSONObject().put("contract", 2).put("folder", DatabaseVault.folder(context)).put("active", active)
            .put("policy", settingsRevision).put("generation", DatabaseVault.currentGeneration(context))
            .put("profiles", JSONArray().also { profiles -> DatabaseProfiles.list(context).forEach { profile ->
                val entry = JSONObject().put("id", profile.id).put("name", profile.name)
                if (profile.id != active) {
                    val file = DatabaseProfiles.databaseFile(context, profile.id)
                    check(file.isFile) { "Inactive profile is missing" }
                    entry.put("bytes", file.length()).put("modified", file.lastModified())
                }
                profiles.put(entry)
            } })
        HubAutoExport.auxiliary()?.let { state.put("archive", it.fileName).put("revision", it.revision(context)) }
        // Pending launcher remaps are installation-local inputs acquired into detached copies.
        state.put("widgets", JSONObject(context.getSharedPreferences("widget_installation_identity", 0).all
            .filterKeys { it == "id" || it.startsWith("changes.") }.toSortedMap()))
        return MessageDigest.getInstance("SHA-256").digest(state.toString().toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun dirty(context: Context): Boolean = DatabaseVault.folder(context) != null &&
        !DatabaseVault.hasReplacementBarrier(context) &&
        fingerprint(context, BackupExportSettings.capture(context).revision) != preferences(context).getString("bundle_export_fingerprint", null)

    fun nextAutoDelay(context: Context): Long {
        val previous = lastExport(context)
        val now = System.currentTimeMillis()
        if (previous <= 0 || previous > now) return 0 // Clock correction must not suspend backups indefinitely.
        val folder = DatabaseVault.folder(context)
        val bytes = if (preferences(context).getString("bundle_export_folder", null) == folder)
            preferences(context).getLong("bundle_export_bytes", 0)
        else folder?.let { runCatching { BackupVersionInventory.load(context, it).lastOrNull()?.bytes }.getOrNull() } ?: 0
        val interval = BackupRetentionPolicy.automaticInterval(bytes)
        return (interval - (now - previous)).coerceAtLeast(0)
    }

    /** The immutable choice is captured before waiting for the vault; toggles never wait on an export. */
    fun export(context: Context, choice: BackupExportChoice = BackupExportSettings.capture(context)): Boolean =
        DatabaseVault.withOperations {
            if (DatabaseVault.hasReplacementBarrier(context)) return@withOperations false
            val folder = DatabaseVault.folder(context) ?: return@withOperations false
            var failure = BackupFailure.PREPARATION
            try {
                require(choice.revision >= 0)
                val prior = BackupVersionInventory.load(context, folder)
                check(prior.size < BackupVersionInventory.MAX_RECORDS) { "Backup inventory is full" }
                if (choice.mode == BackupProtectionMode.ENCRYPTED) {
                    if (!BackupFileProtection.validateRecipient(choice.recipient.orEmpty())) {
                        recordFailure(context, BackupFailure.RECOVERY_KEY)
                        return@withOperations false
                    }
                }
                val before = fingerprint(context, choice.revision)
                val generation = DatabaseVault.currentGeneration(context)
                failure = BackupFailure.DESTINATION
                val publisher = DatabaseVault.completeBackupPublisher(context, Uri.parse(folder))
                failure = BackupFailure.PREPARATION
                val zip = DatabaseVault.prepareDatabaseBundle(context)
                failure = BackupFailure.PUBLICATION
                val published = when (choice.mode) {
                    BackupProtectionMode.PLAINTEXT -> ProtectedBackupStage(zip, choice.mode).use { stage ->
                        VersionedBackupPublisher.publish(publisher, stage)
                    }
                    BackupProtectionMode.ENCRYPTED -> try {
                        failure = BackupFailure.PREPARATION
                        val stage = zip.inputStream().use { input ->
                            BackupFileProtection.prepare(context, input, choice.mode, choice.recipient)
                        }
                        failure = BackupFailure.PUBLICATION
                        stage.use { VersionedBackupPublisher.publish(publisher, it) }
                    } finally { zip.delete() }
                }
                failure = BackupFailure.RECEIPT
                val now = System.currentTimeMillis()
                val versions = prior + BackupVersion(published.name, published.identity, published.createdAtMs,
                    published.bytes, published.sha256, BackupVersionInventory.recoveryGroup(choice))
                // A mutation or toggle during this attempt remains dirty: acknowledge only captured inputs.
                check(DatabaseVault.preferences(context).edit().putLong("exported_generation", generation)
                    .putLong("exported_at", now).remove("error").commit())
                val receipt = preferences(context).edit().putString("bundle_export_fingerprint", before)
                    .putString("bundle_export_document", published.identity).putString("bundle_export_name", published.name)
                    .putString("bundle_export_folder", folder).putLong("bundle_export_bytes", published.bytes)
                    .remove("bundle_export_error").remove("bundle_error_folder").putLong("bundle_exported_at", now)
                check(BackupVersionInventory.store(receipt, folder, versions, pending = true).commit())
                BackupVersionInventory.prune(context, folder, publisher, versions, now)
                true
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                recordFailure(context, if (error is SecurityException && failure == BackupFailure.PUBLICATION) BackupFailure.DESTINATION else failure, error)
                false
            }
        }
}
