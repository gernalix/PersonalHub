package com.supercontacts.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.supercontacts.app.data.local.ContactFieldEntity
import com.supercontacts.app.data.local.ContactEntity
import com.supercontacts.app.data.local.ContactTagCrossRef
import com.supercontacts.app.data.local.TagEntity
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactSearchTest {
    @Test fun punctuationMatchesLiteralContactFieldsWithOrWithoutTagFilters() = database { db, repository ->
        val literal = "Fixture%_\\Child42"
        val match = repository.createContact(ContactInput(name = literal))
        val other = repository.createContact(ContactInput(name = "Ordinary fixture", phone = "+45 42 00 10 20"))
        val archived = repository.createContact(ContactInput(name = "Archived%_"))
        repository.archiveContacts(listOf(archived))
        val dao = db.contactsDao()
        dao.insertField(ContactFieldEntity(contactId = other, fieldType = ContactFieldType.Photo,
            value = "fixture%_\\Child42.jpg", addedAt = 1))

        val tags = SharedTagEngine(db)
        val tag = tags.getOrCreate(HubTagNamespaces.PEOPLE, "Shared fixture")
        for (id in listOf(match, other)) {
            val publicId = requireNotNull(dao.getContactEntity(id)?.publicId)
            tags.assign(HubEntityRef("people", "person", publicId), listOf(tag.id))
        }
        for (query in listOf("%", "_", "\\cHiLd42", "42%_")) {
            val expected = if (query == "42%_") emptyList() else listOf(match)
            val found = repository.searchContacts(query).first()
            assertEquals(expected, found.map { it.id })
            assertEquals(expected, repository.filterContacts(query, listOf(tag.id, tag.id)).first().map { it.id })
            if (expected.isNotEmpty()) assertEquals(listOf(literal), found.single().searchMatches.map { it.value })
        }
        assertEquals(setOf(match, other), repository.filterContacts(" ", listOf(tag.id)).first().map { it.id }.toSet())

        val legacyTag = dao.insertTag(TagEntity(name = "Legacy fixture", normalizedName = "legacy fixture", createdAt = 1))
        for (id in listOf(match, other)) dao.insertContactTag(ContactTagCrossRef(id, legacyTag, 1))
        assertEquals(listOf(match), dao.searchContactsByTags("%_", "", listOf(legacyTag), 1).first().map { it.contact.id })
    }

    @Test fun formattedPhoneSearchDoesNotMatchUnrelatedNumericFields() = database { _, repository ->
        val person = repository.createContact(ContactInput(name = "Phone fixture", phone = "+45 12 34 56 78"))
        repository.createContact(ContactInput(name = "Email fixture", email = "4512345678@example.test"))

        val result = repository.searchContacts(" +45 (12) 34.56–78 ").first()
        assertEquals(listOf(person), result.map { it.id })
        assertEquals("+45 12 34 56 78", result.single().phone)
        assertTrue(repository.searchContacts("ticket 1234").first().isEmpty())
    }

    @Test fun readLegacyNamesWithoutWritingAndRememberAnExplicitNewBoundary() = database { db, repo ->
        val dao = db.contactsDao()
        val id = dao.insertContact(ContactEntity(createdAt = 1, updatedAt = 1))
        val originalId = dao.insertField(ContactFieldEntity(contactId = id, fieldType = "name",
            value = "Anna Maria Rossi", isPrimary = true, addedAt = 1, description = "Legacy note"))
        val old = requireNotNull(repo.getContactById(id).first())
        assertEquals(ContactName("Anna", "Maria Rossi"), old.names)
        assertEquals(ContactName("Luca", "De Luca"), ContactName.fromLabel(" Luca\t De Luca  "))
        assertEquals(ContactName("Kai"), ContactName.fromLabel("Kai"))
        assertEquals(old.names, repo.searchContacts("Maria Rossi").first().single().names)
        assertEquals(null, dao.getFieldForContact(id, ContactFieldType.FirstName))
        assertEquals(null, dao.getFieldForContact(id, ContactFieldType.LastName))
        val baseline = ContactEditBaseline(id, old.publicId, old.toInput())
        val corrected = ContactName("Anna Maria", "Rossi")
        repo.updateContact(baseline, baseline.input.copy(nameParts = corrected))
        val reopened = requireNotNull(repo.getContactById(id).first())
        assertEquals(corrected, reopened.names)
        assertEquals(corrected, reopened.toInput().names)
        assertEquals("Anna Maria Rossi", reopened.displayName)
        assertEquals(old.publicId, reopened.publicId)
        assertEquals("Legacy note", dao.getFieldById(originalId)?.description)
        assertEquals("Anna Maria", dao.getFieldForContact(id, ContactFieldType.FirstName)?.value)
        assertEquals("Rossi", dao.getFieldForContact(id, ContactFieldType.LastName)?.value)
        assertEquals(listOf("Anna Maria Rossi"), repo.searchContacts("Rossi").first().single().searchMatches.map { it.value })
        assertTrue(runCatching { repo.updateContact(baseline, baseline.input.copy(note = "stale")) }.isFailure)
    }

    @Test fun singleFieldEditsKeepDisplayNamesSearchAndIndependentNamesInSync() = database { db, repo ->
        val dao = db.contactsDao()
        val names = ContactName("Jean Luc", "de Vries")
        val id = repo.createContact(ContactInput(name = names.fullName, nameParts = names))
        suspend fun read() = requireNotNull(repo.getContactById(id).first())
        assertEquals(names, read().names)
        val surname = requireNotNull(dao.getFieldForContact(id, ContactFieldType.LastName))
        repo.updateField(surname.id, "D’Angelo")
        assertEquals("Jean Luc D’Angelo", read().displayName)
        assertEquals(id, repo.searchContacts("Jean Luc D’Angelo").first().single().id)
        assertTrue(repo.searchContacts("de Vries").first().isEmpty())
        repo.upsertField(id, ContactFieldType.FirstName, "")
        assertEquals(ContactName("", "D’Angelo"), read().names)
        assertEquals("D’Angelo", read().displayName)
        repo.upsertField(id, ContactFieldType.Name, "Alex Van Dam")
        assertEquals(ContactName("Alex", "Van Dam"), read().names)
        repo.upsertField(id, ContactFieldType.LastName, "")
        assertEquals(ContactName("Alex"), read().names)
        val nickname = repo.createContact(ContactInput(name = "", nickname = "Not A Name"))
        val summary = repo.searchContacts("Not A Name").first().single()
        assertEquals(nickname, summary.id)
        assertEquals("Not A Name", summary.displayName)
        assertEquals(ContactName(), summary.names)
    }

    private fun database(block: suspend (PersonalHubDatabase, ContactsRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "people-search-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try {
            block(db, ContactsRepository(db))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
