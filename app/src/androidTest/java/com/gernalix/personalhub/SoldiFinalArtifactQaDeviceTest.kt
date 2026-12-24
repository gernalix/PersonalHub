package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** SDK/UI-only acceptance: survives app R8 without referencing any app implementation API.
 * The real package is permitted ONLY on an emulator; physical-only guards elsewhere remain intact.
 */
@RunWith(AndroidJUnit4::class)
class SoldiFinalArtifactQaDeviceTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun node(text: String): UiObject2 {
        device.waitForIdle(500)
        return requireNotNull(device.wait(Until.findObject(By.text(text)),20_000)) { "Expected UI control missing" }
    }
    private fun fill(label: String, value: String) {
        if (!device.wait(Until.hasObject(By.text(label)),2_000) && device.hasObject(By.scrollable(true))) {
            UiScrollable(UiSelector().scrollable(true)).scrollTextIntoView(label)
        }
        var field: UiObject2? = node(label)
        repeat(6) {
            if (field?.className == "android.widget.EditText") return@repeat
            field = field?.parent
        }
        check(field?.className == "android.widget.EditText") { "Expected editable field missing" }
        field!!.clear()
        device.waitForIdle(500)
        field!!.text = value
        device.waitForIdle(500)
    }
    private fun home(context: Context) {
        context.startActivity(requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        if (device.wait(Until.hasObject(By.textContains("App updated to v")), 2_000)) node("OK").click()
        check(device.wait(Until.hasObject(By.textStartsWith("PersonalHub")),20_000)) { "Home did not become visible" }
        node("Finance").click()
        node("Transazioni")
    }

    @Test fun immutableMinifiedArtifactShowsLinesAndPlainCard() {
        Configurator.getInstance().waitForIdleTimeout = 500
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in setOf("goldfish", "ranchu")) { "Emulator required" }
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub(?:\\.qa[0-9]*)?")))
        val marker = "Final artifact QA ${UUID.randomUUID().toString().take(8)}"
        val id = UUID.randomUUID().toString()
        val transactionUuid = UUID.randomUUID().toString()
        home(context)
        device.pressHome()
        val file = context.getDatabasePath("personalhub.db")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // Use the packaged Room schema, without linking against any class R8 may remove.
            val schemas = "com.gernalix.personalhub.core.database.PersonalHubDatabase"
            val latest = requireNotNull(context.assets.list(schemas))
                .mapNotNull { it.removeSuffix(".json").toIntOrNull() }.max()
            assertEquals(latest, db.version)
            val identity = context.assets.open("$schemas/$latest.json").bufferedReader().use {
                org.json.JSONObject(it.readText()).getJSONObject("database").getString("identityHash")
            }
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(identity, it.getString(0))
            }
            // Only fixtures from these two emulator suites; never erase arbitrary cards.
            db.execSQL("DELETE FROM finance_cards WHERE name LIKE 'Final artifact QA %' OR name LIKE 'Soldi QA %'")
            db.rawQuery("SELECT count(*) FROM finance_cards", null).use { c -> c.moveToFirst();assertEquals("Disposable card fixture required",0,c.getInt(0)) }
            val now = System.currentTimeMillis()
            db.beginTransaction()
            try {
                db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES(?,?,'DKK','100',0,1)",arrayOf(id,marker))
                db.execSQL("INSERT INTO finance_titles(name,canonical_id) VALUES(?,'')",arrayOf(marker))
                val title = db.rawQuery("SELECT id FROM finance_titles WHERE name=?",arrayOf(marker)).use { c -> c.moveToFirst();c.getLong(0) }
                db.execSQL("INSERT INTO finance_transactions(accountId,uuid,titleId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt) VALUES(?,?,?,'-12.5','DKK',1,'',?,?,?)",arrayOf<Any>(id,transactionUuid,title,now,now,now))
                val transaction = db.rawQuery("SELECT id FROM finance_transactions WHERE uuid=?",arrayOf(transactionUuid)).use { c -> c.moveToFirst();c.getLong(0) }
                for ((name,qty,price) in listOf(Triple("Final QA milk","2","3"),Triple("Final QA bread","1","4"))) {
                    db.execSQL("INSERT INTO finance_line_items(transactionId,name,quantity,unitPrice,uuid) VALUES(?,?,?,?,?)",arrayOf<Any>(transaction,name,qty,price,UUID.randomUUID().toString()))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        home(context)
        node(marker)
        requireNotNull(device.wait(Until.findObject(By.desc("Show products")),20_000)).click()
        assertTrue(device.wait(Until.hasObject(By.textContains("Final QA milk")),10_000))
        assertTrue(device.hasObject(By.text("2")))
        assertTrue(device.hasObject(By.textContains("×")))
        node(marker).click()
        node("Edit transaction")
        device.pressBack()
        home(context)
        node("Cards").click()
        node("Add card").click()
        fill("Card name",marker)
        fill("Expiry (MM/YYYY)","12/2030")
        val number = CharArray(16) { ('0'.code+(it+3)%10).toChar() }.concatToString()
        fill("Full number",number)
        node("Save").click()
        check(device.wait(Until.hasObject(By.textContains(number)),10_000))
        assertTrue("Card number must be visible in the list",device.hasObject(By.textContains(number)))
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT number,lastFour FROM finance_cards WHERE name=?",arrayOf(marker)).use { c ->
                assertTrue(c.moveToFirst());assertEquals(number,c.getString(0))
                assertTrue(c.getString(1)==number.takeLast(4))
            }
            db.rawQuery("PRAGMA foreign_key_check",null).use { c -> assertFalse(c.moveToFirst()) }
            // Coherent SQLite export, including WAL, without any app API that R8 could remove.
            val backup = java.io.File(context.cacheDir,"final-cards-${UUID.randomUUID()}.db")
            db.execSQL("VACUUM INTO ?",arrayOf(backup.path))
            SQLiteDatabase.openDatabase(backup.path,null,SQLiteDatabase.OPEN_READWRITE).use { readback ->
                readback.rawQuery("PRAGMA integrity_check",null).use { c -> assertTrue(c.moveToFirst());assertEquals("ok",c.getString(0)) }
                readback.rawQuery("SELECT number FROM finance_cards WHERE name=?",arrayOf(marker)).use { c -> assertTrue(c.moveToFirst());assertEquals(number,c.getString(0)) }
            }
            assertTrue("SQLite export must contain the saved card number",String(backup.readBytes(),Charsets.ISO_8859_1).contains(number))
            backup.delete()
        }
        node("Edit").click()
        val updatedNumber = number.dropLast(1) + "9"
        fill("Full number", updatedNumber)
        node("Save").click()
        check(device.wait(Until.hasObject(By.textContains(updatedNumber)),10_000))
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT number,lastFour FROM finance_cards WHERE name=?",arrayOf(marker)).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(updatedNumber,c.getString(0))
                assertEquals(updatedNumber.takeLast(4),c.getString(1))
            }
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM finance_cards WHERE name=?",arrayOf(marker))
                db.execSQL("DELETE FROM finance_line_items WHERE transactionId IN (SELECT id FROM finance_transactions WHERE uuid=?)",arrayOf(transactionUuid))
                db.execSQL("DELETE FROM finance_transactions WHERE uuid=?",arrayOf(transactionUuid))
                db.execSQL("DELETE FROM finance_accounts WHERE id=?",arrayOf(id))
                db.execSQL("DELETE FROM finance_titles WHERE name=? AND NOT EXISTS (SELECT 1 FROM finance_transactions WHERE titleId=finance_titles.id)",arrayOf(marker))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.rawQuery("PRAGMA foreign_key_check",null).use { c -> assertFalse(c.moveToFirst()) }
        }
        device.pressHome()
    }
}
