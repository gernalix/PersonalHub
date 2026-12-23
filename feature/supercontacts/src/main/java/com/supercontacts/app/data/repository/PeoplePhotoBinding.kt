package com.supercontacts.app.data.repository

import android.content.ContentResolver
import android.net.Uri
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.HubStagedPhoto
import com.gernalix.personalhub.core.database.PeoplePhoto
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.local.ContactFieldEntity

/** Thin People adapter: ownership stays in People; image ingestion stays shared. */
object PeoplePhotoBinding {
    suspend fun importOriginal(contentResolver: ContentResolver, sourceUri: Uri): String =
        HubPhotoMediaStore.importOriginal(contentResolver, sourceUri).reference

    fun discard(reference: String) = HubPhotoMediaStore.discard(reference.trim())

    suspend fun attach(database: PersonalHubDatabase, contactId: Long) {
        for (field in database.contactsDao().getFieldsByContactAndType(contactId, ContactFieldType.Photo)) {
            val staged = HubPhotoMediaStore.staged(field.value) ?: continue
            store(database, field, staged)
        }
    }

    internal fun attachEditedField(database: PersonalHubDatabase, field: ContactFieldEntity) {
        val staged = HubPhotoMediaStore.staged(field.value)
        if (staged != null) {
            store(database, field, staged)
        } else if (HubPhotoMediaStore.isManagedReference(field.value)) {
            check(database.photoDao().hasOriginal(field.id, field.contactId, field.value)) {
                "The selected photo is no longer available. Choose it again or remove it before saving."
            }
        } else {
            database.photoDao().deleteSuperseded(field.id, field.value)
        }
    }

    private fun store(database: PersonalHubDatabase, field: ContactFieldEntity, staged: HubStagedPhoto) {
        database.photoDao().put(PeoplePhoto(
            fieldId = field.id,
            contactId = field.contactId,
            reference = staged.reference,
            mimeType = staged.mimeType,
            bytes = staged.bytes,
            sha256 = staged.sha256,
            createdAt = field.editedAt ?: field.addedAt,
        ))
    }
}
