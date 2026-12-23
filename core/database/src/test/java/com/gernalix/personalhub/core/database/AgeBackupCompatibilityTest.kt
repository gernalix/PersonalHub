package com.gernalix.personalhub.core.database

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kage.Age
import kage.crypto.mlkem.MlKem768X25519Identity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic ephemeral identities only; no recovery credential or personal backup is a fixture. */
class AgeBackupCompatibilityTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun payload(size: Int) = ByteArray(size) { ((it * 31 + it / 257) and 255).toByte() }
    private fun encrypt(identity: MlKem768X25519Identity, bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also {
            Age.encryptStream(listOf(identity.recipient()), bytes.inputStream(), it)
        }.toByteArray()
    private fun decrypt(identity: MlKem768X25519Identity, input: InputStream): ByteArray =
        ByteArrayOutputStream().also { Age.decryptStream(listOf(identity), input, it) }.toByteArray()

    @Test fun streamBoundarySizesRoundTripIncludingEmptyAndMultipleChunks() {
        val identity = MlKem768X25519Identity.new()
        for (size in listOf(0, 1, 65535, 65536, 65537, 131072, 3 * 1024 * 1024 + 27)) {
            val bytes = payload(size)
            val cipher = encrypt(identity, bytes)
            assertArrayEquals("size=$size", bytes, decrypt(identity, cipher.inputStream()))
            assertFalse("ciphertext is randomized", cipher.contentEquals(encrypt(identity, bytes)))
        }
    }

    @Test fun shortReadsAndNonMarkableSafLikeInputRemainInteroperable() {
        val identity = MlKem768X25519Identity.new()
        val bytes = payload(196617)
        val shortReads = object : FilterInputStream(ByteArrayInputStream(encrypt(identity, bytes))) {
            override fun markSupported() = false
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 7))
        }
        assertArrayEquals(bytes, decrypt(identity, shortReads))
    }

    @Test fun wrongIdentityTruncationCorruptionAndTrailingDataAreRejected() {
        val identity = MlKem768X25519Identity.new()
        val encrypted = encrypt(identity, payload(131089))
        reject { decrypt(MlKem768X25519Identity.new(), encrypted.inputStream()) }
        for (size in listOf(0, 20, encrypted.size - 1, encrypted.size - 65552)) {
            reject { decrypt(identity, encrypted.copyOf(size).inputStream()) }
        }
        for (position in listOf(20, encrypted.size / 2, encrypted.lastIndex)) {
            val changed = encrypted.clone().also { it[position] = (it[position].toInt() xor 1).toByte() }
            reject { decrypt(identity, changed.inputStream()) }
        }
        reject { decrypt(identity, (encrypted + byteArrayOf(0)).inputStream()) }
    }

    @Test fun referenceAgeOnFedoraDecryptsKageAndKageDecryptsReferenceAge() {
        val reference = System.getenv("PERSONALHUB_AGE_REFERENCE")?.let(::File)
        assumeTrue("Set PERSONALHUB_AGE_REFERENCE to the verified reference age binary", reference?.canExecute() == true)
        val identity = MlKem768X25519Identity.new()
        val secretFile = temporary.newFile("ephemeral-identity.txt").apply {
            setReadable(false, false); setReadable(true, true)
            setWritable(false, false); setWritable(true, true)
            writeText(identity.encodeToString() + "\n")
        }
        val plain = temporary.newFile("synthetic.bin").apply { writeBytes(payload(3 * 1024 * 1024 + 27)) }
        val cipher = temporary.newFile("kage.age").apply { writeBytes(encrypt(identity, plain.readBytes())) }
        val restored = File(temporary.root, "restored.bin")
        command(reference!!, "--decrypt", "--identity", secretFile.path, "--output", restored.path, cipher.path)
        assertArrayEquals(plain.readBytes(), restored.readBytes())
        val referenceCipher = File(temporary.root, "reference.age")
        command(reference, "--recipient", identity.recipient().encodeToString(), "--output", referenceCipher.path, plain.path)
        assertArrayEquals(plain.readBytes(), decrypt(identity, referenceCipher.inputStream()))
    }

    private fun command(binary: File, vararg args: String) {
        val process = ProcessBuilder(listOf(binary.path) + args).redirectErrorStream(true).start()
        val completed = process.waitFor(30, TimeUnit.SECONDS)
        if (!completed) process.destroyForcibly()
        assertTrue("Reference age timed out", completed)
        assertEquals("Reference age command failed", 0, process.exitValue())
    }

    private fun reject(block: () -> Unit) {
        try { block(); fail("Invalid ciphertext was accepted") } catch (expected: Exception) { /* no key/error logging */ }
    }
}
