package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import com.gernalix.personalhub.core.database.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class BundleRestoreRequiresRestart(cause: Throwable) : IllegalStateException("Restore committed; app restart required", cause)

/** Synchronous coordinator. Successful replacement keeps the writer gate frozen until restart. */
object BundleRestoreCoordinator {
    private fun root(context: Context) = File(context.applicationContext.noBackupFilesDir, "bundle-restore").canonicalFile
    private fun pending(context: Context) = File(root(context), "pending.json")
    fun hasPending(context: Context): Boolean = pending(context).exists()

    /** Preserves a recoverable preimage of the previous complete profile registry/archive. */
    fun restore(context: Context, bundle: VerifiedDatabaseBundle, archive: AuxiliaryDatabaseRestore) =
        restore(context, bundle, archive) { }

    internal fun restore(context: Context, bundle: VerifiedDatabaseBundle, archive: AuxiliaryDatabaseRestore,
        checkpoint: (String) -> Unit) = DatabaseVault.withOperations {
            DatabaseVault.requireReplacementAvailable(context)
            require(bundle.metadata.archives.map { it.name } == listOf(archive.fileName)) { "Required archive is missing or unsupported" }
            val archiveFile = requireNotNull(bundle.members[DatabaseBackupBundle.archivePath(archive.fileName)])
            DatabaseProfiles.validateBundleRegistry(bundle.metadata.profiles.map { DatabaseProfile(it.id, it.name) }, bundle.metadata.activeProfileId)
            archive.validateRestore(context, archiveFile)
            PortableFileRestore.prepare(context, bundle).use { prepared ->
                bundle.metadata.profiles.forEach { DatabaseProfiles.finishPendingDeletion(context, it.id) }
                val parent = root(context)
                check(parent.isDirectory || parent.mkdirs())
                val operation = File(parent, UUID.randomUUID().toString()).also { check(it.mkdir()) }
                var journalWritten = false
                var handledInsideOwner = false
                var rawMain = false
                fun failure(error: Exception): Nothing {
                    if (journalWritten || hasPending(context)) {
                        prepared.transferFilesToRecoveryJournal()
                        // Recovery retains committed data if the durable commit marker already exists.
                        val committed = runCatching { JSONObject(pending(context).readText()).getString("phase") == "committed" }.getOrDefault(false) ||
                            File(operation, "receipt-committed.json").isFile
                        try {
                            recover(context, archive, resumeCommitted = false)
                        } catch (recoveryError: Exception) {
                            if (recoveryError !== error) error.addSuppressed(recoveryError)
                            throw DatabaseImportRequiresRestart(error, committed = false)
                        }
                        if (committed) throw BundleRestoreRequiresRestart(error)
                        if (rawMain) throw ImportRolledBack(error)
                    } else {
                        operation.deleteRecursively()
                        DatabaseGate.resume()
                    }
                    throw error
                }
                try {
                    DatabaseGate.replace {
                        archive.withRestoreLock(context) {
                          try {
                            val old = DatabaseProfiles.list(context)
                            val oldActive = DatabaseProfiles.activeProfileId(context)
                            DatabaseProfiles.validateBundleRegistry(old, oldActive)
                            val ids = (old.filter { it.id != oldActive }.map { it.id } +
                                bundle.metadata.profiles.filter { it.id != bundle.metadata.activeProfileId }.map { it.id }).distinct()
                            val entries = JSONArray()
                            val main = File(operation, "before-main.db")
                            val mainPreimage = DatabaseVault.replacementPreimage(context, main, File(operation, "before-main-files"))
                            rawMain = mainPreimage != main
                            entries.put(describe("main", mainPreimage, true))
                            ids.forEach { id ->
                                DatabaseBackupBundle.profilePath(id)
                                val source = target(context, id)
                                require(sidecars(source).none { it.length() > 0 }) { "Inactive profile has pending SQLite data" }
                                val before = File(operation, "before-$id.db")
                                if (source.exists()) {
                                    copy(source, before)
                                    DatabaseVault.validate(context, before)
                                }
                                entries.put(describe(id, before, source.exists()))
                            }
                            val beforeArchive = File(operation, "before-archive.sqlite")
                            archive.snapshot(context, beforeArchive)
                            archive.validateRestore(context, beforeArchive)
                            syncFile(beforeArchive)
                            val registry = JSONArray().also { list -> old.forEach { list.put(JSONObject().put("id", it.id).put("name", it.name)) } }
                            val journal = JSONObject().put("version", 1).put("operation", operation.name).put("phase", "pending")
                                .put("oldActive", oldActive).put("oldProfiles", registry).put("targets", entries)
                                .put("rawMain", rawMain)
                                .put("newActive", bundle.metadata.activeProfileId)
                                .put("newProfiles", JSONArray().also { list -> bundle.metadata.profiles.forEach {
                                    list.put(JSONObject().put("id", it.id).put("name", it.name))
                                } })
                                .put("archive", archive.fileName).put("archiveBytes", beforeArchive.length()).put("archiveHash", hash(beforeArchive))
                                .put("ownedDirectory", prepared.ownedDirectory.name)
                            DatabaseVault.syncDirectory(operation); DatabaseVault.syncDirectory(parent)
                            DatabaseVault.syncDirectory(parent.parentFile!!)
                            writeJournal(context, journal)
                            journalWritten = true
                            prepared.transferFilesToRecoveryJournal()
                            DatabaseStartupGate.onApplicationStartupChecked(context, false)
                            checkpoint("pending")
                            PersonalHubDatabase.closeInstance()
                            if (rawMain) DatabaseRecoveryImage.retireSidecars(target(context, "main"))
                            else retireEmptySidecars(target(context, "main"))
                            bundle.metadata.profiles.filter { it.id != bundle.metadata.activeProfileId }.forEach { profile ->
                                replace(prepared.profiles.getValue(profile.id), target(context, profile.id))
                                checkpoint("profile:${profile.id}")
                            }
                            replace(prepared.profiles.getValue(bundle.metadata.activeProfileId), target(context, "main"))
                            DatabaseVault.syncDirectory(context.filesDir)
                            checkpoint("main")
                            archive.restoreSnapshot(context, archiveFile)
                            checkpoint("archive")
                            DatabaseProfiles.replaceFromBundle(context,
                                bundle.metadata.profiles.map { DatabaseProfile(it.id, it.name) }, bundle.metadata.activeProfileId)
                            checkpoint("registry")
                            DatabaseVault.validate(context, target(context, "main"))
                            DatabaseVault.invalidateBundleExportState(context)
                            journal.put("phase", "committed")
                            writeJournal(context, journal)
                            checkpoint("committed")
                            prepared.keepFilesAfterDatabaseCommit()
                            // Startup retires the committed marker: old-process Activities stay gated.
                          } catch (error: Exception) {
                            handledInsideOwner = true
                            failure(error)
                          }
                        }
                    }
                } catch (error: Exception) {
                    if (handledInsideOwner) throw error
                    failure(error)
                }
                // Errors/process death intentionally preserve the durable journal and file ownership.
            }
    }

    /** Before database/features initialize. Invalid journals/preimages are preserved and fail closed. */
    fun recover(context: Context, archive: AuxiliaryDatabaseRestore) = recover(context, archive, resumeCommitted = true)

    private fun recover(context: Context, archive: AuxiliaryDatabaseRestore, resumeCommitted: Boolean) = DatabaseVault.withOperations {
        if (!hasPending(context)) return@withOperations
        check(!DatabaseVault.hasPendingImport(context)) { "Conflicting database recovery journals" }
        DatabaseGate.replace {
            archive.withRestoreLock(context) {
                val journal = JSONObject(pending(context).readText())
                require(journal.getInt("version") == 1)
                val id = journal.getString("operation")
                require(uuid(id)) { "Invalid restore operation" }
                val operation = File(root(context), id)
                require(operation.canonicalFile == operation.absoluteFile && operation.isDirectory)
                require(journal.getString("archive") == archive.fileName)
                val phase = journal.getString("phase")
                require(phase in setOf("pending", "committed"))
                val restoredProfiles = registry(journal, "newProfiles")
                val restoredActive = journal.getString("newActive")
                DatabaseProfiles.validateBundleRegistry(restoredProfiles, restoredActive)
                if (phase == "committed") {
                    require(DatabaseProfiles.list(context) == restoredProfiles && DatabaseProfiles.activeProfileId(context) == restoredActive) {
                        "Committed profile registry differs"
                    }
                    restoredProfiles.forEach { profile ->
                        DatabaseVault.validate(context, target(context, if (profile.id == restoredActive) "main" else profile.id))
                    }
                    val check = File(context.cacheDir, "committed-archive-${UUID.randomUUID()}.sqlite")
                    try { archive.snapshot(context, check); archive.validateRestore(context, check) }
                    finally { check.delete() }
                    if (resumeCommitted) {
                        val oldProfiles = registry(journal, "oldProfiles")
                        DatabaseProfiles.validateBundleRegistry(oldProfiles, journal.getString("oldActive"))
                        val restoredIds = restoredProfiles.mapTo(hashSetOf()) { it.id }
                        oldProfiles.filterNot { it.id in restoredIds }.forEach { profile ->
                            DatabaseProfiles.preserveDetachedStorage(context, profile.id, File(operation, "detached-${profile.id}"))
                        }
                        retireJournal(context, operation, "committed")
                        DatabaseGate.resume()
                    }
                    return@withRestoreLock
                }
                val entries = journal.getJSONArray("targets")
                val rawMain = journal.optBoolean("rawMain")
                val rawManifest = File(operation, "before-main-files/${DatabaseRecoveryImage.MANIFEST}")
                require(entries.length() > 0)
                val ids = mutableSetOf<String>()
                val before = (0 until entries.length()).map { index ->
                    val entry = entries.getJSONObject(index)
                    val name = entry.getString("id")
                    require(ids.add(name)) { "Duplicate restore target" }
                    target(context, name) // Validate the fixed target namespace before any replacement.
                    val file = if (name == "main" && rawMain) rawManifest else File(operation, "before-$name.db")
                    if (entry.getBoolean("exists")) verify(file, entry.getLong("bytes"), entry.getString("hash"))
                    else require(!file.exists() && entry.getLong("bytes") == 0L && entry.getString("hash").isEmpty()) {
                        "Absent preimage declaration differs"
                    }
                    name to entry.getBoolean("exists")
                }
                require("main" in ids && before.first { it.first == "main" }.second)
                val oldProfiles = registry(journal, "oldProfiles")
                val active = journal.getString("oldActive")
                DatabaseProfiles.validateBundleRegistry(oldProfiles, active)
                require(ids == setOf("main") + oldProfiles.filter { it.id != active }.map { it.id } +
                    restoredProfiles.filter { it.id != restoredActive }.map { it.id }) { "Recovery target inventory differs" }
                oldProfiles.forEach { DatabaseBackupBundle.profilePath(it.id) }
                val ownedId = journal.getString("ownedDirectory")
                require(uuid(ownedId))
                val archiveBefore = File(operation, "before-archive.sqlite")
                verify(archiveBefore, journal.getLong("archiveBytes"), journal.getString("archiveHash"))
                archive.validateRestore(context, archiveBefore)
                // Preserve the tentative archive too, including any arrivals after a fatal
                // interruption, before restoring the original archive. Never overwrite a prior attempt.
                val interrupted = File(operation, "interrupted-archive-${UUID.randomUUID()}.sqlite")
                archive.snapshot(context, interrupted)
                syncFile(interrupted)
                DatabaseVault.syncDirectory(operation)
                PersonalHubDatabase.closeInstance()
                val currentMain = target(context, "main")
                if (rawMain) DatabaseRecoveryImage.restore(rawManifest, currentMain)
                else retireEmptySidecars(currentMain)
                before.filterNot { rawMain && it.first == "main" }.forEach { (name, existed) ->
                    val destination = target(context, name)
                    if (existed) replace(File(operation, "before-$name.db"), destination)
                    else {
                        check(!destination.exists() || destination.delete()) { "Cannot retire new profile storage" }
                        // An earlier recovery may have removed the file but failed to sync its parent.
                        destination.parentFile!!.takeIf(File::isDirectory)?.let(DatabaseVault::syncDirectory)
                    }
                }
                archive.restoreSnapshot(context, archiveBefore)
                DatabaseProfiles.replaceFromBundle(context, oldProfiles, active)
                if (!rawMain) DatabaseVault.validate(context, target(context, "main"))
                DatabaseVault.invalidateBundleExportState(context)
                val owned = File(RestoredBackupFiles.root(context), ownedId)
                require(owned.canonicalFile == owned.absoluteFile)
                check(!owned.exists() || owned.deleteRecursively())
                owned.parentFile!!.takeIf(File::isDirectory)?.let(DatabaseVault::syncDirectory)
                retireJournal(context, operation, "rolled_back")
                if (!rawMain || resumeCommitted) DatabaseGate.resume()
                DatabaseStartupGate.onApplicationStartupChecked(context, !rawMain)
            }
        }
    }

    private fun registry(journal: JSONObject, key: String) = journal.getJSONArray(key).let { list ->
        (0 until list.length()).map { i -> list.getJSONObject(i).let { DatabaseProfile(it.getString("id"), it.getString("name")) } }
    }
    private fun describe(id: String, file: File, exists: Boolean) = JSONObject().put("id", id).put("exists", exists)
        .put("bytes", if (exists) file.length() else 0).put("hash", if (exists) hash(file) else "")
    private fun target(context: Context, id: String): File {
        if (id == "main") return context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        DatabaseBackupBundle.profilePath(id)
        val result = DatabaseProfiles.databaseFile(context, id)
        require(result.canonicalFile == File(result.parentFile!!.canonicalFile, result.name).absoluteFile)
        return result
    }
    private fun verify(file: File, bytes: Long, sha: String) {
        require(file.canonicalFile == file.absoluteFile && file.isFile && file.length() == bytes && hash(file) == sha) {
            "Restore preimage integrity differs"
        }
    }
    private fun writeJournal(context: Context, journal: JSONObject) {
        val stage = File(root(context), "pending.tmp")
        FileOutputStream(stage).use { output -> output.write(journal.toString().toByteArray()); output.fd.sync() }
        Files.move(stage.toPath(), pending(context).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        DatabaseVault.syncDirectory(root(context))
    }
    private fun retireJournal(context: Context, operation: File, phase: String) {
        // Keep all preimages and the receipt for a later explicit recovery/retention policy.
        val receipt = File(operation, "receipt-$phase.json")
        Files.move(pending(context).toPath(), receipt.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        DatabaseVault.syncDirectory(operation); DatabaseVault.syncDirectory(root(context))
    }
    private fun copy(source: File, destination: File) {
        check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
        source.inputStream().use { input -> FileOutputStream(destination).use { output -> input.copyTo(output); output.fd.sync() } }
    }
    private fun syncFile(file: File) {
        java.io.RandomAccessFile(file, "rw").use { it.fd.sync() }
    }
    private fun replace(source: File, destination: File) {
        val stage = File(destination.parentFile, "restore-${UUID.randomUUID()}.tmp")
        try {
            copy(source, stage)
            Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            DatabaseVault.syncDirectory(destination.parentFile!!)
            destination.parentFile!!.parentFile?.let(DatabaseVault::syncDirectory)
        } finally { stage.delete() }
    }
    private fun sidecars(file: File) = listOf("-wal", "-shm", "-journal").map { File(file.path + it) }
    private fun retireEmptySidecars(file: File) {
        sidecars(file).forEach { require(!it.exists() || it.length() == 0L) { "Database still has pending sidecars" }; if (it.exists()) check(it.delete()) }
    }
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val bytes = ByteArray(64 * 1024); while (true) {
            val count = input.read(bytes); if (count < 0) break; if (count > 0) digest.update(bytes, 0, count)
        } }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun uuid(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
}
