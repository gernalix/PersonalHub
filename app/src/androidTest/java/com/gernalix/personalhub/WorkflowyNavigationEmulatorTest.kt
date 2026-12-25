package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.workflowysync.WorkflowyProjection
import com.gernalix.personalhub.workflowysync.scopedUri
import com.gernalix.personalhub.workflowysync.syncHash
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactsRepository
import com.supercontacts.app.data.repository.InitiativeType
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset

/** Hosted QA only. Exercise the real compiled schema and exported Android route
 * without installing any key, touching a personal profile or contacting the service. */
@RunWith(AndroidJUnit4::class)
class WorkflowyNavigationEmulatorTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun projectionReadsRoomAndExportedLinkChecksTheMountedProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.MODEL.contains("sdk", ignoreCase = true))
        val config = WorkflowyIntegrationSettings.configuration(context)
        check(!config.hasApiKey)
        val profile = DatabaseProfiles.activeProfileId(context)
        val prefs = DatabasePreferences(context, "workflowy_export")
        val enabled = prefs.all["enabled"] as? Boolean
        val entries = checkNotNull(WorkflowyProjection.snapshot(context, LocalDate.parse("2026-12-23"), ZoneOffset.UTC))
        check(entries.size == entries.distinctBy { it.key }.size)
        fun checkRoute(scope: String, label: String, page: String = "home") {
            val uri = scopedUri(scope, HubEntityRef("hub", "workflowy", page))
            val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(context.packageName)
                .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<HubDeepLinkActivity>(intent).use {
                compose.waitUntil(15_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(label).assertIsDisplayed()
            }
        }
        try {
            WorkflowyIntegrationSettings.setEnabled(context, true)
            prefs.edit().putBoolean("enabled", true).apply()
            val unavailable = context.getString(R.string.deep_link_entity_unavailable)
            checkRoute(profile, context.getString(R.string.workflowy_find_entry))
            checkRoute("other-qa-profile", unavailable)
            val people = ContactsRepository(PersonalHubDatabase.get(context))
            val name = "Synthetic neighbour"
            val contact = runBlocking { people.createContact(ContactInput(name = name)) }
            try {
                val instant = LocalDate.parse("2027-01-02").atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                val event = runBlocking { people.recordInitiative(contact, InitiativeType.SELF, instant) }
                check(event > 0)
                val page = "initiative-" + syncHash("people/initiative/$event")
                checkRoute(profile, name, page)
                checkRoute("other-qa-profile", unavailable, page)
                check(runBlocking { people.deleteInitiative(event) })
                checkRoute(profile, unavailable, page)
            } finally {
                runBlocking { people.deleteContact(contact) }
            }
            prefs.edit().putBoolean("enabled", false).apply()
            checkRoute(profile, unavailable)
        } finally {
            if (enabled == null) prefs.edit().remove("enabled").apply()
            else prefs.edit().putBoolean("enabled", enabled).apply()
            WorkflowyIntegrationSettings.setEnabled(context, config.enabled)
        }
    }
}
