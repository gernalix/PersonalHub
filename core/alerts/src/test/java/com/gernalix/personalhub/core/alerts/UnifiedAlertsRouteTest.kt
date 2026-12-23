package com.gernalix.personalhub.core.alerts

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnifiedAlertsRouteTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun homeTimerAndPlacesUseOneAlertsRoute() {
        val home = UnifiedAlertsRoute.intent(context)
        assertEquals("com.example.multitimetracker.action.OPEN_ALERTS", home.action)
        assertEquals("/alerts", home.data?.path)
        assertEquals(context.packageName, home.`package`)
        assertEquals(UnifiedAlertsRoute.Request(UnifiedAlertsRoute.Filter.ALL),
            UnifiedAlertsRoute.parse(home))
        assertEquals(UnifiedAlertsRoute.Request(UnifiedAlertsRoute.Filter.TIMER),
            UnifiedAlertsRoute.parse(UnifiedAlertsRoute.intent(context, UnifiedAlertsRoute.Filter.TIMER)))
        assertEquals(UnifiedAlertsRoute.Request(UnifiedAlertsRoute.Filter.PLACES, "place-1"),
            UnifiedAlertsRoute.parse(UnifiedAlertsRoute.intent(context, UnifiedAlertsRoute.Filter.PLACES, "place-1")))
    }

    @Test fun legacyTimerAlertsLinksStillParse() {
        assertEquals(
            UnifiedAlertsRoute.Request(UnifiedAlertsRoute.Filter.PLACES, "place-1"),
            UnifiedAlertsRoute.parse(Intent(Intent.ACTION_VIEW, Uri.parse(
                "personalhub://module/timer?alerts=places&placeId=place-1",
            ))),
        )
    }

    @Test fun allReminderFiltersRoundTrip() {
        for (filter in UnifiedAlertsRoute.Filter.entries) {
            assertEquals(UnifiedAlertsRoute.Request(filter), UnifiedAlertsRoute.parse(UnifiedAlertsRoute.intent(context, filter)))
        }
    }

    @Test fun unrelatedTimerDeepLinksDoNotOpenAlerts() {
        assertNull(UnifiedAlertsRoute.parse(Intent(Intent.ACTION_VIEW, Uri.parse("personalhub://module/timer?sessionId=1"))))
        assertNull(UnifiedAlertsRoute.parse(Intent(Intent.ACTION_VIEW, Uri.parse("personalhub://module/places?alerts=all"))))
    }
}
