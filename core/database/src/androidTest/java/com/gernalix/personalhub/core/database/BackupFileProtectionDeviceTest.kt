package com.gernalix.personalhub.core.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated library test package only: never writes a user's PH cache/database. */
@RunWith(AndroidJUnit4::class)
class BackupFileProtectionDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun isolatedPackageOnly() {
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
    }
    private fun digest(file: File): ByteArray = MessageDigest.getInstance("SHA-256").also { hash ->
        file.inputStream().use { stream ->
            val block = ByteArray(8192)
            while (true) { val n = stream.read(block); if (n < 0) break; hash.update(block, 0, n) }
        }
    }.digest()

    @Test fun productionCodecStreamsCompleteAgeAndPlaintextFilesIntoPrivateCache() {
        val bytes = ByteArray(3 * 1024 * 1024 + 27) { (it * 31 + it / 257).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
        val identity = MlKem768X25519Identity.new()
        BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.ENCRYPTED,
            identity.recipient().encodeToString()).use { protected ->
            assertTrue(protected.file.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
            protected.file.inputStream().use { input ->
                BackupFileProtection.decrypt(context, input, identity.encodeToString(), bytes.size.toLong()).use { restored ->
                    assertArrayEquals(expected, digest(restored.file))
                    assertEquals(bytes.size.toLong(), restored.file.length())
                }
            }
        }
        BackupFileProtection.prepare(context, bytes.inputStream(), BackupProtectionMode.PLAINTEXT).use {
            assertArrayEquals(expected, digest(it.file))
        }
    }

    @Test fun failedAuthenticationAndTruncatedFinalChunkNeverExposeARestoreStage() {
        val identity = MlKem768X25519Identity.new()
        BackupFileProtection.prepare(context, ByteArray(131089) { it.toByte() }.inputStream(),
            BackupProtectionMode.ENCRYPTED, identity.recipient().encodeToString()).use { protected ->
            val root = requireNotNull(protected.file.parentFile)
            val before = root.listFiles()!!.map { it.name }.toSet()
            val truncated = protected.file.readBytes().let { it.copyOf(it.size - 1) }
            assertThrows(IOException::class.java) {
                BackupFileProtection.decrypt(context, truncated.inputStream(), identity.encodeToString(), 200000)
            }
            protected.file.inputStream().use { input ->
                assertThrows(IOException::class.java) {
                    BackupFileProtection.decrypt(context, input, MlKem768X25519Identity.new().encodeToString(), 200000)
                }
            }
            assertEquals(before, root.listFiles()!!.map { it.name }.toSet())
            assertTrue(protected.file.exists())
        }
    }
}
