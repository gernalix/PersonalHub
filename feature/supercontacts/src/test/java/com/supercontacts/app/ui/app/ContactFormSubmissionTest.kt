package com.supercontacts.app.ui.app

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.supercontacts.app.R
import com.supercontacts.app.data.repository.ContactDuplicateCandidate
import com.supercontacts.app.data.repository.ContactDuplicateReason
import com.supercontacts.app.data.repository.ContactInput
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ContactFormSubmissionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedCheckPreservesDraftAndRetryStillRequiresDuplicateApproval() {
        val checks = AtomicInteger()
        val writes = AtomicInteger()
        showForm(
            check = {
                if (checks.incrementAndGet() == 1) error("Fixture lookup failed")
                ContactDuplicateCandidate(2, "Existing Person", listOf(ContactDuplicateReason.SameNumber), true)
            },
            save = { input, complete ->
                assertEquals("Fixture Person", input.name)
                writes.incrementAndGet()
                complete(1L)
            },
        )

        clickSave()
        val error = string(R.string.duplicate_check_failed)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("contact-field-first-name").assertTextContains("Fixture")
        compose.onNodeWithTag("contact-field-last-name").assertTextContains("Person")
        assertEquals(0, writes.get())

        clickSave()
        val warning = string(R.string.duplicate_confirm_title)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, writes.get())
        compose.onNodeWithText(string(R.string.save_anyway)).performSemanticsAction(SemanticsActions.OnClick) { it() }
        assertEquals(1, writes.get())
    }

    @Test fun repeatedTapChecksOnceAndEditingInvalidatesThePendingResult() {
        val checks = AtomicInteger()
        val writes = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val oldLookupReturned = CompletableDeferred<Unit>()
        showForm(
            check = {
                if (checks.incrementAndGet() == 1) withContext(NonCancellable) {
                    release.await()
                    oldLookupReturned.complete(Unit)
                }
                null
            },
            save = { input, complete ->
                assertEquals("Latest Person", input.name)
                writes.incrementAndGet()
                complete(1L)
            },
        )
        try {
            compose.onNodeWithTag("contact-form-save").performSemanticsAction(SemanticsActions.OnClick) {
                it()
                it()
            }
            compose.onNodeWithTag("contact-form-save").assertIsNotEnabled()
            compose.waitUntil(5_000) { compose.runOnIdle { checks.get() > 0 } }
            assertEquals(1, checks.get())

            compose.onNodeWithTag("contact-field-first-name").performTextReplacement("Latest")
        } finally {
            release.complete(Unit)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("contact-form-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                oldLookupReturned.isCompleted
        }
        assertEquals(0, writes.get())
        clickSave()
        compose.waitUntil(5_000) { compose.runOnIdle { writes.get() > 0 } }
        assertEquals(2, checks.get())
        assertEquals(1, writes.get())
    }

    @Test fun firstNameAndSurnameAreIndependentEvenWhenTheFullLabelIsUnchanged() {
        val writes = AtomicInteger()
        showForm(initialName = "Anna Maria de Vries", check = { null }, save = { input, complete ->
            assertEquals("Anna Maria", input.names.firstName)
            assertEquals("de Vries", input.names.lastName)
            assertEquals("Anna Maria de Vries", input.name)
            writes.incrementAndGet()
            complete(1L)
        })
        compose.onNodeWithTag("contact-field-first-name").assertTextContains("Anna").performTextReplacement("Anna Maria")
        compose.onNodeWithTag("contact-field-last-name").assertTextContains("Maria de Vries").performTextReplacement("de Vries")
        clickSave()
        compose.waitUntil(5_000) { writes.get() == 1 }
    }

    @Test fun closingTheFormCancelsItsPendingValidation() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        showForm(
            check = {
                withContext(NonCancellable) {
                    started.complete(Unit)
                    release.await()
                    returned.complete(Unit)
                }
                null
            },
            save = { _, complete -> writes.incrementAndGet(); complete(1L) },
        )
        try {
            clickSave()
            compose.onNodeWithTag("contact-form-save").assertIsNotEnabled()
            compose.waitUntil(5_000) { compose.runOnIdle { started.isCompleted } }
            compose.onNodeWithText(string(R.string.cancel)).performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.onNodeWithTag("contact-form").assertDoesNotExist()
        } finally {
            release.complete(Unit)
        }
        compose.waitUntil(5_000) { compose.runOnIdle { returned.isCompleted } }
        compose.runOnIdle { assertEquals(0, writes.get()) }
    }

    private fun showForm(
        initialName: String = "Fixture Person",
        check: suspend (ContactInput) -> ContactDuplicateCandidate?,
        save: (ContactInput, (Long?) -> Unit) -> Unit,
    ) {
        val visible = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (visible.value) ContactEditScreen(
                    snackbarHostState = SnackbarHostState(),
                    title = "Fixture Editor",
                    initialInput = ContactInput(name = initialName),
                    fieldDescriptors = emptyMap(),
                    isSaving = false,
                    errorMessage = null,
                    addressSuggestions = emptyList(),
                    addressAutocompleteMessage = null,
                    linkedPlace = null,
                    fieldSuggestions = emptyMap(),
                    duplicateCandidates = emptyList(),
                    onErrorDismiss = {},
                    onAddressQueryChange = {},
                    onAddressSuggestionSelected = { _, _ -> },
                    onClearAddressSuggestions = {},
                    onFieldQueryChange = { _, _ -> },
                    onClearFieldSuggestions = {},
                    onDuplicateQueryChange = {},
                    onClearDuplicateCandidates = {},
                    onStrongDuplicateCheck = check,
                    onDuplicateCandidateClick = {},
                    onSavePhoto = { _, _ -> },
                    onDeleteUnusedPhoto = {},
                    onFieldDescriptionChange = { _, _ -> },
                    onSave = save,
                    onSaved = { visible.value = false },
                    onCancel = { visible.value = false },
                )
            }
        }
    }

    private fun clickSave() = compose.onNodeWithTag("contact-form-save")
        .performSemanticsAction(SemanticsActions.OnClick) { it() }

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
