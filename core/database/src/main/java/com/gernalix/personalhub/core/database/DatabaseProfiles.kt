package com.gernalix.personalhub.core.database

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.gernalix.personalhub.core.database.capsules.backup.BackupPrivateStaging
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Locale
import java.util.UUID

data class DatabaseProfile(val id: String, val name: String)

enum class DatabaseProfileInitMode {
    EMPTY,
    CLONE_CURRENT,
}

/**
 * Device-local registry for complete PersonalHub database profiles.
 *
 * Exactly one profile is active at a time and is mounted as the canonical personalhub.db.
 * Inactive profiles are verified detached snapshots; switching swaps the whole database so
 * every feature changes universe atomically.
 */
// Profile handoffs require the checked Boolean result of synchronous durable commits.
@SuppressLint("UseKtx")
object DatabaseProfiles {
    const val DEFAULT_PROFILE_ID = "personal"
    const val MAX_NEW_NAME_LENGTH = 250
    private const val PREFS = "personalhub_profiles"
    private const val KEY_ACTIVE = "active_profile"
    private const val KEY_PROFILES = "profiles_json"
    private const val KEY_PENDING_FROM = "pending_switch_from"
    private const val KEY_PENDING_TO = "pending_switch_to"
    private const val KEY_PENDING_DELETIONS = "pending_deletions"
    private const val PROFILE_DIR = "database-profiles"
    private val nameWhitespace = Regex("\\s+")

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun ensureInitialized(context: Context) {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_PROFILES)) {
            val array = JSONArray().put(
                JSONObject()
                    .put("id", DEFAULT_PROFILE_ID)
                    .put("name", "Personal"),
            )
            check(
                prefs.edit()
                    .putString(KEY_PROFILES, array.toString())
                    .putString(KEY_ACTIVE, DEFAULT_PROFILE_ID)
                    .commit(),
            )
        }
    }

    @Synchronized
    fun list(context: Context): List<DatabaseProfile> {
        ensureInitialized(context)
        val raw = prefs(context).getString(KEY_PROFILES, "[]").orEmpty()
        val array = JSONArray(raw)
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.getJSONObject(index)
                add(DatabaseProfile(value.getString("id"), value.getString("name")))
            }
        }
    }

    @Synchronized
    fun activeProfileId(context: Context): String {
        ensureInitialized(context)
        val known = list(context).mapTo(linkedSetOf()) { it.id }
        val configured = prefs(context).getString(KEY_ACTIVE, DEFAULT_PROFILE_ID)
        return configured?.takeIf(known::contains) ?: DEFAULT_PROFILE_ID
    }

    fun active(context: Context): DatabaseProfile =
        list(context).first { it.id == activeProfileId(context) }

    /** Publish a short, non-database side effect before the active profile can change. */
    @Synchronized
    fun runIfActiveProfile(context: Context, profileId: String, action: () -> Unit) {
        if (activeProfileId(context) == profileId) action()
    }

    internal fun preferenceSuffix(context: Context): String =
        activeProfileId(context).let { if (it == DEFAULT_PROFILE_ID) "" else "_$it" }

    internal fun exportStem(context: Context): String =
        exportFileName(activeProfileId(context)).removeSuffix(".db")

    internal fun exportFileName(id: String) =
        if (id == DEFAULT_PROFILE_ID) "personalhub.db" else "personalhub-$id.db"

    private fun normalizeName(requestedName: String) = requestedName.trim().replace(nameWhitespace, " ")

    fun isNameTooLong(requestedName: String): Boolean = normalizeName(requestedName).length > MAX_NEW_NAME_LENGTH

    private fun newName(requestedName: String): String = normalizeName(requestedName).also { name ->
        require(name.isNotBlank()) { "Profile name is required" }
        require(name.length <= MAX_NEW_NAME_LENGTH) { "Profile name exceeds $MAX_NEW_NAME_LENGTH characters" }
    }

    internal fun requireRestorable(context: Context, profile: DatabaseProfile) {
        DatabaseBackupBundle.profilePath(profile.id)
        require(profile.name.isNotBlank()) { "Invalid profile name" }
        val current = list(context)
        require(current.none { it.id == profile.id || it.name.equals(profile.name, ignoreCase = true) }) {
            "Profile already exists"
        }
    }

    internal fun registerRestored(context: Context, profile: DatabaseProfile) {
        requireRestorable(context, profile)
        persistProfiles(context, list(context) + profile)
    }

    internal fun databaseFile(context: Context, profileId: String): File =
        File(File(context.filesDir, PROFILE_DIR), "$profileId/${PersonalHubDatabase.DB_NAME}")

    /** Move a retired profile's whole directory under the vault operation lock. */
    internal fun preserveDetachedStorage(context: Context, profileId: String, preserved: File) {
        DatabaseBackupBundle.profilePath(profileId)
        val storage = File(context.filesDir.canonicalFile, PROFILE_DIR)
        val source = File(storage, profileId)
        require(source.canonicalFile == source && preserved.canonicalFile == preserved) { "Invalid profile storage path" }
        val sourceExists = Files.exists(source.toPath(), NOFOLLOW_LINKS)
        val preservedExists = Files.exists(preserved.toPath(), NOFOLLOW_LINKS)
        if (!sourceExists && !preservedExists) return
        val parent = requireNotNull(preserved.parentFile)
        if (sourceExists) {
            check(!preservedExists && source.isDirectory) { "Conflicting detached profile storage" }
            check(parent.isDirectory || parent.mkdir()) { "Cannot create profile recovery directory" }
            DatabaseVault.syncDirectory(requireNotNull(parent.parentFile))
            Files.move(source.toPath(), preserved.toPath(), ATOMIC_MOVE)
        }
        // Recovery may resume after the move but before its directory updates were synced.
        check(preserved.isDirectory) { "Preserved profile storage is missing" }
        DatabaseVault.syncDirectory(parent)
        DatabaseVault.syncDirectory(storage)
    }

    fun create(
        context: Context,
        requestedName: String,
        initMode: DatabaseProfileInitMode,
    ): DatabaseProfile = DatabaseVault.withOperations {
        DatabaseVault.requireReplacementAvailable(context)
        val name = newName(requestedName)
        require(
            list(context).none { it.name.equals(name, ignoreCase = true) },
        ) { "A profile with this name already exists" }

        val id = UUID.randomUUID().toString().lowercase(Locale.US)
        val file = databaseFile(context, id)
        try {
            when (initMode) {
                DatabaseProfileInitMode.EMPTY ->
                    DatabaseVault.createEmptyProfileDatabase(context, file)
                DatabaseProfileInitMode.CLONE_CURRENT ->
                    DatabaseVault.snapshotProfileCopy(context, file)
            }
            val updated = list(context) + DatabaseProfile(id, name)
            persistProfiles(context, updated)
            runCatching { HubAutoExport.request(context) }
            updated.last()
        } catch (error: Throwable) {
            file.parentFile?.deleteRecursively()
            throw error
        }
    }

    fun rename(context: Context, profileId: String, requestedName: String) = DatabaseVault.withOperations {
        DatabaseVault.requireReplacementAvailable(context)
        val name = newName(requestedName)
        val current = list(context)
        require(current.any { it.id == profileId }) { "Unknown profile" }
        require(
            current.none { it.id != profileId && it.name.equals(name, ignoreCase = true) },
        ) { "A profile with this name already exists" }
        if (profileId == activeProfileId(context)) {
            check(DatabaseVault.preferences(context).edit().putLong("exported_generation", -1).commit())
        }
        persistProfiles(
            context,
            current.map { if (it.id == profileId) it.copy(name = name) else it },
        )
        runCatching { HubAutoExport.request(context) }
        Unit
    }

    fun delete(context: Context, profileId: String) = DatabaseVault.withOperations {
        DatabaseVault.requireReplacementAvailable(context)
        require(profileId != activeProfileId(context)) { "The active profile cannot be deleted" }
        val current = list(context)
        require(current.size > 1) { "At least one profile is required" }
        require(current.any { it.id == profileId }) { "Unknown profile" }
        DatabaseBackupBundle.profilePath(profileId)
        recordDeletion(context, current.filterNot { it.id == profileId }, profileId)
        retryPendingDeletion(context, profileId)
        HubAutoExport.requestAfterSave(context)
    }

    fun hasPendingDeletions(context: Context): Boolean = pendingDeletions(context).isNotEmpty()

    private fun pendingDeletions(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PENDING_DELETIONS, emptySet()).orEmpty().toSet()

    @Synchronized
    private fun recordDeletion(context: Context, remaining: List<DatabaseProfile>, profileId: String) {
        val preferences = prefs(context)
        val previousRegistry = preferences.getString(KEY_PROFILES, null)
        val pending = pendingDeletions(context)
        try {
            check(preferences.edit().putString(KEY_PROFILES, profilesJson(remaining))
                .putStringSet(KEY_PENDING_DELETIONS, pending + profileId).commit()) { "Cannot save profile deletion" }
        } catch (error: Exception) {
            // SharedPreferences may have updated memory even when the disk write failed.
            try {
                check(preferences.edit().putString(KEY_PROFILES, previousRegistry)
                    .putStringSet(KEY_PENDING_DELETIONS, pending).commit()) { "Cannot restore the previous profile registry" }
            } catch (rollback: Exception) {
                if (rollback !== error) error.addSuppressed(rollback)
            }
            throw error
        }
    }

    /** Under the vault operation lock, before the slot can be reused by an import. */
    internal fun finishPendingDeletion(context: Context, profileId: String) {
        val pending = pendingDeletions(context)
        if (profileId !in pending) return
        DatabaseBackupBundle.profilePath(profileId)
        // A registered profile may have been restored by an older app that did not honor this marker.
        if (list(context).none { it.id == profileId }) {
            val storage = File(context.filesDir.canonicalFile, PROFILE_DIR)
            require(storage.canonicalFile == storage) { "Invalid profile storage path" }
            val directory = File(storage, profileId).toPath()
            if (!Files.notExists(directory, NOFOLLOW_LINKS)) {
                check(BackupPrivateStaging.removeTree(directory)) { "Cannot remove detached profile files" }
            }
            if (storage.isDirectory) DatabaseVault.syncDirectory(storage)
        }
        check(prefs(context).edit().putStringSet(KEY_PENDING_DELETIONS, pending - profileId).commit()) {
            "Cannot retire the profile deletion marker"
        }
    }

    /** Called at main-process startup after recovery of any database replacement. */
    fun recoverPendingDeletions(context: Context) = DatabaseVault.withOperations {
        if (DatabaseVault.hasReplacementBarrier(context)) return@withOperations
        pendingDeletions(context).forEach { retryPendingDeletion(context, it) }
    }

    private fun retryPendingDeletion(context: Context, profileId: String) {
        try {
            finishPendingDeletion(context, profileId)
        } catch (error: Exception) {
            Log.w("DatabaseProfiles", "Profile file removal is pending: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Returns true when a process restart is required.
     *
     * The database gate intentionally stays frozen after a successful swap so stale ViewModels
     * cannot write the previous profile back into the newly mounted database.
     *
     * @throws ProfileSwitchRequiresRestart if post-commit cleanup fails or startup must retry recovery.
     */
    fun switch(context: Context, targetProfileId: String): Boolean = DatabaseVault.withOperations {
        switchLocked(context, targetProfileId)
    }

    private fun switchLocked(context: Context, targetProfileId: String): Boolean {
        val currentId = activeProfileId(context)
        if (currentId == targetProfileId) return false
        DatabaseVault.requireReplacementAvailable(context)
        val target = list(context).firstOrNull { it.id == targetProfileId }
            ?: error("Unknown profile")
        val targetFile = databaseFile(context, target.id)
        require(targetFile.isFile) { "Profile database is missing" }
        check(
            prefs(context).edit()
                .putString(KEY_PENDING_FROM, currentId)
                .putString(KEY_PENDING_TO, target.id)
                .commit(),
        )
        try {
            DatabaseVault.switchProfileDatabase(
                context = context,
                currentProfileFile = databaseFile(context, currentId),
                targetProfileFile = targetFile,
            )
            clearPendingSwitch(context)
            return true
        } catch (error: ProfileSwitchRequiresRestart) {
            // Startup can finish retiring an orphaned intent or retry a journaled rollback.
            throw error
        } catch (error: Throwable) {
            // The mounted profile already changed if only post-commit cleanup failed.
            if (activeProfileId(context) == target.id) {
                throw ProfileSwitchRequiresRestart(error, committed = true)
            }
            try {
                rollbackPendingSwitch(context)
            } catch (cleanupError: Throwable) {
                if (cleanupError !== error) error.addSuppressed(cleanupError)
            }
            throw error
        }
    }

    /**
     * Called only after the target DB is mounted and validated, while the import marker still
     * exists. If the process dies before that marker is retired, startup recovery restores the
     * previous DB and rollbackPendingSwitch() restores the previous active profile id as well.
     */
    @Synchronized
    internal fun markPendingTargetActive(context: Context) {
        val target = prefs(context).getString(KEY_PENDING_TO, null) ?: return
        check(prefs(context).edit().putString(KEY_ACTIVE, target).commit())
    }

    @Synchronized
    internal fun rollbackPendingSwitch(context: Context) {
        val prefs = prefs(context)
        val from = prefs.getString(KEY_PENDING_FROM, null)
        val edit = prefs.edit()
        if (!from.isNullOrBlank()) edit.putString(KEY_ACTIVE, from)
        check(edit.remove(KEY_PENDING_FROM).remove(KEY_PENDING_TO).commit())
    }

    @Synchronized
    internal fun hasPendingSwitch(context: Context): Boolean =
        prefs(context).let { it.contains(KEY_PENDING_FROM) || it.contains(KEY_PENDING_TO) }

    @Synchronized
    internal fun clearPendingSwitch(context: Context) {
        check(
            prefs(context).edit()
                .remove(KEY_PENDING_FROM)
                .remove(KEY_PENDING_TO)
                .commit(),
        )
    }

    @Synchronized
    internal fun validateBundleRegistry(profiles: List<DatabaseProfile>, active: String) {
        require(profiles.isNotEmpty() && profiles.any { it.id == active })
        require(profiles.map { it.id }.distinct().size == profiles.size)
        require(profiles.map { it.name.lowercase(Locale.ROOT) }.distinct().size == profiles.size)
        profiles.forEach {
            DatabaseBackupBundle.profilePath(it.id)
            // The same validation also protects rollback of registries saved by earlier versions.
            require(it.name.isNotBlank())
        }
    }

    @Synchronized
    internal fun replaceFromBundle(context: Context, profiles: List<DatabaseProfile>, active: String) {
        validateBundleRegistry(profiles, active)
        check(prefs(context).edit().putString(KEY_PROFILES, profilesJson(profiles)).putString(KEY_ACTIVE, active)
            .remove(KEY_PENDING_FROM).remove(KEY_PENDING_TO).commit())
    }

    @Synchronized
    private fun persistProfiles(context: Context, profiles: List<DatabaseProfile>) {
        check(prefs(context).edit().putString(KEY_PROFILES, profilesJson(profiles)).commit())
    }

    private fun profilesJson(profiles: List<DatabaseProfile>): String {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject().put("id", profile.id).put("name", profile.name))
        }
        return array.toString()
    }
}
