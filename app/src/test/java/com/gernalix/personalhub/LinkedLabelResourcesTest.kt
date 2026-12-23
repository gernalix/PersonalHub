package com.gernalix.personalhub

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.R as TimerR
import com.gernalix.personalhub.core.hubcontext.R as HubR
import com.gernalix.personalhub.notifications.R as NotificationR
import com.gernalix.personalhub.sesso.R as EncounterR
import com.gernalix.sostanze.R as SubstanceR
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Resource collisions only surface in the assembled app, not in isolated feature tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en")
class LinkedLabelResourcesTest {
    @Test fun mergedLabelsRetainTheirOwnMeaning() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Previous value", context.getString(R.string.links_before))
        assertEquals("New value", context.getString(R.string.links_after))
        assertEquals("1 hour before", context.getString(SubstanceR.string.interaction_one_hour_before))
        assertEquals("2 hours after", context.getString(SubstanceR.string.interaction_hours_after, "2"))
        assertEquals("Group encounter", context.getString(EncounterR.string.links_encounter_group))
        assertEquals("Operation group", context.getString(R.string.links_group))
        assertEquals("Day", context.getString(HubR.string.links_weekday))
        assertEquals("Scheduled day", context.getString(SubstanceR.string.links_substance_scheduled_day))
        assertEquals("Week", context.getString(HubR.string.links_week))
        assertEquals("week", context.getString(SubstanceR.string.links_prescription_week))
        assertEquals("Planned duration", context.getString(TimerR.string.links_planned))
        assertEquals("Scheduled time", context.getString(NotificationR.string.links_reminder_scheduled_time))
    }
}
