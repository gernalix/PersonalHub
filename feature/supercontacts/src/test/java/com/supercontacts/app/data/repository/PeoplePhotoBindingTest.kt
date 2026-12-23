package com.supercontacts.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.room.Room
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.PeoplePhoto
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.local.ContactEntity
import com.supercontacts.app.data.local.ContactFieldEntity
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PeoplePhotoBindingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun existingPeopleBlobReloadsWithoutMigrationOrReselection() = runBlocking {
        val name = "people-photo-legacy-${UUID.randomUUID()}.db"
        val bytes = byteArrayOf(9, 8, 7, 6)
        val database = open(name)
        try {
            val (contactId, fieldId) = insertPhotoField(database, "legacy-photo")
            database.photoDao().put(
                PeoplePhoto(fieldId, contactId, "legacy-photo", "image/jpeg", bytes, "legacy-sha", 100),
            )
        } finally {
            database.close()
        }

        val reopened = open(name)
        try {
            assertArrayEquals(bytes, reopened.photoDao().find("legacy-photo")?.bytes)
        } finally {
            reopened.close()
        }
        context.deleteDatabase(name)
        Unit
    }

    @Test
    fun sharedStagePersistsExactBytesAndReplaceRemoveFollowOwnerField() = runBlocking {
        val name = "people-photo-shared-${UUID.randomUUID()}.db"
        val database = open(name)
        try {
            val first = HubPhotoMediaStore.stageOriginal(byteArrayOf(1, 2, 3), "image/png")
            val (contactId, fieldId) = insertPhotoField(database, first.reference)
            PeoplePhotoBinding.attach(database, contactId)
            HubPhotoMediaStore.discard(first.reference)
            assertArrayEquals(byteArrayOf(1, 2, 3), database.photoDao().find(first.reference)?.bytes)

            val replacement = HubPhotoMediaStore.stageOriginal(byteArrayOf(4, 5), "image/webp")
            val field = requireNotNull(database.contactsDao().getFieldById(fieldId))
            database.contactsDao().updateField(field.copy(value = replacement.reference, editedAt = 200))
            PeoplePhotoBinding.attach(database, contactId)
            HubPhotoMediaStore.discard(replacement.reference)

            assertNull(database.photoDao().find(first.reference))
            assertArrayEquals(byteArrayOf(4, 5), database.photoDao().find(replacement.reference)?.bytes)
            database.contactsDao().deleteFieldById(fieldId)
            assertNull(database.photoDao().find(replacement.reference))
        } finally {
            database.close()
        }
        context.deleteDatabase(name)
        Unit
    }

    @Test
    fun expiredPhotoDraftCannotCreateOrOverwriteAContact() = runBlocking {
        val name = "people-photo-expired-${UUID.randomUUID()}.db"
        val database = open(name)
        val repository = ContactsRepository(database)
        val savedPhoto = HubPhotoMediaStore.stageOriginal(byteArrayOf(2, 4, 6), "image/png")
        val expired = HubPhotoMediaStore.stageOriginal(byteArrayOf(1, 3, 5), "image/png")
        try {
            val id = repository.createContact(ContactInput(name = "Fixture original", photoPath = savedPhoto.reference))
            val original = requireNotNull(repository.getContactById(id).first())
            val baseline = ContactEditBaseline(id, original.publicId, original.toInput())
            val edited = baseline.input.copy(name = "Fixture draft", photoPath = expired.reference)
            val fieldId = requireNotNull(database.contactsDao().getFieldForContact(id, ContactFieldType.Photo)).id
            HubPhotoMediaStore.discard(expired.reference)

            assertTrue(runCatching { repository.updateContact(baseline, edited) }.isFailure)
            assertTrue(runCatching { repository.updateContactPhoto(id, expired.reference) }.isFailure)
            assertTrue(runCatching { repository.updateField(fieldId, expired.reference) }.isFailure)
            assertTrue(runCatching { repository.createContact(edited) }.isFailure)
            assertTrue(runCatching { repository.createContact(edited.copy(photoPath = savedPhoto.reference)) }.isFailure)
            assertEquals(baseline.input, repository.getContactById(id).first()?.toInput())
            assertEquals(listOf(id), database.contactsDao().getActiveContactIds())
            assertArrayEquals(savedPhoto.bytes, database.photoDao().find(savedPhoto.reference)?.bytes)
            assertNull(database.photoDao().find(expired.reference))

            repository.updateContactPhoto(id, "legacy-file")
            assertNull(database.photoDao().find(savedPhoto.reference))
            val legacy = requireNotNull(repository.getContactById(id).first())
            val legacyBaseline = ContactEditBaseline(id, legacy.publicId, legacy.toInput())
            repository.updateContact(legacyBaseline, legacyBaseline.input.copy(name = "Fixture legacy renamed"))
            val updated = requireNotNull(repository.getContactById(id).first())
            assertEquals("legacy-file", updated.photoPath)
            assertEquals("Fixture legacy renamed", updated.name)
        } finally {
            HubPhotoMediaStore.discard(savedPhoto.reference)
            HubPhotoMediaStore.discard(expired.reference)
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun bulkAttachmentKeepsAllPhotosOfTheRequestedContact() = runBlocking {
        val name = "people-photo-owner-${UUID.randomUUID()}.db"
        val database = open(name)
        val photos = (1..3).map { HubPhotoMediaStore.stageOriginal(byteArrayOf(it.toByte()), "image/png") }
        try {
            val (firstContact, firstField) = insertPhotoField(database, photos[0].reference)
            val first = requireNotNull(database.contactsDao().getFieldById(firstField))
            database.contactsDao().insertField(first.copy(id = 0, value = photos[1].reference, position = 1))
            insertPhotoField(database, photos[2].reference)

            PeoplePhotoBinding.attach(database, firstContact)

            assertArrayEquals(photos[0].bytes, database.photoDao().find(photos[0].reference)?.bytes)
            assertArrayEquals(photos[1].bytes, database.photoDao().find(photos[1].reference)?.bytes)
            assertNull(database.photoDao().find(photos[2].reference))
        } finally {
            photos.forEach { HubPhotoMediaStore.discard(it.reference) }
            database.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun insertPhotoField(
        database: PersonalHubDatabase,
        reference: String,
    ): Pair<Long, Long> {
        val contactId = database.contactsDao().insertContact(
            ContactEntity(publicId = UUID.randomUUID().toString(), createdAt = 100, updatedAt = 100),
        )
        val fieldId = database.contactsDao().insertField(
            ContactFieldEntity(
                contactId = contactId,
                fieldType = "photo",
                value = reference,
                addedAt = 100,
            ),
        )
        return contactId to fieldId
    }

    private fun open(name: String): PersonalHubDatabase =
        Room.databaseBuilder(context, PersonalHubDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
}
