package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kage.Age
import kage.crypto.mlkem.MlKem768X25519Identity
import kage.crypto.mlkem.MlKem768X25519Recipient
import kage.crypto.x25519.X25519Identity
import kotlinx.coroutines.CancellationException

/** Capture the explicit setting once per export, before opening the snapshot stream. */
enum class BackupProtectionMode { ENCRYPTED, PLAINTEXT }

/** A complete private staging file. The publisher owns readback/retention; close removes staging. */
class ProtectedBackupStage internal constructor(val file: File, val mode: BackupProtectionMode) : AutoCloseable {
    override fun close() { check(!file.exists() || file.delete()) { "Could not remove private backup staging" } }
}

/** Standard binary age with hybrid recipients for new encrypted backups and X25519 legacy restore.
 * No keys are stored here. Decryption authenticates the entire input before exposing its file.
 * Input streams remain caller-owned; every output is in the app-private cache, never SAF.
 */
object BackupFileProtection {
    fun validateRecipient(value: String): Boolean = try {
        MlKem768X25519Recipient.decode(value.trim())
        true
    } catch (_: Exception) { false }

    fun prepare(
        context: Context,
        snapshot: InputStream,
        mode: BackupProtectionMode,
        publicRecipient: String? = null,
    ): ProtectedBackupStage {
        // Validate before creating any file; ENCRYPTED can never fall back to plaintext.
        val recipient = if (mode == BackupProtectionMode.ENCRYPTED) {
            try { MlKem768X25519Recipient.decode(requireNotNull(publicRecipient).trim()) }
            catch (_: Exception) { throw IOException("A valid hybrid age recovery recipient is required") }
        } else null
        val file = stage(context, if (recipient == null) ".plain" else ".age") { output ->
            if (recipient == null) snapshot.copyTo(output)
            else Age.encryptStream(listOf(recipient), CallerInput(snapshot), BorrowedOutput(output))
        }
        return ProtectedBackupStage(file, mode)
    }

    /** The caller validates/restores the returned plaintext with the existing vault, never live-copy. */
    fun decrypt(
        context: Context,
        encrypted: InputStream,
        recoveryIdentity: String,
        maxPlaintextBytes: Long,
    ): ProtectedBackupStage {
        require(maxPlaintextBytes >= 0)
        val key = recoveryIdentity.trim()
        val identity = try {
            if (key.startsWith("AGE-SECRET-KEY-PQ-1", ignoreCase = true)) {
                MlKem768X25519Identity.decode(key)
            } else {
                X25519Identity.decode(key)
            }
        } catch (_: Exception) {
            throw IOException("Invalid age recovery key")
        }
        val file = stage(context, ".restored") { output ->
            Age.decryptStream(listOf(identity), CallerInput(encrypted), LimitedOutput(output, maxPlaintextBytes))
        }
        return ProtectedBackupStage(file, BackupProtectionMode.PLAINTEXT)
    }

    private fun stage(context: Context, suffix: String, write: (OutputStream) -> Unit): File {
        val root = File(context.applicationContext.cacheDir, "backup-protection")
        check(root.isDirectory || root.mkdirs()) { "Cannot create private backup staging" }
        val file = File.createTempFile("transfer-", suffix, root)
        try {
            FileOutputStream(file).use { output ->
                write(output)
                output.flush()
                output.fd.sync()
            }
            return file
        } catch (error: Throwable) {
            file.delete()
            if (error is CancellationException || error is Error) throw error
            // Library/provider exceptions must not propagate identity material into status/logs.
            throw IOException("Backup protection failed; no completed staging file is available")
        }
    }

    // kage closes its streams; the capsule retains fd ownership for flush+fsync.
    private class CallerInput(input: InputStream) : FilterInputStream(input) {
        override fun close() = Unit
    }
    private open class BorrowedOutput(output: OutputStream) : FilterOutputStream(output) {
        override fun close() { flush() }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.write(bytes, offset, length) }
    }
    private class LimitedOutput(output: OutputStream, private val limit: Long) : BorrowedOutput(output) {
        private var written = 0L
        private fun reserve(count: Int) {
            if (count.toLong() > limit - written) throw IOException("Backup exceeds restore size limit")
            written += count
        }
        override fun write(value: Int) { reserve(1); out.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length); out.write(bytes, offset, length)
        }
    }
}
