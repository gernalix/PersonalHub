package com.gernalix.personalhub.core.database.capsules.backup

import com.gernalix.personalhub.core.database.DatabaseVault
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal data class PublishedBackup(val name: String, val identity: String, val createdAtMs: Long, val bytes: Long, val sha256: String)

/** Return null when the stream ends early or contains data beyond the expected size. */
internal fun backupSha256(input: InputStream, expectedBytes: Long): ByteArray? {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var remaining = expectedBytes
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        if (count <= 0) return null
        digest.update(buffer, 0, count)
        remaining -= count
    }
    if (input.read() != -1) return null
    return digest.digest()
}

/** Publish only a finished private stage; preserve all previous completed copies. */
internal object VersionedBackupPublisher {
    fun publish(publisher: DatabaseVault.ExportPublisher, stage: ProtectedBackupStage): PublishedBackup {
        val id = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val partial = ".personalhub-backup-$id.partial"
        val suffix = if (stage.mode == BackupProtectionMode.ENCRYPTED) "age" else "zip"
        val name = "personalhub-backup-$createdAt-$id.phbackup.$suffix"
        val bytes = stage.file.length()
        val expected = checkNotNull(stage.file.inputStream().use { backupSha256(it, bytes) }) {
            "Backup staging file changed"
        }
        var created: DatabaseVault.ExportFile? = null
        var completed: DatabaseVault.ExportFile? = null
        fun verify(file: DatabaseVault.ExportFile, expectedName: String) {
            val current = requireNotNull(publisher.open(file.identity)) { "Backup document disappeared" }
            check(current.name == expectedName) { "Backup document name changed" }
            val actual = publisher.openRead(current).use { backupSha256(it, bytes) }
            check(actual != null && MessageDigest.isEqual(expected, actual)) { "Backup readback differs" }
        }
        try {
            created = publisher.create(partial)
            check(created.name == partial) { "Provider changed backup stage name" }
            publisher.writeFrom(stage.file, created)
            verify(created, partial)
            completed = publisher.rename(created, name)
            verify(completed, name)
            return PublishedBackup(name, completed.identity, createdAt, bytes, expected.joinToString("") { "%02x".format(it) })
        } catch (error: Throwable) {
            // UUID names belong only to this attempt. Never retire an older valid backup.
            runCatching { completed?.delete() }
            runCatching { created?.delete() }
            runCatching { publisher.find(name)?.delete() }
            runCatching { publisher.find(partial)?.delete() }
            throw error
        }
    }
}
