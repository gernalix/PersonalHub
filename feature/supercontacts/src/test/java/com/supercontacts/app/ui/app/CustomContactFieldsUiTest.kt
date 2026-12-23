package com.supercontacts.app.ui.app

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import com.supercontacts.app.data.repository.ContactCustomField
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactCustomFieldKind
import com.supercontacts.app.data.repository.ContactFieldTimestamp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CustomContactFieldsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun universalCheckboxIsOptionalAndOnlyLinksHaveTapAction() {
        val fields = listOf(
            ContactCustomField("generic", "Code", ContactCustomFieldKind.GENERIC, false, "123", "", ContactFieldTimestamp(1L, null)),
            ContactCustomField("link", "Telegram", ContactCustomFieldKind.LINK, false, "tg://resolve?domain=fixture", "", ContactFieldTimestamp(1L, null)),
            ContactCustomField("empty", "Signal", ContactCustomFieldKind.LINK, true, "", "", null),
        )
        var opened: Pair<String, String>? = null
        var saved: ContactCustomFieldDraft? = null
        compose.setContent {
            MaterialTheme {
                CustomContactFieldsSection(
                    contactId = 1L,
                    fields = fields,
                    showTimestamp = false,
                    onSave = { _, _, draft, done -> saved = draft; done(null) },
                    onDelete = { _, _, _, done -> done(null) },
                    onMove = { _, _, _ -> },
                    onOpen = { id, value -> opened = id to value },
                )
            }
        }
        compose.onNodeWithTag("people-custom-field-generic").assertHasNoClickAction()
        compose.onNodeWithTag("people-custom-field-link").assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals("link" to "tg://resolve?domain=fixture", opened) }
        compose.onNodeWithText("Signal").assertDoesNotExist()
        compose.onNodeWithTag("people-custom-field-empty-toggle").performClick()
        compose.onNodeWithText("Signal").assertExists()
        compose.onNodeWithTag("people-custom-field-add").performClick()
        compose.onNodeWithTag("people-custom-field-universal").assertIsOff()
        compose.onNodeWithTag("people-custom-field-universal").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithTag("people-custom-field-universal").assertIsOn()
        compose.onNodeWithTag("people-custom-field-title").performTextReplacement("WhatsApp")
        compose.onNodeWithTag("people-custom-field-kind-link").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithTag("people-custom-field-value").performTextReplacement("whatsapp://send?phone=4512345678")
        compose.onNodeWithTag("people-custom-field-description").performTextReplacement("Work")
        compose.onNodeWithTag("people-custom-field-save").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.runOnIdle {
            assertEquals(ContactCustomFieldDraft("WhatsApp", ContactCustomFieldKind.LINK, "whatsapp://send?phone=4512345678", "Work", true), saved)
        }
    }
}
