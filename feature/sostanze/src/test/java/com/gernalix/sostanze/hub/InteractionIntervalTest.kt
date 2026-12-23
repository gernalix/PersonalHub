package com.gernalix.sostanze.hub

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.hubcontext.HubValueBuilder
import com.gernalix.personalhub.core.hubcontext.HubValueRecord
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class InteractionIntervalTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun labelAndIdentityIncludeTheDirectionEvenForMatchingDurations() {
        val before = requireNotNull(interactionInterval(context, 1.0, before = true))
        val after = requireNotNull(interactionInterval(context, 1.0, before = false))
        assertEquals("1 hour before", before.label)
        assertEquals("1 hour after", after.label)
        assertEquals("2 hours after", interactionInterval(context, 2.0, false)?.label)
        assertEquals("1.5 hours before", interactionInterval(context, 1.5, true)?.label)
        assertEquals("0 hours after", interactionInterval(context, 0.0, false)?.label)
        assertNotEquals(before.key, after.key)
        val index = HubValueBuilder().apply {
            record(HubValueRecord(substanceRef("interaction_rule", 1), "Morning"), listOf(before, after))
            record(HubValueRecord(substanceRef("interaction_rule", 2), "Evening"), listOf(after))
        }.build()
        assertFalse(index.repeated(before))
        assertTrue(index.repeated(after))
        assertEquals("1 mg", doseValue(substanceRef("substance", 1), 1.0, "mg")?.label)
    }

    @Test fun invalidHoursAreNotDisplayedAsAWindow() {
        for (invalid in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertNull(interactionInterval(context, invalid, before = true))
            assertNull(interactionInterval(context, invalid, before = false))
        }
    }
}
