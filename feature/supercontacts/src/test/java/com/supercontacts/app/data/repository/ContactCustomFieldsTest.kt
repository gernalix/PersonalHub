package com.supercontacts.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.HubActivityUndoResult
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactCustomFieldsTest {
    private fun draft(title: String, value: String = "", universal: Boolean = false,
                      kind: ContactCustomFieldKind = ContactCustomFieldKind.GENERIC,
                      description: String = "") = ContactCustomFieldDraft(title, kind, value, description, universal)

    @Test fun localAndUniversalFieldsKeepIndependentValuesAndDates() = database { db, repo ->
        val a = repo.createContact(ContactInput(name = "Alice", link = "https://example.com"))
        val b = repo.createContact(ContactInput(name = "Bob"))
        repo.saveCustomField(a, null, draft("Telegram", "tg://resolve?domain=alice", true, ContactCustomFieldKind.LINK, "personal"))
        repo.saveCustomField(a, null, draft("Telegram", "private account"))
        val c = repo.createContact(ContactInput(name = "Carol"))
        val aFields = repo.getContactById(a).first()!!.customFields
        val global = aFields.single { it.universal }
        val local = aFields.single { !it.universal }
        assertNotEquals(global.id, local.id)
        assertNotNull(global.timestamp)
        assertNull(global.timestamp!!.editedAt)
        assertEquals("https://example.com", repo.getContactById(a).first()!!.link)
        for (other in listOf(b,c)) {
            val empty = repo.getContactById(other).first()!!.customFields.single()
            assertEquals(global.id, empty.id)
            assertEquals("", empty.value)
            assertNull(empty.timestamp)
        }
        repo.saveCustomField(b, global.id, draft("Telegram", "tg://resolve?domain=bob", true, ContactCustomFieldKind.LINK, "work"))
        assertEquals("tg://resolve?domain=alice", repo.getContactById(a).first()!!.customFields.first().value)
        val bField = repo.getContactById(b).first()!!.customFields.single()
        assertEquals("work", bField.description)
        repo.saveCustomField(a, global.id, draft("Chat", global.value, true, global.kind, "changed"))
        val edited = repo.getContactById(a).first()!!.customFields.first()
        assertEquals(global.timestamp.addedAt, edited.timestamp!!.addedAt)
        assertNotNull(edited.timestamp.editedAt)
        assertEquals("Chat", repo.getContactById(b).first()!!.customFields.single().title)
        assertEquals(bField.timestamp, repo.getContactById(b).first()!!.customFields.single().timestamp)
        assertTrue(repo.searchContacts("personal").first().isEmpty())
        assertEquals(a, repo.searchContacts("changed").first().single().id)
    }

    @Test fun promotionOrderingSearchAndGlobalDeletionAreScoped() = database { db, repo ->
        val a = repo.createContact(ContactInput(name = "Alpha"))
        val b = repo.createContact(ContactInput(name = "Beta"))
        repo.saveCustomField(a, null, draft("Signal", "secret value", description = "unique note"))
        repo.saveCustomField(a, null, draft("Other", "ordinary"))
        var fields = repo.getContactById(a).first()!!.customFields
        val signal = fields.first()
        repo.moveCustomField(a, signal.id, 1)
        assertEquals(signal.id, repo.getContactById(a).first()!!.customFields.last().id)
        assertTrue(runCatching { repo.saveCustomField(b, signal.id, draft("wrong")) }.isFailure)
        repo.saveCustomField(a, signal.id, draft("Signal", "secret value", true, description = "unique note"))
        assertEquals(signal.id, repo.getContactById(b).first()!!.customFields.single().id)
        assertEquals(signal.timestamp!!.addedAt, repo.getContactById(a).first()!!.customFields.first().timestamp!!.addedAt)
        for (query in listOf("Signal", "secret value", "unique note")) {
            val found = repo.searchContacts(query).first().single()
            assertEquals(a, found.id)
            assertEquals("Signal", found.searchMatches.single().title)
        }
        assertTrue(runCatching { repo.deleteCustomField(a, signal.id, false) }.isFailure)
        assertTrue(runCatching { repo.saveCustomField(a, signal.id, draft("Signal", "x", false)) }.isFailure)
        repo.saveCustomField(b, signal.id, draft("Signal", "second value", true))
        assertTrue(runCatching {
            repo.saveCustomField(a, signal.id, draft("Signal", "https://example.com", true, ContactCustomFieldKind.LINK))
        }.isFailure)
        repo.deleteCustomField(a, signal.id, true)
        assertTrue(repo.getContactById(b).first()!!.customFields.isEmpty())
        assertEquals("Other", repo.getContactById(a).first()!!.customFields.single().title)
        assertTrue(db.contactsDao().getCustomValues(signal.id).isEmpty())
    }

    @Test fun historyAndUndoRestoreAtomicallyAndRejectLaterSharedValues() = database { db, repo ->
        val a = repo.createContact(ContactInput(name = "Alpha"))
        val b = repo.createContact(ContactInput(name = "Beta"))
        fun latest(): String = db.openHelper.writableDatabase.query(
            "SELECT transaction_id FROM mutation_events WHERE actor_source='people_custom_field' ORDER BY rowid DESC LIMIT 1"
        ).use { assertTrue(it.moveToFirst()); it.getString(0) }
        repo.saveCustomField(a, null, draft("Signal", "old", true))
        val creation = latest()
        val field = repo.getContactById(a).first()!!.customFields.single()
        repo.saveCustomField(b, field.id, draft("Signal", "other", true))
        assertTrue(LocalHistoryUndoEngine.undo(db, creation) is HubActivityUndoResult.Conflict)
        repo.saveCustomField(a, field.id, draft("Signal", "new", true, description = "note"))
        val edit = latest()
        assertEquals(MutationUndoTarget.Local(edit), MutationUndoResolver.resolve(db.openHelper.writableDatabase, edit))
        assertTrue(LocalHistoryUndoEngine.undo(db, edit) is HubActivityUndoResult.Success)
        assertEquals("old", repo.getContactById(a).first()!!.customFields.single().value)
        assertEquals("other", repo.getContactById(b).first()!!.customFields.single().value)
        repo.deleteCustomField(a, field.id, true)
        val deletion = latest()
        assertEquals(MutationUndoTarget.Local(deletion), MutationUndoResolver.resolve(db.openHelper.writableDatabase, deletion))
        assertTrue(LocalHistoryUndoEngine.undo(db, deletion) is HubActivityUndoResult.Success)
        assertEquals("old", repo.getContactById(a).first()!!.customFields.single().value)
        assertEquals("other", repo.getContactById(b).first()!!.customFields.single().value)
    }

    @Test fun linkPolicySupportsAppUrisAndRejectsUnsafeDestinations() {
        for (uri in listOf("tg://resolve?domain=alice", "whatsapp://send?phone=4512345678", "https://signal.me/#p/+4512345678")) {
            assertEquals(uri, ContactCustomFields.linkDestination(uri))
        }
        assertEquals("https://example.com", ContactCustomFields.linkDestination("example.com"))
        for (uri in listOf("file:///tmp/a", "content://provider/a", "javascript://host", "intent://host", "//host", "http://", "hello world")) {
            assertNull(uri, ContactCustomFields.linkDestination(uri))
        }
    }

    private fun database(block: suspend (PersonalHubDatabase, ContactsRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "people-custom-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try { block(db, ContactsRepository(db)) }
        finally { db.close(); context.deleteDatabase(name) }
    }
}
