package com.gernalix.luoghi.capsules.geofence

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GeofenceDiagnosticJournalTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val profile get() = DatabaseProfiles.activeProfileId(context)
    private val now = 1_800_000_000_000L
    private val journal = GeofenceDiagnosticJournal

    @Before fun setup() {
        journal.resetCacheForTests()
        File(context.noBackupFilesDir, "places-geofence-diagnostics").deleteRecursively()
    }
    @After fun cleanup() = setup()

    private fun page(kind: String, from: Long = 0L, to: Long = now + 100_000L,
        q: String? = null, before: String? = null, limit: Int = 50, current: Long = now + 100_000L) =
        journal.page(context, profile, kind, from, to, q, before, limit, current)

    private fun coverage(state: String, acknowledged: Boolean, place: String) = JSONObject()
        .put("state", state).put("acknowledged", acknowledged)
        .put("selected", JSONArray(listOf(JSONObject().put("place_uuid", place).put("place_name", "Fixture $place"))))

    @Test fun coldArrivalRequiresTheLatestRegistrationToBeAcknowledgedAndRetained() {
        assertTrue(journal.append(context, profile, "coverage", coverage("ACK_LIMITED", true, "a"), now))
        journal.resetCacheForTests()
        assertEquals("a", journal.latestAcknowledgedCoverage(context, profile, now + 60_000)
            ?.getJSONArray("selected")?.getJSONObject(0)?.getString("place_uuid"))
        assertNull(journal.latestAcknowledgedCoverage(context, "another-profile", now))
        assertNull(journal.latestAcknowledgedCoverage(context, profile, now + journal.RETENTION_MS + 1))
        assertTrue(journal.append(context, profile, "coverage", coverage("ATTEMPT", false, "b"), now + 90_000))
        journal.resetCacheForTests()
        assertNull(journal.latestAcknowledgedCoverage(context, profile, now + 100_000))
    }

    @Test fun coverageSurvivesProcessRestartWithBaselineAndUnknownAfterFailure() {
        assertTrue(journal.append(context, profile, "coverage", coverage("ACK_REGISTERED", true, "a"), now))
        assertTrue(journal.append(context, profile, "coverage", coverage("ATTEMPT", false, "b"), now + 5_000))
        assertTrue(journal.append(context, profile, "coverage", coverage("UNKNOWN", false, "b"), now + 6_000))
        journal.resetCacheForTests()
        val result = page("coverage", from = now + 4_000)
        assertTrue(result.getJSONObject("coverage_before_range").getBoolean("acknowledged"))
        assertEquals("a", result.getJSONObject("coverage_before_range").getJSONArray("selected").getJSONObject(0).getString("place_uuid"))
        val rows = result.getJSONArray("rows")
        assertEquals(2, rows.length())
        assertEquals("UNKNOWN", rows.getJSONObject(0).getString("state"))
        assertFalse(rows.getJSONObject(0).getBoolean("acknowledged"))
        assertEquals("ATTEMPT", rows.getJSONObject(1).getString("state"))
    }

    @Test fun coverageDeduplicatesAndPagesWithoutRepeatingRecords() {
        journal.coverage(context, profile, coverage("ACK_REGISTERED", true, "a"))
        journal.coverage(context, profile, coverage("ACK_REGISTERED", true, "a"))
        journal.coverage(context, profile, coverage("ACK_REGISTERED", true, "b"))
        val clock = System.currentTimeMillis() + 1_000L
        val first = page("coverage", to = clock, current = clock, limit = 1)
        assertEquals("b", first.getJSONArray("rows").getJSONObject(0).getJSONArray("selected").getJSONObject(0).getString("place_uuid"))
        val second = page("coverage", to = clock, current = clock, before = first.getString("next_before"), limit = 1)
        assertEquals("a", second.getJSONArray("rows").getJSONObject(0).getJSONArray("selected").getJSONObject(0).getString("place_uuid"))
        assertTrue(second.isNull("next_before"))
        assertEquals(1, page("coverage", to = clock, current = clock, q = "Fixture b").getJSONArray("rows").length())
    }

    @Test fun retentionAndProfileIsolation() {
        assertTrue(journal.append(context, profile, "coverage", coverage("ACK_REGISTERED", true, "expired"), now - journal.RETENTION_MS - 1))
        assertTrue(journal.append(context, profile, "coverage", coverage("ACK_REGISTERED", true, "current"), now))
        assertTrue(journal.append(context, "other-profile", "coverage", coverage("ACK_REGISTERED", true, "private-other"), now))
        journal.resetCacheForTests()
        val rows = page("coverage").getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals("current", rows.getJSONObject(0).getJSONArray("selected").getJSONObject(0).getString("place_uuid"))
        assertThrows(IllegalStateException::class.java) {
            journal.page(context, "other-profile", "coverage", 0, now, null, null, 10, now)
        }
    }

    @Test fun notificationDistinguishesYesNoIgnoredDismissedCancellationAndFailedPost() {
        val deadline = now + 30_000L
        fun event(name: String, kind: String, time: Long, extra: JSONObject = JSONObject()) {
            val row = JSONObject(extra.toString()).put("prompt_key", name).put("event", kind)
                .put("event_at_ms", time).put("place_name", name).put("place_uuid", name)
                .put("prompt_type", "CHECK_IN").put("detected_at_ms", now - 7_000L).put("expires_at_ms", deadline)
            assertTrue(journal.append(context, profile, "notification", row, time))
        }
        for (name in listOf("yes", "no", "ignore", "dismiss", "cancel", "failed", "unconfirmed", "late")) {
            event(name, "POST_ATTEMPT", now)
            if (name != "failed" && name != "unconfirmed") event(name, "POSTED", now + 1_000)
        }
        event("yes", "RESPONSE", now + 2_000, JSONObject().put("answer", "YES").put("applied", true))
        event("no", "RESPONSE", now + 2_000, JSONObject().put("answer", "NO").put("applied", true))
        event("dismiss", "DISMISSED", now + 3_000)
        event("dismiss", "CANCELLED", now + 4_000)
        event("cancel", "CANCELLED", now + 5_000)
        event("failed", "POST_FAILED", now + 1_000)
        event("late", "RESPONSE", deadline + 1_000, JSONObject().put("answer", "YES").put("applied", false))
        journal.resetCacheForTests()
        val rows = page("notification").getJSONArray("rows")
        val statuses = (0 until rows.length()).associate { i -> rows.getJSONObject(i).let { it.getString("place_name") to it } }
        assertEquals(mapOf("yes" to "YES", "no" to "NO", "ignore" to "IGNORED", "dismiss" to "DISMISSED",
            "cancel" to "CANCELLED", "failed" to "POST_FAILED", "unconfirmed" to "POST_UNCONFIRMED", "late" to "IGNORED"),
            statuses.mapValues { it.value.getString("status") })
        assertEquals(8_000L, statuses.getValue("yes").getLong("notification_latency_ms"))
        assertEquals(deadline, statuses.getValue("ignore").getLong("resolved_at_ms"))
        assertEquals("YES", statuses.getValue("late").getString("last_answer"))
        assertFalse(statuses.getValue("late").getBoolean("answer_applied"))
        assertEquals("PENDING", page("notification", q = "ignore", current = now + 10_000).getJSONArray("rows").getJSONObject(0).getString("status"))
    }
}
