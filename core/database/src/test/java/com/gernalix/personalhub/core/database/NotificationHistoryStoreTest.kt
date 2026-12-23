package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryEvent
import com.gernalix.personalhub.core.database.capsules.notificationhistory.NotificationHistoryStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationHistoryStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Before fun setup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE).edit().clear().commit()
    }
    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun installedHistoryIsAdditiveCorrelatedExportDirtyAndNotUndoableDomainData() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        fun scalar(sql: String): Long = db.query(sql).use { it.moveToFirst(); it.getLong(0) }
        assertEquals(30L, scalar("PRAGMA user_version"))
        val before = scalar("SELECT generation FROM hub_generation WHERE id=1")
        val item = NotificationHistoryEvent(
            "personal", "fixture-token", "POST_ATTEMPT", 100, 7, "fixture", "places_geofence",
            "places", "Synthetic", "Only fixture content", 100, 95, "places/place", "fixture-place")
        NotificationHistoryStore.append(db, item)
        NotificationHistoryStore.append(db, item.copy(event = "POST_SUBMITTED", occurredAt = 101, title = null, message = null))
        assertEquals(2L, scalar("SELECT count(*) FROM notification_history WHERE emission_id='fixture-token'"))
        assertEquals(1L, scalar("SELECT count(*) FROM notification_history WHERE title='Synthetic'"))
        assertEquals(before + 2, scalar("SELECT generation FROM hub_generation WHERE id=1"))
        assertEquals(0L, scalar("SELECT count(*) FROM hub_local_changes WHERE table_name='notification_history'"))
        PersonalHubDatabase.resetForTests()
        val reopened = PersonalHubDatabase.get(context).openHelper.writableDatabase
        reopened.query("SELECT event,occurred_at,scheduled_at,entity_id FROM notification_history ORDER BY occurred_at").use {
            assertTrue(it.moveToNext()); assertEquals("POST_ATTEMPT", it.getString(0))
            assertEquals(95L,it.getLong(2)); assertEquals("fixture-place",it.getString(3))
            assertTrue(it.moveToNext()); assertEquals("POST_SUBMITTED",it.getString(0))
            assertFalse(it.moveToNext())
        }
    }

    @Test fun oldManifestRepairsMissingRuntimeTableWithoutChangingRoomVersionOrDomainRows() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('fixture-account','Synthetic','DKK','0',1,1)")
        db.execSQL("DROP TABLE notification_history")
        PersonalHubDatabase.resetForTests()
        val repaired = PersonalHubDatabase.get(context).openHelper.writableDatabase
        repaired.query("SELECT count(*) FROM notification_history").use {
            assertTrue(it.moveToFirst()); assertEquals(0L,it.getLong(0))
        }
        repaired.query("SELECT name FROM finance_accounts WHERE id='fixture-account'").use {
            assertTrue(it.moveToFirst()); assertEquals("Synthetic",it.getString(0))
        }
    }
}
