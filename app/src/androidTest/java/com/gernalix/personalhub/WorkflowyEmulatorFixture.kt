package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.model.TimeFenceScope
import com.example.multitimetracker.model.TimeFenceTrigger
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.alerts.AlertTargetKind
import com.gernalix.personalhub.core.alerts.AlertTrigger
import com.gernalix.personalhub.core.alerts.PlaceAlertDraft
import com.gernalix.personalhub.core.alerts.PlaceAlertRepository
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.luoghi.data.PlaceRepository

/** The normal test continues to require the actual installed handler. */
internal object WorkflowyEmulatorFixture {
    const val URL = "https://workflowy.com/#/000000000001"

    fun offline(context: Context): Boolean {
        if (InstrumentationRegistry.getArguments().getString("syntheticLinks") != "true") return false
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val handler = Intent(Intent.ACTION_VIEW, Uri.parse(URL)).addCategory(Intent.CATEGORY_BROWSABLE)
            .resolveActivity(context.packageManager)
        check(handler?.packageName == context.packageName + ".test" &&
            handler.className == "com.gernalix.personalhub.OfflineLinkReceipt") {
            "Offline link receiver required"
        }
        check(DatabaseStartupGate.status(context).ready)
        return true
    }

    fun received(context: Context, device: UiDevice, offline: Boolean): Boolean {
        val selector = if (offline) By.pkg(context.packageName + ".test").text("PH synthetic node received")
            else By.pkg("com.workflowy.android")
        return device.wait(Until.hasObject(selector), 15_000)
    }

    fun timer(context: Context, id: Long): HubEntityRef {
        check(offline(context))
        updateWorkflowyRandomQaRules(context) { rules ->
            rules + TimeFenceRule(id = id, message = "QA link", trigger = TimeFenceTrigger.ON_START,
                scope = TimeFenceScope.ALWAYS, tagIds = emptySet())
        }
        return HubEntityRef("timer", "alert",
            CanonicalIdentityCapsule(context).canonicalId("snapshot.timeFenceRules", id))
    }

    suspend fun place(context: Context): HubEntityRef {
        check(offline(context))
        val id = PlaceRepository(context).savePlace(null, "QA link", null, 55.0, 12.0, 50.0, null, "QA")
        val rule = PlaceAlertRepository(context).create(
            PlaceAlertDraft("QA link", AlertTrigger.PLACE_CHECK_IN, AlertTargetKind.ENTITY, placeId = id))
        return HubEntityRef("places", "alert", CanonicalIdentityCapsule(context).canonicalId("alert_rules", rule))
    }
}
