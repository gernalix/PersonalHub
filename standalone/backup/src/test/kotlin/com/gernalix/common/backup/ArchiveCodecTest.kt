package com.gernalix.common.backup

import com.gernalix.common.storage.Capture
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArchiveCodecTest {
    @get:Rule val folder = TemporaryFolder()

    private fun archive(): Pair<Capture, File> {
        val files = List(3) { index ->
            folder.newFile(UUID.randomUUID().toString() + ".sqlite").apply {
                writeBytes(ByteArray(1024 * (index + 1)) { it.toByte() })
            }
        }
        val snapshot = Capture(files[1].nameWithoutExtension, "test-revision", files)
        val zip = folder.newFile("test.bundle.zip")
        ArchiveCodec.encode("sample.product", snapshot, zip)
        return snapshot to zip
    }

    @Test fun everyProfileAndTheActiveSelectionRoundTrip() {
        val (snapshot, archive) = archive()
        val decoded = ArchiveCodec.decode("sample.product", archive, folder.newFolder())
        assertEquals(snapshot.active, decoded.active)
        assertEquals(snapshot.files.size, decoded.profiles.size)
        snapshot.files.forEach { file ->
            val extracted = decoded.profiles.getValue(file.nameWithoutExtension)
            assertArrayEquals(file.readBytes(), extracted.readBytes())
        }
    }

    @Test fun manifestRequiresIntegerMilliseconds() {
        val start = System.currentTimeMillis()
        val (_, original) = archive()
        val end = System.currentTimeMillis()
        for (replacement in listOf("2026-12-26T14:00:00Z", "123", 1350.5)) {
            val altered = folder.newFile()
            ZipFile(original).use { input ->
                ZipOutputStream(altered.outputStream()).use { output ->
                    input.entries().asSequence().forEach { entry ->
                        val bytes = input.getInputStream(entry).use { it.readBytes() }
                        output.putNextEntry(ZipEntry(entry.name))
                        if (entry.name == "manifest.json") {
                            val metadata = JSONObject(String(bytes, Charsets.UTF_8))
                            assertTrue(metadata.get("createdAtMs") is Long)
                            assertTrue(metadata.getLong("createdAtMs") in start..end)
                            output.write(metadata.put("createdAtMs", replacement).toString().toByteArray())
                        } else output.write(bytes)
                        output.closeEntry()
                    }
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                ArchiveCodec.decode("sample.product", altered, folder.newFolder())
            }
        }
    }

    @Test fun renamingCannotTurnAnotherProductsBackupIntoThisProductsBackup() {
        val (_, archive) = archive()
        val renamed = File(archive.parentFile, "other.bundle.zip")
        assertTrue(archive.renameTo(renamed))
        val staging = folder.newFolder()
        assertThrows(IllegalArgumentException::class.java) { ArchiveCodec.decode("sample.other", renamed, staging) }
        assertEquals(0, staging.listFiles()!!.size)
    }

    @Test fun changedPayloadExtraFileAndTruncationAreRejected() {
        val (_, original) = archive()
        for (tamper in listOf("bytes", "extra", "short")) {
            val modified = folder.newFile()
            if (tamper == "short") modified.writeBytes(original.readBytes().dropLast(20).toByteArray())
            else ZipFile(original).use { input ->
                ZipOutputStream(modified.outputStream()).use { output ->
                    input.entries().asSequence().forEach { entry ->
                        val bytes = input.getInputStream(entry).use { it.readBytes() }
                        if (tamper == "bytes" && entry.name.endsWith(".sqlite")) bytes[5] = 77
                        output.putNextEntry(ZipEntry(entry.name))
                        output.write(bytes)
                        output.closeEntry()
                    }
                    if (tamper == "extra") {
                        output.putNextEntry(ZipEntry("unlisted.dat"))
                        output.write(1)
                        output.closeEntry()
                    }
                }
            }
            assertThrows(Exception::class.java) { ArchiveCodec.decode("sample.product", modified, folder.newFolder()) }
        }
    }

    @Test fun streamLimitIsEnforcedEvenWhenTheInputLengthIsUnknown() {
        val output = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveCodec.copyLimited(ByteArray(100000).inputStream(), output, 70000)
        }
        assertTrue(output.size() <= 70000)
    }
}
