package com.gernalix.personalhub

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Existing Timer queues are retained by Room. No remote sync service is installed. */
@RunWith(AndroidJUnit4::class)
class LegacyTimerSyncPersistenceDeviceTest {
    @TableProbe("sync_meta", "sync_queue", "sync_shadow")
    @Test fun legacyTimerRevisionQueueAndShadowSurviveReopen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "com.gernalix.personalhub.qa")
        val name = "qa-timer-legacy-${UUID.randomUUID()}.db"
        val marker = UUID.randomUUID().toString()
        val payload = """{"sync_id":"$marker","deleted_at_ms":null}"""
        try {
            repeat(2) { pass ->
                val owner = PersonalHubDatabase.openTemporary(context, name)
                try {
                    val db = owner.openHelper.writableDatabase
                    if (pass == 0) {
                        db.beginTransaction()
                        try {
                            db.execSQL("INSERT OR REPLACE INTO sync_meta(`key`,long_value) VALUES('revision',7)")
                            db.execSQL("INSERT INTO sync_queue(sync_id,row_json,revision,created_at_ms) VALUES(?,?,7,1)",
                                arrayOf(marker, payload))
                            db.execSQL("INSERT INTO sync_shadow(sync_id,fingerprint,row_json) VALUES(?,?,?)",
                                arrayOf(marker, marker, payload))
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                    }
                    db.query("SELECT long_value FROM sync_meta WHERE `key`='revision'").use {
                        assertEquals(1, it.count)
                        check(it.moveToFirst())
                        assertEquals(7L, it.getLong(0))
                    }
                    db.query("SELECT q.revision,q.attempt_count,q.row_json,s.row_json,s.fingerprint " +
                        "FROM sync_queue q JOIN sync_shadow s ON s.sync_id=q.sync_id WHERE q.sync_id=?",
                        arrayOf(marker)).use {
                        assertEquals(1, it.count)
                        check(it.moveToFirst())
                        assertEquals(7L, it.getLong(0))
                        assertEquals(0, it.getInt(1))
                        assertEquals(payload, it.getString(2))
                        assertEquals(payload, it.getString(3))
                        assertEquals(marker, it.getString(4))
                    }
                } finally { owner.close() }
            }
        } finally { context.deleteDatabase(name) }
    }
}
