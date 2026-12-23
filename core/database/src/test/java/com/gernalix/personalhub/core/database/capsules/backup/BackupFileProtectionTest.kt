package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import kage.Age
import kage.crypto.mlkem.MlKem768X25519Identity
import kage.crypto.x25519.X25519Identity
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupFileProtectionTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val root get() = File(context.cacheDir, "backup-protection")
    private val bytes = ByteArray(3 * 65536 + 27) { (it * 37).toByte() }
    @Before fun setup() { root.deleteRecursively() }
    @After fun cleanup() { root.deleteRecursively() }
    private fun files() = root.listFiles()?.map { it.name }?.toSet().orEmpty()
    private fun cipher(identity: MlKem768X25519Identity) = ByteArrayOutputStream().also {
        Age.encryptStream(listOf(identity.recipient()), bytes.inputStream(), it)
    }.toByteArray()

    @Test fun completeEncryptedStageRoundTripsAndOnlyExposesThePrivateAuthenticatedFile() {
        val identity = MlKem768X25519Identity.new()
        BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.ENCRYPTED,
            identity.recipient().encodeToString()).use { encrypted ->
            assertEquals(BackupProtectionMode.ENCRYPTED, encrypted.mode)
            assertEquals(root.canonicalFile, encrypted.file.parentFile.canonicalFile)
            assertFalse(bytes.contentEquals(encrypted.file.readBytes()))
            assertTrue(encrypted.file.readBytes().take(21).toByteArray().toString(Charsets.US_ASCII).startsWith("age-encryption.org/v1"))
            encrypted.file.inputStream().use { input ->
                BackupFileProtection.decrypt(context, input, identity.encodeToString(), bytes.size.toLong()).use { restored ->
                    assertArrayEquals(bytes, restored.file.readBytes())
                }
            }
            assertEquals(1, files().size)
        }
        assertTrue(files().isEmpty())
    }

    @Test fun explicitOffCopiesExactlyAndDoesNotRequireOrEraseAnyRecoveryKey() {
        BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.PLAINTEXT).use {
            assertEquals(BackupProtectionMode.PLAINTEXT, it.mode)
            assertArrayEquals(bytes, it.file.readBytes())
        }
        assertTrue(files().isEmpty())
    }

    @Test fun invalidRecipientNeverFallsBackToPlaintextOrCreatesAStage() {
        val legacyRecipient = X25519Identity.new().recipient().encodeToString()
        for (recipient in listOf(null, "not-an-age-recipient", legacyRecipient, MlKem768X25519Identity.new().encodeToString())) {
            assertFalse(BackupFileProtection.validateRecipient(recipient.orEmpty()))
            assertThrows(IOException::class.java) {
                BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.ENCRYPTED, recipient)
            }
            assertTrue(files().isEmpty())
        }
        assertTrue(BackupFileProtection.validateRecipient(MlKem768X25519Identity.new().recipient().encodeToString()))
    }

    @Test fun legacyClassicalAgeFilesCanStillBeRestored() {
        val legacyIdentity = X25519Identity.new()
        val encrypted = ByteArrayOutputStream().also {
            Age.encryptStream(listOf(legacyIdentity.recipient()), bytes.inputStream(), it)
        }.toByteArray()
        BackupFileProtection.decrypt(context, encrypted.inputStream(), legacyIdentity.encodeToString(), bytes.size.toLong())
            .use { assertArrayEquals(bytes, it.file.readBytes()) }
        assertTrue(files().isEmpty())
    }

    @Test fun wrongKeyAndIncompleteOrCorruptFilesLeaveNoPlaintextAndPreserveLastValidStage() {
        val identity = MlKem768X25519Identity.new()
        val encrypted = cipher(identity)
        BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.ENCRYPTED,
            identity.recipient().encodeToString()).use { previous ->
            val previousBytes = previous.file.readBytes()
            val oldFiles = files()
            val bad = listOf(encrypted.copyOf(encrypted.size - 1), encrypted.copyOf(15),
                encrypted.clone().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() },
                encrypted + byteArrayOf(0))
            for (input in bad) {
                assertThrows(IOException::class.java) {
                    BackupFileProtection.decrypt(context, input.inputStream(), identity.encodeToString(), bytes.size.toLong())
                }
                assertEquals(oldFiles, files())
                assertArrayEquals(previousBytes, previous.file.readBytes())
            }
            assertThrows(IOException::class.java) {
                BackupFileProtection.decrypt(context, encrypted.inputStream(), MlKem768X25519Identity.new().encodeToString(), bytes.size.toLong())
            }
            assertEquals(oldFiles, files())
        }
    }

    @Test fun restoreSizeLimitRemovesEvenAuthenticatedPlaintextPrefix() {
        val identity = MlKem768X25519Identity.new()
        assertThrows(IOException::class.java) {
            BackupFileProtection.decrypt(context, cipher(identity).inputStream(), identity.encodeToString(), 65537)
        }
        assertTrue(files().isEmpty())
    }

    @Test fun cancellationAndInputFailureRemovePartialOutputWithoutClosingCallerInput() {
        val identity = MlKem768X25519Identity.new()
        for (cancel in listOf(false, true)) {
            var reads = 0
            var closed = false
            val input = object : FilterInputStream(ByteArrayInputStream(bytes)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (++reads > 2) {
                        if (cancel) throw CancellationException("fixture cancellation")
                        throw IOException("fixture input failed")
                    }
                    return super.read(b, off, minOf(len, 8000))
                }
                override fun close() { closed = true; super.close() }
            }
            val expected: Class<out Exception> =
                if (cancel) CancellationException::class.java else IOException::class.java
            assertThrows(expected) {
                BackupFileProtection.prepare(context, input, BackupProtectionMode.ENCRYPTED,
                    identity.recipient().encodeToString())
            }
            assertFalse(closed)
            assertTrue(files().isEmpty())
        }
    }

    @Test fun formatChoiceIsCapturedWhileASettingCanChangeDuringTheRead() {
        val identity = MlKem768X25519Identity.new()
        var setting = BackupProtectionMode.ENCRYPTED
        val input = object : FilterInputStream(bytes.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                setting = BackupProtectionMode.PLAINTEXT
                return super.read(b, off, len)
            }
        }
        BackupFileProtection.prepare(context, input, setting, identity.recipient().encodeToString()).use {
            assertEquals(BackupProtectionMode.PLAINTEXT, setting)
            assertEquals(BackupProtectionMode.ENCRYPTED, it.mode)
            BackupFileProtection.decrypt(context, it.file.inputStream(), identity.encodeToString(), bytes.size.toLong()).use { restored ->
                assertArrayEquals(bytes, restored.file.readBytes())
            }
        }
        BackupFileProtection.prepare(context, bytes.inputStream(), setting).use { assertArrayEquals(bytes, it.file.readBytes()) }
    }
}
