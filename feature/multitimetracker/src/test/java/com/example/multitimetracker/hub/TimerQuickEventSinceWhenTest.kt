package com.example.multitimetracker.hub

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.persistence.QuickEventRepository
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TimerQuickEventSinceWhenTest {
    @Test
    @OptIn(CapsuleWriteApi::class)
    fun createdEventsResolveToPersistableCanonicalCounterSources() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PersonalHubDatabase.closeInstance()
        try {
            val repository = QuickEventRepository(context)
            val standalone = repository.createStandaloneEntry("Standalone event", 123456L)
            val reusable = repository.createStandaloneEntryWithReusableTemplate("Template event", 234567L)
            val templateId = checkNotNull(reusable.templateId)
            val custom = repository.insertEntry(templateId, null, "Custom event", 345678L, emptySet())
            val adapter = TimerQuickEventEntryHubAdapter(context)
            val identities = CanonicalIdentityCapsule(context)
            val dao = PersonalHubDatabase.get(context).sinceWhenCounterDao()

            for (id in listOf(standalone, reusable.entryId, custom)) {
                val event = checkNotNull(repository.readEntryById(id))
                val source = checkNotNull(adapter.sinceWhenSourceForLocalEntry(id))
                val canonicalId = identities.canonicalId("quick_event_entries", id)
                assertEquals("timer/quick_event_entry", source.entityType)
                assertEquals(canonicalId, source.entityId)
                assertNotEquals(id.toString(), source.entityId)
                assertEquals(event.title, source.defaultCounterTitle)
                val timestamp = source.timestampSources.single()
                assertEquals("event_date", timestamp.id)
                assertEquals(event.timestampMs, timestamp.timestamp)
                assertEquals(source, adapter.sinceWhenSource(canonicalId))
                val counterId = dao.insert(SinceWhenCounterEntity(
                    title = source.defaultCounterTitle,
                    initialTimestamp = timestamp.timestamp,
                    sourceEntityType = source.entityType,
                    sourceEntityId = source.entityId,
                    sourceTimestampField = timestamp.id,
                    createdAt = 456789L,
                ))
                assertEquals(counterId, dao.findSourceSnapshot(
                    source.entityType, source.entityId, timestamp.timestamp,
                )?.id)
            }
            repository.softDeleteEntry(standalone)
            assertNull(adapter.sinceWhenSourceForLocalEntry(standalone))
        } finally {
            PersonalHubDatabase.closeInstance()
        }
    }
}
