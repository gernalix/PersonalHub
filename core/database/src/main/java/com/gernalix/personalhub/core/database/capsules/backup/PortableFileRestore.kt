package com.gernalix.personalhub.core.database.capsules.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.DatabaseProfile
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Still detached: the restore coordinator must atomically import profiles/archive before committing. */
class PreparedPortableFileRestore internal constructor(
    val profiles: Map<String, File>, val generations: Map<String, Long>,
    private val profileDirectory: File, internal val ownedDirectory: File,
) : AutoCloseable {
    private var committed = false
    /** Call only after the owning database restore has committed durably. */
    internal fun keepFilesAfterDatabaseCommit() { check(ownedDirectory.isDirectory); committed = true }
    /** A durable coordinator journal now owns cleanup, including uncertain/crash outcomes. */
    internal fun transferFilesToRecoveryJournal() { committed = true }
    override fun close() {
        val profilesRemoved = !profileDirectory.exists() || profileDirectory.deleteRecursively()
        val filesRemoved = committed || !ownedDirectory.exists() || ownedDirectory.deleteRecursively()
        check(profilesRemoved && filesRemoved) { "Cannot remove portable restore staging" }
    }
}

/** Recreates acquired files without consulting old providers or changing the verified source bundle. */
object PortableFileRestore {
    fun prepare(context: Context, bundle: VerifiedDatabaseBundle): PreparedPortableFileRestore {
        val directory = File(context.applicationContext.cacheDir, "restore-profiles-${UUID.randomUUID()}")
        check(directory.mkdir())
        val owned = try { RestoredBackupFiles.newDirectory(context) }
        catch (error: Throwable) { directory.deleteRecursively(); throw error }
        try {
            val profiles = linkedMapOf<String, File>()
            val generations = linkedMapOf<String, Long>()
            val restoredUris = mutableMapOf<Pair<String, String>, String>()
            for (profile in bundle.metadata.profiles) {
                val stage = File(directory, "profile-${profiles.size}.db")
                copy(requireNotNull(bundle.members[DatabaseBackupBundle.profilePath(profile.id)]), stage)
                require(DatabaseVault.validate(context, stage) == profile.generation) { "Profile generation differs" }
                require(DatabaseVault.readProfileIdentity(stage) == DatabaseProfile(profile.id, profile.name)) { "Profile identity differs" }
                val references = ExternalFileSnapshot.references(stage)
                val attachments = bundle.metadata.attachments.filter { it.profileId == profile.id }
                require(references.toSet() == attachments.map { Triple(it.kind, it.rowId, it.source) }.toSet() &&
                    references.size == attachments.size) { "Backup does not contain every acquired photo/document" }
                SQLiteDatabase.openDatabase(stage.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    db.beginTransaction()
                    try {
                        db.execSQL("DELETE FROM hub_git_edit_context")
                        db.execSQL("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,'import','backup_restore','Restore portable file references',?)",
                            arrayOf("backup_restore:${owned.name}"))
                        for (attachment in attachments) {
                            val key = attachment.path to attachment.mimeType
                            val uri = restoredUris.getOrPut(key) {
                                val source = requireNotNull(bundle.members[attachment.path])
                                val target = File(owned, RestoredBackupFiles.fileName(attachment.mimeType))
                                copy(source, target)
                                RestoredBackupFiles.uri(context, target).toString()
                            }
                            val values = ContentValues()
                            val changed = when (attachment.kind) {
                                "place_photo" -> {
                                    values.put("photo_uri", uri)
                                    db.update("places", values, "uuid=? AND photo_uri=?", arrayOf(attachment.rowId, attachment.source))
                                }
                                "resource_document" -> {
                                    values.put("value", uri)
                                    // The old phone's persisted SAF grant cannot be transferred.
                                    values.put("persistedPermission", false)
                                    db.update("hub_resources", values, "id=? AND kind='saf_document' AND value=?", arrayOf(attachment.rowId, attachment.source))
                                }
                                else -> error("Unsupported restored file owner")
                            }
                            require(changed == 1) { "Restored file owner changed" }
                        }
                        db.execSQL("DELETE FROM hub_git_edit_context")
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                }
                profiles[profile.id] = stage
                generations[profile.id] = DatabaseVault.validate(context, stage)
            }
            DatabaseVault.syncDirectory(owned)
            DatabaseVault.syncDirectory(owned.parentFile!!)
            DatabaseVault.syncDirectory(owned.parentFile!!.parentFile!!)
            return PreparedPortableFileRestore(profiles.toMap(), generations.toMap(), directory, owned)
        } catch (error: Throwable) {
            directory.deleteRecursively(); owned.deleteRecursively(); throw error
        }
    }
    private fun copy(source: File, target: File) {
        source.inputStream().use { input -> FileOutputStream(target).use { output -> input.copyTo(output); output.fd.sync() } }
    }
}
