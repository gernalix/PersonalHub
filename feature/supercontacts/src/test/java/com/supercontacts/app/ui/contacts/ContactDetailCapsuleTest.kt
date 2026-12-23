package com.supercontacts.app.ui.contacts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.HubPhotoMediaStore
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.local.ContactEntity
import com.supercontacts.app.data.local.ContactEventEntity
import com.supercontacts.app.data.local.ContactInitiativeEntity
import com.supercontacts.app.data.repository.ContactStats
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactEditBaseline
import com.supercontacts.app.data.repository.ContactsRepository
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactDetailCapsuleTest {
    @Test fun switchingContactsClearsOldStatsAndUpdatesOnlyTheCurrentContact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "people-stats-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        val capsule = ContactDetailCapsule(ContactsRepository(db), context.contentResolver, ContactOperationStatusCapsule(), this)
        try {
            val dao = db.contactsDao()
            val first = dao.insertContact(ContactEntity(createdAt = 10, updatedAt = 11))
            val second = dao.insertContact(ContactEntity(createdAt = 20, updatedAt = 30))
            dao.insertEvent(event(first, "CONTACT_OPEN", 999))
            dao.insertEvent(event(second, "CONTACT_OPEN", 50))
            dao.insertEvent(event(second, "FIELD_OPEN", 90))
            dao.insertInitiative(ContactInitiativeEntity(contactId = second, timestampUtc = 60, initiativeType = "SELF"))
            dao.insertInitiative(ContactInitiativeEntity(contactId = second, timestampUtc = 70, initiativeType = "SELF"))
            dao.insertInitiative(ContactInitiativeEntity(contactId = second, timestampUtc = 80, initiativeType = "OTHER"))

            capsule.observeContact(first)
            withTimeout(5_000) { capsule.state.first { it.detail?.id == first && it.contactStats?.lastOpenedAt == 999L } }

            capsule.observeContact(second)
            assertNull(capsule.state.value.contactStats)
            assertNull(capsule.state.value.detail)
            val expected = ContactStats(null, 30L, 50L, 70L, 80L, 1, 20L)
            val current = withTimeout(5_000) { capsule.state.first { it.detail?.id == second && it.contactStats != null } }
            assertEquals(expected, current.contactStats)

            dao.insertEvent(event(second, "CONTACT_OPEN", 100))
            val updated = withTimeout(5_000) { capsule.state.first { it.contactStats?.openCount == 2 } }
            assertEquals(second, updated.detail?.id)
            assertEquals(expected.copy(lastOpenedAt = 100L, openCount = 2), updated.contactStats)

            dao.insertInitiative(ContactInitiativeEntity(contactId = second, timestampUtc = 110, initiativeType = "OTHER"))
            val revised = withTimeout(5_000) { capsule.state.first { it.contactStats?.lastOtherInitiativeAt == 110L } }
            assertEquals(expected.copy(lastOpenedAt = 100L, openCount = 2, lastOtherInitiativeAt = 110L), revised.contactStats)
        } finally {
            capsule.clearDetail()
            db.close()
            context.deleteDatabase(name)
        }
        assertEquals(ContactDetailState(), capsule.state.value)
    }

    @Test fun aFailedEditKeepsTheStagedPhotoForRetryAndRollsBackTheContact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "people-photo-retry-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        val repository = ContactsRepository(db)
        val status = ContactOperationStatusCapsule()
        val capsule = ContactDetailCapsule(repository, context.contentResolver, status, this)
        val photo = HubPhotoMediaStore.stageOriginal(byteArrayOf(1, 2, 3), "image/png")
        try {
            val id = repository.createContact(ContactInput(name = "Fixture original"))
            val detail = requireNotNull(repository.getContactById(id).first())
            val original = ContactEditBaseline(id, detail.publicId, detail.toInput())
            val edited = original.input.copy(name = "Fixture edited", photoPath = photo.reference)
            val sql = db.openHelper.writableDatabase
            sql.execSQL("""
                CREATE TRIGGER reject_fixture_people_photo BEFORE INSERT ON people_photos
                BEGIN SELECT RAISE(ABORT, 'Fixture photo write failed'); END
            """.trimIndent())
            val rejected = CompletableDeferred<Long?>()
            capsule.updateContact(original, edited) { rejected.complete(it) }
            assertNull(withTimeout(5_000) { rejected.await() })
            withTimeout(5_000) { status.state.first { !it.isSaving && it.errorMessage != null } }
            assertEquals(original.input, repository.getContactById(id).first()?.toInput())
            assertNotNull(HubPhotoMediaStore.staged(photo.reference))
            assertNull(withContext(Dispatchers.IO) { db.photoDao().find(photo.reference) })

            sql.execSQL("DROP TRIGGER reject_fixture_people_photo")
            val saved = CompletableDeferred<Long?>()
            capsule.updateContact(original, edited) { saved.complete(it) }
            assertEquals(id, withTimeout(5_000) { saved.await() })
            assertEquals(edited, repository.getContactById(id).first()?.toInput())
            assertEquals(photo.sha256, withContext(Dispatchers.IO) { db.photoDao().find(photo.reference)?.sha256 })
            assertNull(HubPhotoMediaStore.staged(photo.reference))
        } finally {
            HubPhotoMediaStore.discard(photo.reference)
            db.close()
            context.deleteDatabase(name)
        }
    }

    private fun event(id: Long, type: String, occurred: Long) = ContactEventEntity(
        contactId = id, entityType = "CONTACT", actionType = "OPENED", eventType = type, occurredAt = occurred,
    )
}
