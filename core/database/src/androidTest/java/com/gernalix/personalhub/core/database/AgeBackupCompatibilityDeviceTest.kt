package com.gernalix.personalhub.core.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.security.MessageDigest
import kage.Age
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Cryptography probe for the isolated test package with ephemeral synthetic fixtures. */
@RunWith(AndroidJUnit4::class)
class AgeBackupCompatibilityDeviceTest {
    @Before fun requireIsolatedTestPackage() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.gernalix.personalhub.core.database.test")
    }

    private fun payload(size: Int) = ByteArray(size) { ((it * 31 + it / 257) and 255).toByte() }
    private fun encrypt(identity: MlKem768X25519Identity, bytes: ByteArray) = ByteArrayOutputStream().also {
        Age.encryptStream(listOf(identity.recipient()), bytes.inputStream(), it)
    }.toByteArray()
    private fun decrypt(identity: MlKem768X25519Identity, bytes: ByteArray) = ByteArrayOutputStream().also {
        Age.decryptStream(listOf(identity), bytes.inputStream(), it)
    }.toByteArray()

    @Test fun androidStreamsHandleEmptyBoundaryAndShortReads() {
        val identity = MlKem768X25519Identity.new()
        for (size in listOf(0, 1, 65536, 65537, 131072, 3 * 1024 * 1024 + 27)) {
            val bytes = payload(size)
            val input = object : FilterInputStream(encrypt(identity, bytes).inputStream()) {
                override fun markSupported() = false
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 19))
            }
            val result = ByteArrayOutputStream()
            Age.decryptStream(listOf(identity), input, result)
            assertArrayEquals("size=$size", bytes, result.toByteArray())
        }
    }

    @Test fun androidRejectsWrongIdentityTruncatedCorruptAndAppendedPayloads() {
        val identity = MlKem768X25519Identity.new()
        val cipher = encrypt(identity, payload(131089))
        reject { decrypt(MlKem768X25519Identity.new(), cipher) }
        reject { decrypt(identity, cipher.copyOf(cipher.size - 1)) }
        reject { decrypt(identity, cipher.copyOf(cipher.size - 65552)) }
        reject { decrypt(identity, cipher.clone().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }) }
        reject { decrypt(identity, cipher + byteArrayOf(0)) }
    }

    @Test fun decryptsOfficialAgeFixtureAndCreatesCiphertextForFedora() {
        assumeTrue("Provision ephemeral reference fixtures and request age_reference_fixture=true",
            InstrumentationRegistry.getArguments().getString("age_reference_fixture") == "true")
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "age-interop")
        val identity = File(root, "identity.txt").bufferedReader().use { Age.parseIdentities(it).single() }
        val plain = File(root, "restored.bin")
        File(root, "reference.age").inputStream().use { input ->
            plain.outputStream().use { Age.decryptStream(listOf(identity), input, it) }
        }
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(payload(3 * 1024 * 1024 + 27)), digest(plain))
        val publicRecipient = File(root, "recipient.txt").bufferedReader().use { Age.parseRecipients(it).single() }
        plain.inputStream().use { input ->
            File(root, "android.age").outputStream().use { Age.encryptStream(listOf(publicRecipient), input, it) }
        }
    }

    private fun digest(file: File): ByteArray = MessageDigest.getInstance("SHA-256").also { digest ->
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val size = input.read(buf); if (size < 0) break; digest.update(buf, 0, size) }
        }
    }.digest()

    private fun reject(block: () -> Unit) {
        try { block(); fail("Invalid ciphertext was accepted") } catch (expected: Exception) { /* no key/error logging */ }
    }
}
