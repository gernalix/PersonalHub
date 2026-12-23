package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
class ReminderValuesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun init() { DatabaseGate.resume(); cleanup() }
    @After fun cleanup() { PersonalHubDatabase.closeInstance(); context.deleteDatabase(PersonalHubDatabase.DB_NAME) }

    @Test fun callbacksAndReusedNotificationIdsDoNotInflateCountsOrStealTitles() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        fun event(id: String, kind: String, title: String?, time: Long, planned: Long?) {
            db.execSQL("""INSERT INTO notification_history(event_id,emission_id,event,occurred_at,notification_id,module,title,
                message,channel,scheduled_at) VALUES(?,?,?,?,7,'timer',?,?,'timer_alerts',?)""",
                arrayOf<Any?>(id+kind,id,kind,time,title,title?.plus(" details"),planned))
        }
        val now = 1763841600000L
        event("a","POST_ATTEMPT","Review notes",now,now-30000)
        event("a","POST_SUBMITTED",null,now+100,null)
        event("a","CLICKED",null,now+50000,null)
        event("b","POST_SUBMITTED","Open agenda",now+1000,null)
        event("c","POST_ATTEMPT","Blocked",now-10000,null)
        val rows = reminders(context)
        assertEquals(listOf("Open agenda","Review notes"),rows.map { it.record.title })
        assertEquals("Review notes details",rows.last().record.detail)
        assertEquals("30s",rows.last().values.single { it.field=="notification.delay" }.label)
        assertEquals(3,rows.last().values.count { it.field=="notification.event" })
        assertFalse(rows.first().values.any { it.field=="notification.delay" || it.field=="notification.time" })
    }
}
