package com.gernalix.personalhub.sesso

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryCommitMeta
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessoStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database get() = PersonalHubDatabase.get(context)
    private val sql get() = database.openHelper.writableDatabase

    @Test fun negativeCharacteristicsAreSeparateFromUnknownAndMediaReferencesStayPrivate() {
        val zone = ZoneId.of("UTC")
        val time = 1_800_000_012_345L
        val row = SessoForm.record(SessoForm.initial(null, time, zone), null, time, zone)
        val no = row.copy(dolore = false, video = "https://example.org/private", audio = null).characteristics(context)
        val yes = row.copy(dolore = true).characteristics(context)
        assertFalse(row.copy(dolore = null).characteristics(context).any { it.field == "pain" })
        assertFalse(no.single { it.field == "pain" }.key == yes.single { it.field == "pain" }.key)
        assertEquals("No pain", no.single { it.field == "pain" }.label)
        assertTrue(no.any { it.field == "video" })
        assertFalse(no.any { it.field == "audio" || it.label.contains("://") })
    }

    @Test fun groupReferencesRequireTwoDistinctRowsAndKeepIndependentMeanings() {
        val time = 1_800_000_012_345L
        val zone = ZoneId.of("UTC")
        val item = SessoForm.record(SessoForm.initial(null, time, zone), null, time, zone)
            .copy(sesh_id = "First", orgia_id = "First", cruising_id = "Only one", workflowy = "https://example.org/private",
                chiacchiere = null, libido = false, overdose = true, droghe_offerte = false, fine = time + 3600000)
        val index = com.gernalix.personalhub.core.hubcontext.HubValueBuilder().apply {
            loadEncounters(context, SessoState("demo",listOf(item, item.copy(id="other",cruising_id=null)), SessoCatalog(),null))
        }.build()
        val ref = encounterRef(item.id)
        assertTrue(index.repeated(index.field(ref,"encounter.sesh")))
        assertFalse(index.field(ref,"encounter.sesh")?.key == index.field(ref,"encounter.group")?.key)
        assertTrue(index.field(ref,"encounter.cruising") == null)
        assertTrue(index.field(ref,"encounter.conversation") == null)
        assertEquals("No libido",index.field(ref,"encounter.libido")?.label)
        assertEquals("No substances offered",index.field(ref,"encounter.offered")?.label)
        assertEquals("Overdose",index.field(ref,"encounter.overdose")?.label)
        assertTrue(index.repeated(index.field(ref,"calendar.duration")))
        assertTrue(index.repeated(index.field(ref,"encounter.notes")))
        assertFalse(index.fields(ref).any { it.label.contains("://") })
    }

    @Before fun setup() {
        DatabaseGate.resume()
        cleanDatabase()
    }

    @After fun cleanDatabase() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun staleDeleteAndFailedDraftConsumptionLeaveTheCommittedRecordIntact() = runBlocking(Dispatchers.IO) {
        val store = SessoStore(context)
        val profile = DatabaseProfiles.activeProfileId(context)
        val zone = ZoneId.of("UTC")
        val time = 1_800_000_012_345L
        val original = SessoForm.record(SessoForm.initial(null, time, zone), null, time, zone)
        GitDataTracking.install(sql, enqueueAll = false)
        store.save(profile, original, original = null, consumeDraft = false)
        val edited = original.copy(notes = "Synthetic edit", updated_at = time + 1)
        sql.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('sesso.draft.v1','{}')")
        sql.execSQL("""CREATE TRIGGER fail_synthetic_draft_consumption BEFORE DELETE ON hub_preferences
            WHEN OLD.namespace='sesso.draft.v1' BEGIN SELECT RAISE(ABORT,'synthetic draft failure'); END""")
        try {
            assertThrows(SQLiteConstraintException::class.java) {
                store.save(profile, edited, original, consumeDraft = true)
            }
            assertEquals(original, database.sexEncounterDao().byId(original.id))
            assertEquals("{}", draft())
        } finally {
            sql.execSQL("DROP TRIGGER fail_synthetic_draft_consumption")
        }

        store.save(profile, edited, original, consumeDraft = true)
        assertNull(draft())
        assertThrows(IllegalArgumentException::class.java) { store.delete(profile, original) }
        assertEquals(edited, database.sexEncounterDao().byId(original.id))
        store.delete(profile, edited)
        assertThrows(IllegalArgumentException::class.java) { store.delete(profile, edited) }
        assertNull(database.sexEncounterDao().byId(original.id))
        val journal = GitDataTracking.events(sql).filter { it.table == "sex_encounters" }
        assertEquals(listOf("DELETE", "INSERT", "UPDATE"), journal.map { it.operation }.sorted())
        GitHistoryStore.indexCommitted(sql, journal, journal.map {
            GitHistoryCommitMeta(it.id, "synthetic.jsonl", if (it.operation == "UPDATE") "notes" else "id")
        }, "synthetic")
        for (entry in journal) {
            val group = HistoryQueryCapsule.page(sql, HistoryQueryCapsule.Filter(eventId = entry.id)).groups.single()
            assertEquals("git", group.source)
            assertEquals("hub", group.module)
            val unavailable = assertThrows(IllegalStateException::class.java) { GitHistory.previewRevert(context, entry.id) }
            assertEquals("Historical details have not been preserved locally", unavailable.message)
        }
        assertTrue(HistoryQueryCapsule.page(sql, HistoryQueryCapsule.Filter(modules = setOf("sesso"))).groups.isEmpty())
        DatabaseGate.access {
            sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
    }

    private fun draft(): String? = sql.query("SELECT json FROM hub_preferences WHERE namespace='sesso.draft.v1'")
        .use { if (it.moveToFirst()) it.getString(0) else null }
}
