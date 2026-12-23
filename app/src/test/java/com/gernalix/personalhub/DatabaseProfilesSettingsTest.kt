package com.gernalix.personalhub

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.capsules.settings.HubSettings
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DatabaseProfilesSettingsTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun resetFixture() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun nameLimitIsVisibleOnCreateAndRenameAndRecoveryAllowsSaving() {
        compose.setContent { MaterialTheme { HubSettings(onBack = {}) } }
        compose.onNodeWithText(context.getString(R.string.database_profiles_title)).performScrollTo().performClick()
        val oversized = "a".repeat(DatabaseProfiles.MAX_NEW_NAME_LENGTH + 1)
        val limitError = context.getString(R.string.database_profile_name_too_long, DatabaseProfiles.MAX_NEW_NAME_LENGTH)
        val inDialog = hasAnyAncestor(isDialog())
        val createName = compose.onNode(hasSetTextAction() and !inDialog)
        createName.performScrollTo().performTextReplacement(oversized)
        compose.onNodeWithText(limitError).assertExists()
        compose.onNodeWithText(context.getString(R.string.database_profile_create_empty)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.database_profile_clone)).assertIsNotEnabled()
        assertEquals(1, DatabaseProfiles.list(context).size)
        createName.performTextReplacement("")

        val rename = hasText(context.getString(R.string.database_profile_rename)) and hasClickAction()
        compose.onNode(rename and !inDialog).performScrollTo().performClick()
        val renameName = compose.onNode(hasSetTextAction() and inDialog)
        renameName.performTextReplacement(oversized)
        compose.onNode(hasText(limitError) and inDialog).assertExists()
        val confirm = compose.onNode(rename and inDialog)
        confirm.assertIsNotEnabled()
        assertEquals("Personal", DatabaseProfiles.active(context).name)

        renameName.performTextReplacement("Lavoro")
        confirm.performClick()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            DatabaseProfiles.active(context).name == "Lavoro" &&
                compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Lavoro").assertExists()
    }
}
