package com.supercontacts.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.local.ContactFieldEntity
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallOverlayContactLookupTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val office = "+45 12 34 56 78"
    private val mobile = "+45 98 76 54 32"

    @Test fun secondaryPhoneShowsTheActualIncomingNumberEvenWithTwoCopiesInOneContact() = database { db, repository ->
        val person = repository.createContact(ContactInput(name = "Synthetic name", phone = mobile))
        val extra = ContactFieldEntity(
            contactId = person, fieldType = ContactFieldType.Phone, value = office,
            normalizedValue = PhoneNormalizer.normalize(office), addedAt = 1L, position = 1,
        )
        db.contactsDao().insertField(extra)
        db.contactsDao().insertField(extra.copy(position = 2))

        val caller = repository.findContactForCallOverlay(office)
        assertNotNull(caller)
        assertEquals("Synthetic name", caller?.displayName)
        assertEquals(office, caller?.phone)
        assertEquals(person, repository.findContactIdByPhone(office))
    }

    @Test fun sharedPhoneIsAmbiguousUntilOneContactIsArchived() = database { _, repository ->
        val first = repository.createContact(ContactInput(name = "Shared line Alpha", phone = office))
        val second = repository.createContact(ContactInput(name = "Shared line Beta", phone = office))
        assertNull(repository.findContactForCallOverlay(office))
        assertNull(repository.findContactIdByPhone(office))

        assertEquals(1, repository.archiveContacts(listOf(second)))
        assertEquals(first, repository.findContactIdByPhone(office))
        assertEquals("Shared line Alpha", repository.findContactForCallOverlay(office)?.displayName)
    }

    private fun database(block: suspend (PersonalHubDatabase, ContactsRepository) -> Unit) = runBlocking {
        val name = "people-overlay-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try {
            block(db, ContactsRepository(db))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
