package com.gernalix.personalhub

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only acceptance after foreground acknowledgement, within the verified Pixel notification window. */
@RunWith(AndroidJUnit4::class)
class InstalledUpdateReadbackPixelTest {
    @Test fun installedVersionHasOneSharedSemanticUpdateAndCompatibleLiveDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "com.gernalix.personalhub")
        check(Build.MODEL.replace(' ','_').equals("Pixel_8a",true)) { "Physical Pixel 8a required" }
        check(Build.HARDWARE !in setOf("goldfish","ranchu") && !Build.MODEL.contains("sdk",true))
        val version = context.packageManager.getPackageInfo(context.packageName,0).longVersionCode
        val prefs = context.getSharedPreferences("app-update-acknowledgement",0)
        assertEquals("Foreground update must be observed",version,prefs.getLong("observed-version",0))
        assertEquals("Update prompt must be acknowledged",version,prefs.getLong("acknowledged-version",0))
        val expected = JSONObject(context.assets.open("com.gernalix.personalhub.core.database.PersonalHubDatabase/27.json").bufferedReader().use { it.readText() }).getJSONObject("database").getString("identityHash")
        SQLiteDatabase.openDatabase(context.getDatabasePath("personalhub.db").path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(27,db.version)
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42",null).use { c -> assertTrue(c.moveToFirst());assertEquals(expected,c.getString(0)) }
            db.rawQuery("SELECT count(*) FROM mutation_events WHERE event_type='app.version.updated' AND entity_id=?",arrayOf(version.toString())).use { c ->
                assertTrue(c.moveToFirst());assertEquals("Exactly one shared Audit/History fact",1,c.getInt(0))
            }
            db.rawQuery("SELECT module,entity_type,actor_type,actor_source,after_json FROM mutation_events WHERE event_type='app.version.updated' AND entity_id=?",arrayOf(version.toString())).use { c ->
                assertTrue(c.moveToFirst());assertEquals("settings",c.getString(0));assertEquals("app_version",c.getString(1))
                assertEquals("system",c.getString(2));assertEquals("package-update",c.getString(3));assertEquals(version,JSONObject(c.getString(4)).getLong("version"))
            }
            db.rawQuery("PRAGMA foreign_key_check",null).use { c -> assertFalse(c.moveToFirst()) }
        }
    }
}
