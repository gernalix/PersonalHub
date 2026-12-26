package com.gernalix.common.backup

import java.io.File
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicationTest {
    @get:Rule val temp = TemporaryFolder()

    private enum class Fault { NONE, SHORT, EXTRA, NAME, RENAME, CHANGED_AFTER_RENAME }

    private class Folder(val fault: Fault) : ExportPublisher {
        val files = linkedMapOf("unrelated" to byteArrayOf(91, 28), "earlier" to byteArrayOf(72, 10))
        inner class Entry(override val identity: String) : ExportFile {
            override val name get() = identity
            override fun delete() = files.remove(identity) != null
        }
        override fun create(name: String): ExportFile {
            val actual = if (fault == Fault.NAME) name + ".other" else name
            require(actual !in files)
            files[actual] = byteArrayOf()
            return Entry(actual)
        }
        override fun open(identity: String) = if (identity in files) Entry(identity) else null
        override fun rename(source: ExportFile, newName: String): ExportFile {
            if (fault == Fault.RENAME) error("This provider cannot rename")
            require(newName !in files)
            files[newName] = requireNotNull(files.remove(source.identity))
            if (fault == Fault.CHANGED_AFTER_RENAME) files.getValue(newName)[0] = 0
            return Entry(newName)
        }
        override fun writeFrom(source: File, target: ExportFile) {
            val bytes = source.readBytes()
            files[target.identity] = when (fault) {
                Fault.SHORT -> bytes.copyOf(bytes.size - 1)
                Fault.EXTRA -> bytes + byteArrayOf(1)
                else -> bytes
            }
        }
        override fun openRead(source: ExportFile): InputStream = files.getValue(source.identity).inputStream()
    }

    @Test fun failuresNeverReplaceAnEarlierVerifiedDocument() {
        for (fault in Fault.entries) {
            val folder = Folder(fault)
            val file = temp.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
            ProtectedBackupStage(file, BackupProtectionMode.PLAINTEXT).use { stage ->
                if (fault == Fault.NONE) {
                    val receipt = VersionedBackupPublisher.publish("sample.one", folder, stage)
                    assertTrue(receipt.name.startsWith("sample.one-copy-"))
                    assertTrue(receipt.name.endsWith(".bundle.zip"))
                    assertEquals(3L, receipt.bytes)
                    assertArrayEquals(file.readBytes(), folder.files.getValue(receipt.identity))
                } else {
                    assertThrows(Exception::class.java) { VersionedBackupPublisher.publish("sample.one", folder, stage) }
                    assertEquals(setOf("earlier", "unrelated"), folder.files.keys)
                }
                assertArrayEquals(byteArrayOf(91, 28), folder.files.getValue("unrelated"))
                assertArrayEquals(byteArrayOf(72, 10), folder.files.getValue("earlier"))
            }
            assertFalse(file.exists())
        }
    }
}
