package com.supercontacts.app.api

import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactCustomFieldKind
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactsRepository

/** Structured local edits for the bridge, under its enclosing Room transaction. */
object PeopleDataEdits {
    suspend fun create(database: PersonalHubDatabase, name: String, note: String): Long =
        ContactsRepository(database).createContact(ContactInput(name = name, note = note))

    suspend fun saveLocalField(
        database: PersonalHubDatabase,
        contactId: Long,
        definitionId: String?,
        title: String,
        value: String,
        description: String,
    ) {
        require(definitionId == null || database.contactsDao().getCustomDefinition(definitionId)?.ownerContactId == contactId)
        ContactsRepository(database).saveCustomField(contactId, definitionId,
            ContactCustomFieldDraft(title, ContactCustomFieldKind.GENERIC, value, description, universal = false))
    }

    suspend fun deleteLocalField(database: PersonalHubDatabase, contactId: Long, definitionId: String) {
        ContactsRepository(database).deleteCustomField(contactId, definitionId, confirmedUniversal = false)
    }
}
