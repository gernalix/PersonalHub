package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseBackupBundleTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var source: File
    private lateinit var bundle: File
    private val metadata = BundleMetadata("personal", 1, listOf(BundleProfile("personal", "Personal", 7)), emptyList())
    @Before fun setup() {
        source = File.createTempFile("synthetic-", ".db", context.cacheDir).apply { writeBytes(ByteArray(131089) { it.toByte() }) }
        bundle = DatabaseBackupBundle.create(context, metadata, mapOf("profiles/personal.db" to source))
    }
    @After fun cleanup() {
        source.delete(); bundle.delete()
        context.cacheDir.listFiles()?.filter { it.name.startsWith("bundle-") || it.name.startsWith("tampered-") }
            ?.forEach { it.deleteRecursively() }
    }
    private fun opened(file: File = bundle, bytes: Long = 1_000_000, count: Int = 20) =
        DatabaseBackupBundle.open(context, file, bytes, count)

    @Test fun sourceAboveTheRestoreLimitIsRejectedBeforeReadingItsBytes() {
        // Model oversized file metadata without depending on the host filesystem's
        // maximum file length or allocating a multi-gigabyte test fixture.
        val before = source.readBytes()
        val oversized = object : File(source.path) {
            override fun length(): Long = DatabaseBackupBundle.MAX_UNCOMPRESSED_BYTES + 1
            override fun isFile(): Boolean = error("Oversized source reached the content-read phase")
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            DatabaseBackupBundle.create(context, metadata, mapOf("profiles/personal.db" to oversized))
        }
        assertEquals("Backup exceeds the restore limit", error.message)
        assertArrayEquals(before, source.readBytes())
    }
    private fun stagedDirectories() = context.cacheDir.listFiles()?.filter { it.name.startsWith("bundle-") }?.map { it.name }?.toSet().orEmpty()
    private fun rewrite(change: (String, ByteArray) -> Pair<String, ByteArray>?, extra: Pair<String, ByteArray>? = null): File {
        val file = File.createTempFile("tampered-", ".zip", context.cacheDir)
        ZipOutputStream(file.outputStream()).use { out ->
            ZipFile(bundle).use { zip -> zip.entries().asSequence().forEach { entry ->
                change(entry.name, zip.getInputStream(entry).use { it.readBytes() })?.let { (name, bytes) ->
                    out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry()
                }
            } }
            extra?.let { (name, bytes) -> out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry() }
        }
        return file
    }
    private fun rejected(file: File) {
        val before = stagedDirectories()
        assertThrows(Exception::class.java) { opened(file).close() }
        assertEquals(before, stagedDirectories())
        assertTrue(source.isFile)
    }

    @Test fun standardZipInventoryAndHashesRoundTripAndCloseRemovesOnlyPrivateStaging() {
        val directory: File
        opened().use {
            assertEquals(metadata, it.metadata)
            assertEquals(setOf("profiles/personal.db"), it.members.keys)
            val member = it.members.getValue("profiles/personal.db")
            directory = member.parentFile!!
            assertArrayEquals(source.readBytes(), member.readBytes())
            assertEquals(context.cacheDir.canonicalFile, directory.parentFile.canonicalFile)
        }
        assertFalse(directory.exists()); assertTrue(source.exists()); assertTrue(bundle.exists())
    }

    @Test fun versionOneBundleWithoutAttachmentInventoryStillVerifies() {
        val legacy = rewrite({ name, bytes ->
            name to if (name == "manifest.json") {
                org.json.JSONObject(bytes.decodeToString()).apply { remove("attachments") }.toString().encodeToByteArray()
            } else bytes
        })
        try {
            opened(legacy).use {
                assertEquals(metadata, it.metadata)
                assertArrayEquals(source.readBytes(), it.members.getValue("profiles/personal.db").readBytes())
            }
        } finally {
            legacy.delete()
        }
    }

    @Test fun changedPayloadEvenWithRecomputedZipCrcDoesNotPassTheManifestHash() {
        rejected(rewrite({ name, bytes -> name to if (name.endsWith(".db")) bytes.also { it[0] = (it[0].toInt() xor 1).toByte() } else bytes }))
    }

    @Test fun duplicateZipNamesAreRejectedBeforeAnyVerifiedBundleIsReturned() {
        val duplicated = rewrite({ name, bytes -> name to bytes }, "profiles/xxxxxxxx.db" to byteArrayOf(1))
        // ZipOutputStream refuses duplicate names. Patch both equal-length local/central names
        // to exercise a genuine hostile duplicate container through ZipFile.
        val bytes = duplicated.readBytes()
        val from = "profiles/xxxxxxxx.db".toByteArray()
        val to = "profiles/personal.db".toByteArray()
        assertEquals(from.size, to.size)
        var replacements = 0
        for (offset in 0..bytes.size - from.size) {
            if (from.indices.all { bytes[offset + it] == from[it] }) {
                to.copyInto(bytes, offset); replacements++
            }
        }
        assertEquals(2, replacements)
        duplicated.writeBytes(bytes)
        val before = stagedDirectories()
        val error = assertThrows(IllegalArgumentException::class.java) { opened(duplicated).close() }
        assertEquals("Duplicate backup entry", error.message)
        assertEquals(before, stagedDirectories())
    }

    @Test fun missingAndUndeclaredMembersAreRejected() {
        rejected(rewrite({ name, bytes -> if (name.endsWith(".db")) null else name to bytes }))
        rejected(rewrite({ name, bytes -> name to bytes }, "archives/unlisted.sqlite" to byteArrayOf(1)))
    }

    @Test fun zipTraversalAbsoluteAndUnexpectedPathsNeverBecomeFilesystemPaths() {
        for (path in listOf("../escape", "/tmp/escape", "profiles/../../escape.db", "profiles/personal.db/extra", "archives/../escape.sqlite"))
            rejected(rewrite({ name, bytes -> (if (name.endsWith(".db")) path else name) to bytes }))
    }

    @Test fun truncatedCentralDirectoryAndMissingManifestAreRejected() {
        rejected(File.createTempFile("tampered-", ".zip", context.cacheDir).apply { writeBytes(bundle.readBytes().dropLast(22).toByteArray()) })
        rejected(rewrite({ name, bytes -> if (name == "manifest.json") null else name to bytes }))
    }

    @Test fun manifestProfileIdentityAndVersionMustAgreeWithActualInventory() {
        for (field in listOf("activeProfileId", "version")) rejected(rewrite({ name, bytes ->
            name to if (name == "manifest.json") JSONObject(bytes.toString(Charsets.UTF_8)).also {
                if (field == "version") it.put(field, 999) else it.put(field, "missing")
            }.toString().toByteArray() else bytes
        }))
    }

    @Test fun actualExpandedBytesAndEntryCountAreBoundedWithNoPartialFilesLeft() {
        val before = stagedDirectories()
        assertThrows(Exception::class.java) { opened(bytes = 65537).close() }
        assertThrows(Exception::class.java) { opened(count = 1).close() }
        assertEquals(before, stagedDirectories())
    }
}
