package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.net.Uri
import com.gernalix.personalhub.core.database.AuxiliaryDatabaseRestore
import com.gernalix.personalhub.core.database.DatabaseVault
import java.io.File
import java.io.InputStream

/** Explicit complete-backup import; format, not the current encryption switch, controls decoding. */
object CompleteBackupImport {
    private const val MAX_BYTES = DatabaseBackupBundle.MAX_UNCOMPRESSED_BYTES
    private fun encrypted(input: InputStream): Boolean {
        val bytes = ByteArray(32)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            if (count > 0) size += count
        }
        if (bytes.copyOf(size).toString(Charsets.US_ASCII).startsWith("age-encryption.org/v1\n")) return true
        require(size >= 4 && bytes.take(4) == listOf(0x50.toByte(), 0x4b.toByte(), 3.toByte(), 4.toByte())) {
            "Unsupported complete backup format"
        }
        return false
    }

    fun requiresRecoveryKey(context: Context, uri: Uri): Boolean =
        requireNotNull(context.contentResolver.openInputStream(uri)).use(::encrypted)

    fun restore(context: Context, uri: Uri, identity: String?, archive: AuxiliaryDatabaseRestore) {
        DatabaseVault.requireReplacementAvailable(context)
        val stage = File.createTempFile("complete-backup-import-", ".tmp", context.applicationContext.cacheDir)
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                stage.outputStream().use { output ->
                    val block = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(block)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        require(total <= MAX_BYTES + 64 * 1024 * 1024) { "Complete backup is too large" }
                        output.write(block, 0, count)
                    }
                }
            }
            fun apply(file: File) {
                DatabaseBackupBundle.open(context, file, MAX_BYTES, DatabaseBackupBundle.MAX_ENTRIES).use { bundle ->
                    BundleRestoreCoordinator.restore(context, bundle, archive)
                }
            }
            if (stage.inputStream().use(::encrypted)) {
                stage.inputStream().use { input ->
                    BackupFileProtection.decrypt(context, input, requireNotNull(identity) { "Recovery key required" }, MAX_BYTES)
                }.use { apply(it.file) }
            } else apply(stage)
        } finally { stage.delete() }
    }
}
