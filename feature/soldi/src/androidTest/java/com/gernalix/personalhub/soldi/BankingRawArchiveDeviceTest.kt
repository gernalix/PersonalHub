package com.gernalix.personalhub.soldi

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class BankingRawArchiveDeviceTest {
    @Test fun interruptedArchiveSyncPersistsBothSourceIdentitiesAndExportsPlaintext() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        check(android.os.Build.MODEL.contains("sdk", ignoreCase = true) && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.packageName == "com.gernalix.personalhub.soldi.test")
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL("DELETE FROM hub_preferences WHERE namespace LIKE 'soldi.banking.raw.%'")
        val store = BankingRawArchiveStore(context)
        val payload = """{"unknown_field":{"nested":[1,true,null]},"fixture":"device raw banking"}"""
        val hash = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
        fun page(seq: Long, more: Boolean) = JSONObject().apply {
            put("schema", "personalhub-banking-archive/v1")
            put("archive_id", "0123456789abcdef0123456789abcdef")
            put("next_cursor", seq); put("has_more", more)
            put("records", JSONArray().put(JSONObject().apply {
                put("seq", seq); put("bank", "Lunar")
                put("account_id", "0123456789abcdef01234567")
                put("kind", "transaction_details"); put("source_transaction_id", "synthetic-$seq")
                put("sha256", hash); put("observed_at", "2026-11-11T00:00:00Z")
                put("payload_json", payload)
            }))
        }.toString()
        val before = db.query("SELECT generation FROM hub_generation WHERE id=1").use { it.moveToFirst(); it.getLong(0) }
        var calls = 0
        assertThrows(java.io.IOException::class.java) {
            store.sync {
                if (++calls == 2) throw java.io.IOException("fixture interruption")
                page(1, true)
            }
        }
        assertEquals(1L, store.cursor().seq)
        store.sync { path -> assertTrue(path.contains("after=1&")); page(2, false) }
        assertEquals(2L, store.count())
        val after = db.query("SELECT generation FROM hub_generation WHERE id=1").use { it.moveToFirst(); it.getLong(0) }
        assertTrue(after > before)
        val backup = DatabaseVault.backupCurrent(context)
        try {
            assertTrue(backup.readBytes().copyOfRange(0, 15).contentEquals("SQLite format 3".toByteArray()))
            android.database.sqlite.SQLiteDatabase.openDatabase(backup.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { copy ->
                copy.rawQuery("SELECT json FROM hub_preferences WHERE namespace LIKE 'soldi.banking.raw.v1.%'", null).use { cursor ->
                    assertEquals(2, cursor.count)
                    while (cursor.moveToNext()) assertEquals(payload, JSONObject(cursor.getString(0)).getString("payload_json"))
                }
                copy.rawQuery("PRAGMA integrity_check", null).use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
                copy.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
            }
        } finally {
            backup.delete()
            db.execSQL("DELETE FROM hub_preferences WHERE namespace LIKE 'soldi.banking.raw.%'")
        }
    }
}
