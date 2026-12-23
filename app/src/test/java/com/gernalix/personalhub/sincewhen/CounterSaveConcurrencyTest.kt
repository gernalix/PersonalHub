package com.gernalix.personalhub.sincewhen

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.personalhub.deleteSinceWhenCounter
import com.gernalix.personalhub.initializeHubContextRuntime
import com.gernalix.personalhub.resolveEntityIntent
import com.gernalix.personalhub.resolveHistoryUndoTarget
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.gernalix.personalhub.core.ui.R
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CounterSaveConcurrencyTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = PersonalHubDatabase.get(context)
    private val dao get() = db.sinceWhenCounterDao()
    private val tags get() = SharedTagEngine(db)

    @Before fun prepare() {
        resetDatabase()
        HubContextRuntime.initialize(context, emptyList())
    }

    @After fun resetDatabase() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun seededCounterSequencesKeepIdentitySourcesAndHistoryRouting() = runBlocking {
        initializeHubContextRuntime(context)
        val sql = db.openHelper.writableDatabase
        assertNull(resolveEntityIntent(context, HubEntityRef("sesso", "encounter", "synthetic"), HubDeepLinkContract.ACTION_EDIT))
        assertNull(resolveEntityIntent(context, HubEntityRef("shipments", "order", "synthetic"), HubDeepLinkContract.ACTION_EDIT))
        db.placeDao().upsertPlace(PlaceEntity(uuid = "synthetic-place", nickname = "Synthetic source"))
        for ((seed, mode) in listOf(17423 to CounterModes.SINCE_WHEN, 29351 to CounterModes.COUNTDOWN)) {
            val random = Random(seed)
            val module = if (mode == CounterModes.COUNTDOWN) "countdown" else "since_when"
            val tag = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Synthetic $seed")
            val draft = SinceWhenCounterEntity(title = "Initial $seed", initialTimestamp = 1_000, createdAt = 1_000,
                mode = mode, sourceEntityType = "places/place", sourceEntityId = "synthetic-place")
            val id = saveSinceWhenCounter(db, draft, setOf(tag.id), baseline = null)
            var expected = draft.title
            val identity = requireNotNull(dao.get(id)).canonicalId
            val filter = HistoryQueryCapsule.Filter(modules = setOf(module), entityId = identity)
            repeat(12) { step ->
                val before = requireNotNull(dao.get(id))
                val desired = "Edit $seed $step"
                if (random.nextBoolean()) {
                    saveSinceWhenCounter(db, before.copy(title = desired), setOf(tag.id),
                        SinceWhenEditBaseline(before, setOf(tag.id)))
                    expected = desired
                    assertFalse(deleteSinceWhenCounter(db, before))
                } else {
                    assertTrue(saveSinceWhenCounter(db, before, setOf(tag.id),
                        SinceWhenEditBaseline(before, setOf(tag.id))) == id)
                }
                val actual = requireNotNull(dao.get(id))
                assertEquals("seed=$seed step=$step", expected, actual.title)
                assertEquals(identity, actual.canonicalId)
                assertEquals(draft.sourceEntityId, actual.sourceEntityId)
                assertEquals(setOf(tag.id), tags.tags(ref(actual)).map { it.id }.toSet())
                val groups = HistoryQueryCapsule.page(sql, filter).groups
                assertTrue(groups.isNotEmpty())
                val counterGroups = groups.filter { group ->
                    MutationEventStore.byTransaction(sql, group.groupId).any { it.eventType.startsWith("$module.counter.") }
                }
                assertTrue(counterGroups.isNotEmpty())
                for (group in counterGroups) {
                    val target = resolveHistoryUndoTarget(sql, group.groupId)
                    val activity = (target as? MutationUndoTarget.Activity)?.let { db.activityDao().byId(it.activityId) }
                    assertNull("seed=$seed step=$step counter Undo source=${activity?.sourceTable} kind=${activity?.entityKind}", target)
                }
                sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            }
            val saved = requireNotNull(dao.get(id))
            assertNotNull(resolveEntityIntent(context, ref(saved), HubDeepLinkContract.ACTION_EDIT))
            assertTrue(deleteSinceWhenCounter(db, saved))
            assertFalse(deleteSinceWhenCounter(db, saved))
            assertNull(resolveEntityIntent(context, ref(saved), HubDeepLinkContract.ACTION_EDIT))
            val deletion = HistoryQueryCapsule.page(sql, filter).groups.single { group ->
                MutationEventStore.byTransaction(sql, group.groupId).any { it.eventType == "$module.counter.deleted" }
            }
            assertNull(resolveHistoryUndoTarget(sql, deletion.groupId))
            sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun counterAndTagWritesRollbackTogetherAndRetryKeepsIdentity() = runBlocking {
        val sql = db.openHelper.writableDatabase
        val tag = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Fault boundary")
        val draft = SinceWhenCounterEntity(title = "Synthetic creation", initialTimestamp = 1_000, createdAt = 1_000)
        fun rejectTagWrite() = sql.execSQL("""CREATE TRIGGER reject_counter_tag BEFORE INSERT ON hub_tag_assignments
            BEGIN SELECT RAISE(ABORT, 'synthetic tag write fault'); END""")
        fun counterEvents() = MutationEventStore.recent(sql).filter { it.entityKind == "since_when/counter" }
        rejectTagWrite()
        val create = runCatching { saveSinceWhenCounter(db, draft, setOf(tag.id), baseline = null) }
        assertTrue(create.exceptionOrNull().toString().contains("synthetic tag write fault"))
        assertTrue(dao.all().isEmpty())
        assertTrue(counterEvents().isEmpty())
        sql.execSQL("DROP TRIGGER reject_counter_tag")

        val id = saveSinceWhenCounter(db, draft, emptySet(), baseline = null)
        val original = requireNotNull(dao.get(id))
        val edit = original.copy(title = "Synthetic edit")
        val baseline = SinceWhenEditBaseline(original, emptySet())
        val captured = counterEvents()
        rejectTagWrite()
        val save = runCatching { saveSinceWhenCounter(db, edit, setOf(tag.id), baseline) }
        assertTrue(save.exceptionOrNull().toString().contains("synthetic tag write fault"))
        assertEquals(original, dao.get(id))
        assertTrue(tags.tags(ref(original)).isEmpty())
        assertEquals(captured, counterEvents())
        sql.execSQL("DROP TRIGGER reject_counter_tag")
        assertEquals(id, saveSinceWhenCounter(db, edit, setOf(tag.id), baseline))
        assertEquals(edit, dao.get(id))
        assertEquals(listOf(tag.id), tags.tags(ref(edit)).map { it.id })
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    @Test fun editingATitlePreservesConcurrentCounterAndTagChanges() = runBlocking {
        val initial = counter(CounterModes.COUNTDOWN)
        val target = ref(initial)
        val original = tags.getOrCreate(HubTagNamespaces.COUNTDOWN, "Original")
        val incoming = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Concurrent")
        tags.assign(target, setOf(original.id))
        val latest = initial.copy(description = "Concurrent description", sourceTimestampField = "corrected provenance")
        dao.update(latest)
        tags.remove(target, setOf(original.id))
        tags.assign(target, setOf(incoming.id))

        val baseline = SinceWhenEditBaseline(initial, setOf(original.id))
        saveSinceWhenCounter(db, initial.copy(title = "Edited title"), baseline.tagIds, baseline)

        assertEquals(latest.copy(title = "Edited title"), dao.get(initial.id))
        assertEquals(setOf(incoming.id), tags.tags(target).map { it.id }.toSet())
    }

    @Test fun editingTheSameFieldRejectsTheWholeStaleSave() = runBlocking {
        val initial = counter(CounterModes.SINCE_WHEN)
        val target = ref(initial)
        val newTag = tags.getOrCreate(HubTagNamespaces.SINCE_WHEN, "Draft only")
        val latest = initial.copy(title = "Concurrent title")
        dao.update(latest)

        val result = runCatching {
            saveSinceWhenCounter(
                db, initial.copy(title = "Draft title"), setOf(newTag.id), SinceWhenEditBaseline(initial, emptySet()),
            )
        }

        assertEquals(latest, dao.get(initial.id))
        assertTrue(result.exceptionOrNull() is SinceWhenCounterChanged)
        assertTrue(tags.tags(target).isEmpty())
    }

    @Test fun changingTagsAppliesOnlyTheDraftSelections() = runBlocking {
        val initial = counter(CounterModes.SINCE_WHEN)
        val target = ref(initial)
        val original = tags.getOrCreate(HubTagNamespaces.SINCE_WHEN, "Original")
        val untouched = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Untouched")
        val draft = tags.getOrCreate(HubTagNamespaces.SINCE_WHEN, "Selected in draft")
        val concurrent = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Selected elsewhere")
        tags.assign(target, setOf(original.id, untouched.id))
        tags.remove(target, setOf(untouched.id))
        tags.assign(target, setOf(concurrent.id))

        saveSinceWhenCounter(
            db, initial, setOf(untouched.id, draft.id), SinceWhenEditBaseline(initial, setOf(original.id, untouched.id)),
        )

        assertEquals(setOf(concurrent.id, draft.id), tags.tags(target).map { it.id }.toSet())
        assertEquals(initial, dao.get(initial.id))
    }

    @Test fun independentTimestampEditsCannotCreateAnInvalidInterval() = runBlocking {
        val initial = counter(CounterModes.SINCE_WHEN)
        val current = initial.copy(endTimestamp = 15_000)
        dao.update(current)
        val desired = initial.copy(initialTimestamp = 18_000)
        val result = runCatching {
            saveSinceWhenCounter(db, desired, emptySet(), SinceWhenEditBaseline(initial, emptySet()))
        }

        assertTrue(result.exceptionOrNull() is SinceWhenCounterChanged)
        assertEquals(current, dao.get(initial.id))
    }

    @Test fun aNewCountdownKeepsItsTagNamespaceAndGetsAnIdentity() = runBlocking {
        val tag = tags.getOrCreate(HubTagNamespaces.COUNTDOWN, "Countdown fixture")
        val draft = SinceWhenCounterEntity(title = "  New countdown  ", initialTimestamp = 10_000, createdAt = 5_000,
            mode = CounterModes.COUNTDOWN)
        val id = saveSinceWhenCounter(db, draft, setOf(tag.id), baseline = null)

        val saved = requireNotNull(dao.get(id))
        assertEquals("New countdown", saved.title)
        assertEquals(CounterModes.COUNTDOWN, saved.mode)
        assertTrue(saved.canonicalId.isNotBlank())
        assertEquals(listOf(tag.id), tags.tags(ref(saved)).map { it.id })
    }

    @Test fun aSaveConflictKeepsTheDraftOpen() {
        val initial = runBlocking { counter(CounterModes.COUNTDOWN) }
        var closed = false
        compose.setContent {
            MaterialTheme {
                SinceWhenEditorDialog(initial, onDismiss = { closed = true }, onSaved = { closed = true }, mode = initial.mode)
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("sincewhen-save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val title = compose.onNodeWithTag("sincewhen-title")
        title.performTextReplacement("Edited in the open draft")
        val current = initial.copy(title = "Changed before Save")
        runBlocking { dao.update(current) }
        compose.onNodeWithTag("sincewhen-save").performClick()

        val error = context.getString(R.string.since_when_editor_save_conflict)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(error)).fetchSemanticsNodes().isNotEmpty() }
        title.assertTextContains("Edited in the open draft")
        assertEquals(false, closed)
        assertEquals(current, runBlocking { dao.get(initial.id) })
    }

    private fun ref(counter: SinceWhenCounterEntity) = HubEntityRef("since_when", "counter", counter.canonicalId)

    private suspend fun counter(mode: String): SinceWhenCounterEntity {
        val value = SinceWhenCounterEntity(
            title = "Counter fixture",
            description = "Original description",
            initialTimestamp = 10_000,
            endTimestamp = 20_000,
            createdAt = 5_000,
            canonicalId = UUID.randomUUID().toString(),
            mode = mode,
        )
        return requireNotNull(dao.get(dao.insert(value)))
    }
}
