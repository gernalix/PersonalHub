package com.gernalix.qa

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.common.storage.ProductSchema
import com.gernalix.common.storage.ProfileStore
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
}
