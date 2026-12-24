package com.gernalix.personalhub

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.MediaStore
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.withHint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.ui.HubDatePicker
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import com.gernalix.personalhub.core.ui.HubSearchField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class AndroidAutofillOptOutDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @org.junit.Before fun waitForUiRuntime() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun typedDateOptsOutAndKeepsAValidSelectionWhenReturningToCalendar() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = DatePickerState(locale = Locale.US)
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { it.setContent { HubDatePicker(state) } }
            val typeDate = context.getString(com.gernalix.personalhub.core.ui.R.string.date_input_type)
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText(typeDate).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText(typeDate)
                .performClick()
            val date = compose.onNode(hasSetTextAction())
            date.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
            date.performTextReplacement("02292023")
            compose.runOnIdle { assertEquals(null, state.selectedDateMillis) }
            date.performTextReplacement("02292024")
            val leapDay = LocalDate.of(2024, 2, 29).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
            compose.runOnIdle { assertEquals(leapDay, state.selectedDateMillis) }
            compose.onNodeWithText(context.getString(com.gernalix.personalhub.core.ui.R.string.date_input_calendar))
                .performClick()
            date.assertDoesNotExist()
            compose.runOnIdle { assertEquals(leapDay, state.selectedDateMillis) }
        }
    }

    @Test
    fun sharedTextFieldsExplicitlyOptOutOfSemanticAutofill() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    Column {
                        HubSearchField("", {}, Modifier.testTag("autofill-search-field"))
                        HubOutlinedTextField("", {}, Modifier.testTag("autofill-outlined-field"))
                    }
                }
            }
            val excluded = SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None)
            compose.onNodeWithTag("autofill-search-field").assert(excluded).performClick().performTextInput("search")
            compose.onNodeWithTag("autofill-outlined-field").assert(excluded).performClick().performTextInput("edit")
        }
    }

    @Test
    fun wordCaptureCannotBeTreatedAsACredentialField() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
        val intent = Intent(Intent.ACTION_VIEW).setClassName(
            context.packageName,
            "com.gernalix.personalhub.shortcut.WordPulseShortcutActivity",
        )
        ActivityScenario.launch<Activity>(intent).use {
            compose.waitUntil(20_000) {
                runCatching {
                    onView(withHint(com.wordpulse.app.R.string.capture_hint)).check { view, error ->
                        error?.let { throw it }
                        requireNotNull(view)
                    }
                }.isSuccess
            }
            onView(withHint(com.wordpulse.app.R.string.capture_hint)).check { field, error ->
                error?.let { throw it }
                requireNotNull(field)
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
                assertEquals(View.AUTOFILL_TYPE_NONE, field.autofillType)
            }
        }
    }

    @Test
    fun onlyEncryptedBackupAndHistoryExposeARecoveryPasswordField() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
        val resolver = context.contentResolver
        val fixture = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "PH-recovery-autofill-test.age")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        }))
        try {
            // Only the header is needed to open the prompt. The test cancels before decryption.
            checkNotNull(resolver.openOutputStream(fixture)).use { it.write("age-encryption.org/v1\n".toByteArray()) }
            ActivityScenario.launch<DatabaseActivity>(Intent(context, DatabaseActivity::class.java)).use { scenario ->
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val masked = SemanticsMatcher.expectValue(SemanticsProperties.ContentType, ContentType.Password)
                val excluded = SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None)
                // The optional monitoring endpoint is masked too, but its shared
                // text field explicitly opts out. Only recovery is fillable.
                val password = masked and !excluded
                compose.waitUntil(20_000) {
                    compose.onAllNodesWithText(context.getString(R.string.backup_restore_complete))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNode(androidx.compose.ui.test.hasText(context.getString(R.string.backup_monitor_url))
                    and hasSetTextAction()).assert(excluded)
                compose.onNode(password).assertDoesNotExist()
                for (entry in listOf(R.string.backup_restore_complete, R.string.database_import_history)) {
                    val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        addDataType("*/*")
                    }
                    val monitor = instrumentation.addMonitor(filter,
                        Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(fixture)), true)
                    try {
                        compose.waitUntil(20_000) {
                        compose.onAllNodesWithText(context.getString(entry))
                            .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                    }
                    compose.onNodeWithText(context.getString(entry)).performScrollTo().performClick()
                    compose.waitUntil(20_000) {
                        compose.onAllNodes(password).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
                    }
                        compose.onNode(password).assertIsDisplayed()
                            .assert(androidx.compose.ui.test.hasText(context.getString(R.string.backup_recovery_key)))
                        scenario.onActivity {
                            assertTrue(it.recoveryKeyAutofillActive)
                            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                                it.window.decorView.importantForAutofill)
                        }
                        compose.onNode(password).performClick().performTextInput("synthetic")
                        compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
                        compose.waitUntil(10_000) { compose.onAllNodes(password).fetchSemanticsNodes().isEmpty() }
                        compose.onNode(password).assertDoesNotExist()
                        scenario.onActivity { assertFalse(it.recoveryKeyAutofillActive) }
                    } finally {
                        instrumentation.removeMonitor(monitor)
                    }
                }
            }
        } finally {
            resolver.delete(fixture, null, null)
        }
    }

    @Test
    fun independentDialogWindowsExcludeTheirEditableContent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            val showAlert = mutableStateOf(false)
            lateinit var activityRoot: View
            lateinit var dialogView: View
            scenario.onActivity { activity ->
                activityRoot = activity.window.decorView
                activity.setContent {
                    val form: @androidx.compose.runtime.Composable () -> Unit = {
                        val view = LocalView.current
                        SideEffect { dialogView = view }
                        val value = remember { mutableStateOf("") }
                        HubOutlinedTextField(
                            value = value.value,
                            onValueChange = { value.value = it },
                            modifier = Modifier.testTag("autofill-dialog-input"),
                            visualTransformation = PasswordVisualTransformation(),
                        )
                    }
                    if (showAlert.value) {
                        HubInputAlertDialog(onDismissRequest = {}, confirmButton = {}, text = form)
                    } else {
                        HubInputDialog(onDismissRequest = {}, content = form)
                    }
                }
            }
            repeat(2) { index ->
                compose.waitUntil(15_000) {
                    compose.onAllNodes(androidx.compose.ui.test.hasTestTag("autofill-dialog-input"))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
                }
                compose.onNodeWithTag("autofill-dialog-input").performClick().performTextInput("synthetic")
                compose.runOnIdle {
                    assertNotSame(activityRoot, dialogView.rootView)
                    assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, dialogView.rootView.importantForAutofill)
                    assertFalse(dialogView.isImportantForAutofill)
                    if (index == 0) showAlert.value = true
                }
            }
        }
    }

    @Test
    fun homeAndPlacesExcludeTheirViewsFromAndroidAutofill() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(
                    View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                    activity.window.decorView.importantForAutofill,
                )
            }
        }
        ActivityScenario.launch<com.gernalix.luoghi.MainActivity>(
            Intent(context, com.gernalix.luoghi.MainActivity::class.java)
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(
                    View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                    activity.window.decorView.importantForAutofill,
                )
            }
        }
    }
}
