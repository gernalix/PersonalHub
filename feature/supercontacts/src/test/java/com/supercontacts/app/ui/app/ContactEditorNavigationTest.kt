package com.supercontacts.app.ui.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.supercontacts.app.R
import com.supercontacts.app.data.local.ContactEntity
import com.supercontacts.app.data.local.ContactFieldEntity
import com.supercontacts.app.data.repository.AppContainer
import com.supercontacts.app.data.repository.ContactDeepLink
import com.supercontacts.app.data.repository.ContactFieldType
import com.supercontacts.app.ui.contacts.ContactsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ContactEditorNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun seedContacts() = runBlocking {
        resetDatabase()
        HubContextRuntime.initialize(context, emptyList())
        val dao = PersonalHubDatabase.get(context).contactsDao()
        for (name in listOf("Fixture Alpha", "Fixture Beta")) {
            val id = dao.insertContact(ContactEntity(publicId = name, createdAt = 1L, updatedAt = 1L))
            dao.insertField(ContactFieldEntity(contactId = id, fieldType = "name", value = name, addedAt = 1L, isPrimary = true))
        }
    }

    @After fun closeScreenBeforeDatabase() {
        // JUnit runs @After while the Compose rule still owns a live activity.
        // Destroy it first, then let its Room collectors finish on the main looper.
        val job = compose.runOnIdle {
            ViewModelProvider(compose.activity)[ContactsViewModel::class.java].viewModelScope.coroutineContext.job
        }
        compose.activityRule.scenario.close()
        compose.waitUntil(5_000) {
            if (!job.isCompleted) shadowOf(Looper.getMainLooper()).idle()
            job.isCompleted
        }
        resetDatabase()
    }

    private fun resetDatabase() {
        AppContainer.resetForTests()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun aFinishedPreparationCannotOpenTheEditorForAnotherContact() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val intent = mutableStateOf(contactIntent("Fixture Alpha", Intent.ACTION_EDIT))
        compose.setContent {
            MaterialTheme {
                SuperContactsApp(intent.value, null, prepareEditor = {
                    if (started.complete(Unit)) withContext(NonCancellable) {
                        release.await()
                        finished.complete(Unit)
                    }
                })
            }
        }
        try {
            compose.waitUntil(5_000) { started.isCompleted }

            compose.runOnIdle { intent.value = contactIntent("Fixture Beta", Intent.ACTION_VIEW) }
            waitForDetail("Fixture Beta")
        } finally {
            release.complete(Unit)
        }
        compose.waitUntil(5_000) { finished.isCompleted }
        compose.onNodeWithText(context.getString(R.string.edit_contact)).assertDoesNotExist()
        compose.onNodeWithTag("detail-action-edit").assertIsEnabled().performClick()
        waitForEditor()
        compose.onNodeWithTag("contact-field-first-name").assertTextContains("Fixture")
        compose.onNodeWithTag("contact-field-last-name").assertTextContains("Beta")
    }

    @Test fun editDeepLinkPreparesAndOpensTheRequestedContact() {
        compose.setContent { MaterialTheme { SuperContactsApp(contactIntent("Fixture Alpha", Intent.ACTION_EDIT)) } }
        waitForEditor()
        compose.onNodeWithTag("contact-field-first-name").assertTextContains("Fixture")
        compose.onNodeWithTag("contact-field-last-name").assertTextContains("Alpha")
        runBlocking {
            val dao = PersonalHubDatabase.get(context).contactsDao()
            val contact = requireNotNull(dao.getContactByPublicId("Fixture Alpha")).contact
            assertNotNull(dao.getFieldForContact(contact.id, "note"))
        }
    }

    @Test fun changingTheActionForTheSameContactMovesBetweenDetailAndEditor() {
        val intent = mutableStateOf(Intent(Intent.ACTION_EDIT))
        compose.setContent { MaterialTheme { SuperContactsApp(intent.value) } }
        compose.runOnIdle { intent.value = contactIntent("Fixture Alpha", Intent.ACTION_VIEW) }
        waitForDetail("Fixture Alpha")

        compose.runOnIdle {
            intent.value = contactIntent("Fixture Alpha", Intent.ACTION_VIEW)
                .putExtra(HubDeepLinkContract.EXTRA_ACTION, HubDeepLinkContract.ACTION_EDIT)
        }
        waitForEditor()
        compose.onNodeWithTag("contact-field-first-name").assertTextContains("Fixture")
        compose.onNodeWithTag("contact-field-last-name").assertTextContains("Alpha")

        compose.runOnIdle { intent.value = contactIntent("Fixture Alpha", Intent.ACTION_VIEW) }
        waitForDetail("Fixture Alpha")
        compose.onNodeWithText(context.getString(R.string.edit_contact)).assertDoesNotExist()
    }

    @Test fun savedSearchLinkLeavesTheEditorAndAppliesTheSearch() {
        val searchId = runBlocking {
            AppContainer.contactsRepository(context)
                .saveSearch("Fixture search", "Fixture Beta", emptyList())
                .removePrefix("people:")
        }
        val intent = mutableStateOf(contactIntent("Fixture Alpha", Intent.ACTION_EDIT))
        compose.setContent { MaterialTheme { SuperContactsApp(intent.value) } }
        waitForEditor()

        compose.runOnIdle {
            intent.value = Intent(Intent.ACTION_VIEW, Uri.parse(ContactDeepLink.createSavedSearch(searchId)))
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("Fixture Beta")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(context.getString(R.string.edit_contact)).assertDoesNotExist()
    }

    @Test fun liveContactChangeKeepsTheDraftAndRejectsAStaleSave() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { MaterialTheme { SuperContactsApp(contactIntent("Fixture Alpha", Intent.ACTION_EDIT)) } }
        waitForEditor()
        val nameInput = compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.people_first_name)))
        nameInput.performTextReplacement("Draft Name")
        runBlocking {
            val dao = PersonalHubDatabase.get(context).contactsDao()
            val id = requireNotNull(dao.getContactByPublicId("Fixture Alpha")).contact.id
            val name = requireNotNull(dao.getFieldForContact(id, "name"))
            AppContainer.contactsRepository(context).updateField(name.id, "Newer name")
        }
        nameInput.assertTextContains("Draft Name")
        restoration.emulateSavedInstanceStateRestore()
        waitForEditor()
        nameInput.assertTextContains("Draft Name")

        compose.onNodeWithTag("contact-form-save").performClick()
        val conflict = "This contact changed while you were editing. Reopen it to see the latest version."
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(conflict).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodes(hasTestTag("contact-form")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(conflict).assertExists()
        nameInput.assertTextContains("Draft Name")
        runBlocking {
            val dao = PersonalHubDatabase.get(context).contactsDao()
            val id = requireNotNull(dao.getContactByPublicId("Fixture Alpha")).contact.id
            assertEquals("Newer name", dao.getFieldForContact(id, "name")?.value)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun detailPhotoResultStillBelongsToTheContactThatOpenedThePicker() {
        val intent = mutableStateOf(contactIntent("Fixture Alpha", Intent.ACTION_VIEW))
        val picker = PhotoResultRegistry()
        val expectedBytes = java.io.ByteArrayOutputStream().use { out ->
            val image = android.graphics.Bitmap.createBitmap(3, 3, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            } finally { image.recycle() }
        }
        val uri = Uri.parse("content://people-test/selected.png")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { expectedBytes.inputStream() }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                MaterialTheme { SuperContactsApp(intent.value) }
            }
        }
        waitForDetail("Fixture Alpha")
        compose.onNodeWithTag("contact-detail-avatar").performClick()
        compose.runOnIdle { picker.complete(null) }
        compose.onNodeWithTag("contact-detail-avatar").performClick()
        compose.runOnIdle { intent.value = contactIntent("Fixture Beta", Intent.ACTION_VIEW) }
        waitForDetail("Fixture Beta")
        restoration.emulateSavedInstanceStateRestore()
        waitForDetail("Fixture Beta")
        compose.runOnIdle { picker.complete(uri) }

        val database = PersonalHubDatabase.get(context)
        val dao = database.contactsDao()
        val (alpha, beta) = runBlocking {
            listOf("Fixture Alpha", "Fixture Beta").map { requireNotNull(dao.getContactByPublicId(it)).contact.id }
        }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            runBlocking {
                dao.getFieldForContact(alpha, ContactFieldType.Photo) != null ||
                    dao.getFieldForContact(beta, ContactFieldType.Photo) != null
            }
        }
        runBlocking(Dispatchers.IO) {
            assertNull(dao.getFieldForContact(beta, ContactFieldType.Photo))
            val reference = requireNotNull(dao.getFieldForContact(alpha, ContactFieldType.Photo)).value
            assertArrayEquals(expectedBytes, database.photoDao().find(reference)?.bytes)
        }
    }

    private fun waitForEditor() {
        val title = context.getString(R.string.edit_contact)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun contactIntent(publicId: String, action: String) = Intent(action, Uri.parse(ContactDeepLink.create(publicId)))

    private fun waitForDetail(name: String) {
        val splitTitle = hasAnyDescendant(hasText(name.substringBefore(' '))) and
            hasAnyDescendant(hasText(name.substringAfter(' ')))
        val title = hasTestTag("contact-detail-name") and (hasText(name) or splitTitle)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("detail-action-edit")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(title, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private class PhotoResultRegistry : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        private var pendingRequest: Int? = null

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            if (contract !is ActivityResultContracts.OpenDocument) return
            assertEquals(listOf("image/*"), (input as Array<*>).toList())
            check(pendingRequest == null)
            pendingRequest = requestCode
        }

        fun complete(uri: Uri?) {
            val request = requireNotNull(pendingRequest)
            pendingRequest = null
            val resultCode = if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
            check(dispatchResult(request, resultCode, uri?.let { Intent().setData(it) }))
        }
    }
}
