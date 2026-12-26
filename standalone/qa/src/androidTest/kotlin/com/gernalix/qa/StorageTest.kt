package com.gernalix.qa

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.common.storage.ProductSchema
import com.gernalix.common.storage.ProfileStore
import com.gernalix.common.storage.ProfileDocuments
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val testContext: Context = ApplicationProvider.getApplicationContext()
    private fun isolated(id: String) = object : ContextWrapper(testContext) {
        val root = File(testContext.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        override fun getPackageName() = id
        override fun getNoBackupFilesDir() = root
    }
    private val schema = object : ProductSchema {
        override val version = 3
        override fun create(database: SQLiteDatabase) { database.execSQL("CREATE TABLE sample(value INTEGER NOT NULL)") }
        override fun validate(database: SQLiteDatabase) {
            database.rawQuery("SELECT * FROM sample WHERE value<0", null).use { require(!it.moveToFirst()) }
        }
    }

    @Test fun transactionsProfileIsolationAndReversibleRestore() {
        val context = isolated("sample.one")
        var changes = 0
        val vault = ProfileStore(context, schema) { changes++ }
        val first = vault.profiles().active
        val revision = vault.revision()
        assertThrows(IllegalStateException::class.java) {
            vault.change(first.id, "Failed write") { execSQL("INSERT INTO sample VALUES (99)"); error("Rollback") }
        }
        assertEquals(revision, vault.revision())
        assertTrue(vault.history(first.id).isEmpty())
        assertEquals(0, changes)
        vault.change(first.id, "One change") { execSQL("INSERT INTO sample VALUES (42)") }
        assertNotEquals(revision, vault.revision())
        assertEquals(1, changes)
        fun values(id: String) = vault.read(id) {
            rawQuery("SELECT value FROM sample", null).use { rows -> buildList { while (rows.moveToNext()) add(rows.getInt(0)) } }
        }
        val other = vault.create("Blank")
        val copy = vault.create("Duplicate", cloneActive = true)
        assertThrows(IllegalArgumentException::class.java) { vault.create("BLANK") }
        assertThrows(IllegalArgumentException::class.java) { vault.removeInactive(first.id) }
        vault.switchTo(other.id)
        assertTrue(values(other.id).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { values(first.id) }
        vault.switchTo(copy.id)
        assertEquals(listOf(42), values(copy.id))
        vault.rename(first.id, "Renamed")
        val before = vault.profiles()
        val snapshot = vault.capture(context.root)
        vault.removeInactive(first.id)
        assertTrue(vault.profiles().canUndoReplacement)
        vault.undoReplacement()
        assertEquals(before.all, vault.profiles().all)
        vault.create("Later")
        vault.replaceAll(snapshot.active, snapshot.files, copy.id)
        assertEquals(before.all, vault.profiles().all)
        val reopened = ProfileStore(context, schema) {}
        assertEquals(vault.profiles(), reopened.profiles())
        reopened.undoReplacement()
        assertEquals(4, reopened.profiles().all.size)
    }

    @Test fun foreignProductInvalidSchemaAndCorruptInputsLeaveProfilesIntact() {
        val a = isolated("sample.first")
        val one = ProfileStore(a, schema) {}
        val two = ProfileStore(isolated("sample.second"), schema) {}
        val before = two.profiles()
        val file = one.capture(a.root).files.single()
        assertThrows(Exception::class.java) { two.importProfile(file, false, before.active.id) }
        val active = one.profiles().active
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TABLE extra(value INTEGER)")
        }
        assertThrows(Exception::class.java) { one.importProfile(file, true, active.id) }
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(Exception::class.java) { one.replaceAll(active.id, listOf(file), active.id) }
        assertEquals(active, one.profiles().active)
        assertEquals(before, two.profiles())
    }

    @Test fun repeatedHistoryImportIsANoOpAndPagesHaveNoGaps() {
        val ctx = isolated("sample.history")
        val store = ProfileStore(ctx, schema) {}
        val active = store.profiles().active.id
        val before = store.capture(File(ctx.root, "before").apply { mkdir() })
        // A single transaction creates a page boundary with equal timestamps.
        store.change(active, "Batch") {
            repeat(102) { i ->
                execSQL("INSERT INTO local_history VALUES (?,?,?)",
                    arrayOf<Any>(UUID.randomUUID().toString(), 5000L, "Change " + i + " 100%_"))
            }
        }
        val first = store.history(active)
        val second = store.history(active, first.last())
        val third = store.history(active, second.last())
        assertEquals(listOf(50, 50, 3), listOf(first.size, second.size, third.size))
        assertEquals(103, (first + second + third).map { it.id }.toSet().size)
        assertEquals(1, store.history(active, query = "cHANGE 17 ").size)
        assertTrue(store.history(active, query = "_%").isEmpty())
        val latest = store.capture(File(ctx.root, "latest").apply { mkdir() })
        store.importProfile(before.files.single(), true, active)
        assertTrue(store.history(active).isEmpty())
        assertEquals(103, store.mergeHistory(latest.files.single(), active))
        val revision = store.revision()
        assertEquals(0, store.mergeHistory(latest.files.single(), active))
        assertEquals(revision, store.revision())
        assertEquals(1, store.history(active, query = "history imported").size)
    }

    @Test fun backupKeepsTheCapturedGenerationWhenAWriteFollows() {
        val ctx = isolated("sample.generation")
        val store = ProfileStore(ctx, schema) {}
        val active = store.profiles().active.id
        val capture = store.capture(ctx.root)
        store.change(active, "After snapshot") { execSQL("INSERT INTO sample VALUES (42)") }
        assertNotEquals(capture.revision, store.revision())
        assertThrows(IllegalArgumentException::class.java) {
            store.importProfile(capture.files.single(), true, active, capture.revision)
        }
        assertEquals("After snapshot", store.history(active).single().description)
        store.importProfile(capture.files.single(), true, active)
        assertTrue(store.history(active).isEmpty())
        store.undoReplacement()
        assertEquals("After snapshot", store.history(active).single().description)
    }

    @Test fun anInterruptedFirstOpenAdoptsOnlyItsRecordedEmptyDatabase() {
        val ctx = isolated("sample.bootstrap")
        val initial = ProfileStore(ctx, schema) {}.profiles()
        val directory = File(ctx.root, "local-data")
        val index = File(directory, "index.json")
        val marker = File(directory, "first-profile.json")
        val layout = org.json.JSONObject(index.readText()).getJSONObject("now")
        marker.writeText(layout.toString())
        assertTrue(index.delete())
        val reopened = ProfileStore(ctx, schema) {}
        assertEquals(initial, reopened.profiles())
        assertFalse(marker.exists())
        assertTrue(index.delete())
        assertThrows(IllegalStateException::class.java) { ProfileStore(ctx, schema) {}.profiles() }
        assertEquals(1, directory.listFiles()!!.count { it.extension == "sqlite" })
    }

    @Test fun detachedAttachmentsAreOwnedInspectedAndReversible() {
        val ctx = isolated("sample.attachments")
        val store = ProfileStore(ctx, schema) {}
        val active = store.profiles().active.id
        val data = ByteArray(2300000) { (it * 13).toByte() }
        val doc = store.change(active, "Attachment") {
            ProfileDocuments.add(this, "example.bin", "application/octet-stream", data.inputStream())
        }
        val revision = store.revision()
        assertThrows(IllegalArgumentException::class.java) {
            store.change(active, "Invalid name") {
                ProfileDocuments.add(this, "../outside", "text/plain", data.inputStream())
            }
        }
        assertEquals(revision, store.revision())
        val detached = store.capture(ctx.root).files.single()
        SQLiteDatabase.openDatabase(detached.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE local_document_parts SET content=zeroblob(length(content)) WHERE part=1")
        }
        assertThrows(Exception::class.java) { store.importProfile(detached, true, active) }
        assertEquals(revision, store.revision())
        store.read(active) {
            val (item, output) = ProfileDocuments.extract(this, doc.id, ctx.root)
            assertEquals(doc, item)
            assertArrayEquals(data, output.readBytes())
            output.delete()
        }
        store.change(active, "Remove attachment") { ProfileDocuments.remove(this, doc.id) }
        store.read(active) {
            rawQuery("SELECT COUNT(*) FROM local_document_parts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        }
    }

    @Test fun deletingAnAttachmentDoesNotLeaveItsContentsInTheNextSqliteExport() {
        val ctx = isolated("sample.deletion")
        val store = ProfileStore(ctx, schema) {}
        val active = store.profiles().active.id
        val uniqueText = "example-deleted-" + UUID.randomUUID()
        val contents = uniqueText.repeat(8200).encodeToByteArray()
        val doc = store.change(active, "Added sample") {
            ProfileDocuments.add(this, "example.txt", "text/plain", contents.inputStream())
        }
        fun export(label: String): String {
            val capture = store.capture(File(ctx.root, label).apply { mkdirs() }).files.single()
            return String(capture.readBytes(), Charsets.ISO_8859_1)
        }
        assertTrue(export("before").contains(uniqueText))
        store.change(active, "Removed sample") { ProfileDocuments.remove(this, doc.id) }
        assertFalse(export("after").contains(uniqueText))
    }

    @Test fun timestampsUseIntegerEpochMillisecondsAndRejectIncompatibleDefinitions() {
        val ctx = isolated("sample.time")
        val store = ProfileStore(ctx, schema) {}
        val active = store.profiles().active.id
        val earliest = System.currentTimeMillis()
        store.change(active, "Time check") { execSQL("INSERT INTO sample VALUES (1)") }
        val recorded = store.history(active).single().timestampMs
        assertTrue(recorded in earliest..System.currentTimeMillis())
        store.read(active) {
            rawQuery("SELECT typeof(recorded_at_ms),recorded_at_ms FROM local_history", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("integer", it.getString(0))
                assertEquals(recorded, it.getLong(1))
            }
        }
        assertThrows(Exception::class.java) {
            store.change(active, "Text is invalid") {
                execSQL("UPDATE local_history SET recorded_at_ms='2026-12-27T00:00:00Z'")
            }
        }
        val timed = object : ProductSchema {
            override val version = 1
            override fun create(database: SQLiteDatabase) {
                database.execSQL("CREATE TABLE sample(sent_at_ms INTEGER)")
            }
            override fun validate(database: SQLiteDatabase) = Unit
        }
        val events = ProfileStore(isolated("sample.events"), timed) {}
        val owner = events.profiles().active.id
        events.change(owner, "Valid instants") {
            execSQL("INSERT INTO sample VALUES (NULL),(-1),(0),(4102444800123)")
        }
        val version = events.revision()
        for (statement in listOf(
            "INSERT INTO sample VALUES ('2026-01-02')",
            "UPDATE sample SET sent_at_ms=1710000000000.5",
        )) {
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                events.change(owner, "Invalid instant") { execSQL(statement) }
            }
            assertEquals(version, events.revision())
        }
        for (declaration in listOf("sent_at_ms TEXT", "recorded_at DATETIME", "created_at_s INTEGER", "timestamp REAL")) {
            val invalid = object : ProductSchema {
                override val version = 1
                override fun create(database: SQLiteDatabase) { database.execSQL("CREATE TABLE sample($declaration)") }
                override fun validate(database: SQLiteDatabase) = Unit
            }
            assertThrows(IllegalArgumentException::class.java) {
                ProfileStore(isolated("sample.invalid"), invalid) {}.profiles()
            }
        }
    }
}
