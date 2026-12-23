package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.HubTagKinds
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedTagEngineTest {
    private lateinit var context: Context
    private lateinit var database: PersonalHubDatabase
    private lateinit var engine: SharedTagEngine

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = PersonalHubDatabase.openTemporary(context, "shared-tag-engine-test.db")
        engine = SharedTagEngine(database)
    }

    @After fun tearDown() {
        database.close()
        context.deleteDatabase("shared-tag-engine-test.db")
    }

    @Test fun editTagPreservesIdentityLinksAliasesAndConcurrentUsageMetadata() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.PEOPLE, "Original edit").tag)
        val person = canonicalFixture(database, "people", "person", "edit-owner")
        engine.assign(person, listOf(original.id))
        engine.addAlias(original.id, "Kept alias")
        val current = requireNotNull(database.hubTagDao().tag(original.id))
        val aliases = engine.aliases(original.id)
        val count = editEvents(original.id)
        assertEquals(HubTagEditResult.Saved, engine.editTag(original, "New name", " Description ", "🌿", "#008800"))
        val saved = requireNotNull(database.hubTagDao().tag(original.id))
        assertEquals("New name", saved.name); assertEquals("Description", saved.description)
        assertEquals("🌿", saved.icon); assertEquals("#008800", saved.color)
        assertEquals(current, saved.copy(name = current.name, normalizedName = current.normalizedName,
            description = current.description, icon = current.icon, color = current.color, updatedAt = current.updatedAt))
        assertEquals(aliases, engine.aliases(original.id))
        assertEquals(listOf(original.id), engine.tags(person).map { it.id })
        assertEquals(count + 1, editEvents(original.id))
    }

    @Test fun localUndoRestoresEditedTagWithoutChangingAliasesOrAssignments() = runBlocking {
        val tag = requireNotNull(engine.create(HubTagNamespaces.PEOPLE, "Original undo").tag)
        val person = canonicalFixture(database, "people", "person", "undo-owner")
        engine.assign(person, listOf(tag.id))
        engine.addAlias(tag.id, "Kept alias")
        val before = requireNotNull(database.hubTagDao().tag(tag.id))
        val aliases = engine.aliases(tag.id)
        assertEquals(HubTagEditResult.Saved, engine.editTag(before, "Changed undo", "Description", "🌿", "green"))
        val sql = database.openHelper.writableDatabase
        val event = com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore.recent(sql)
            .first { it.entityType == "tag" && it.entityId == tag.id }
        assertEquals(com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget.Local(event.transactionId),
            com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver.resolve(sql, event.transactionId))
        assertTrue(com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine.undo(database, event.transactionId)
            is com.gernalix.personalhub.core.database.HubActivityUndoResult.Success)
        assertEquals(before, database.hubTagDao().tag(tag.id))
        assertEquals(aliases, engine.aliases(tag.id))
        assertEquals(listOf(tag.id), engine.tags(person).map { it.id })
    }

    @Test fun localUndoNameCollisionRejectsEveryFieldWithoutChangingEitherTag() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Original undo").tag)
        assertEquals(HubTagEditResult.Saved, engine.editTag(original, "Renamed undo", "Changed description", "x", "red"))
        val changed = requireNotNull(database.hubTagDao().tag(original.id))
        val sql = database.openHelper.writableDatabase
        val transaction = com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore.recent(sql)
            .first { it.entityType == "tag" && it.entityId == original.id }.transactionId
        val other = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Original undo").tag)
        assertTrue(com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine.undo(database, transaction)
            is com.gernalix.personalhub.core.database.HubActivityUndoResult.Conflict)
        assertEquals(changed, database.hubTagDao().tag(original.id))
        assertEquals(other, database.hubTagDao().tag(other.id))
        assertTrue(com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore.byTransaction(sql, transaction).all { it.revertedBy == null })
    }

    @Test fun editTagDuplicateNameRejectsAllChangesAtomically() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.PEOPLE, "Original").tag)
        engine.create(HubTagNamespaces.PEOPLE, "Taken")
        assertEquals(HubTagEditResult.Duplicate, engine.editTag(original, " TAKEN ", "Must not save", "x", "red"))
        assertEquals(original, database.hubTagDao().tag(original.id))
    }

    @Test fun editTagRejectsStaleEditableFieldsWithoutOverwritingNewerValues() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Original").tag)
        engine.rename(original.id, "Changed elsewhere")
        val current = database.hubTagDao().tag(original.id)
        assertEquals(HubTagEditResult.Changed, engine.editTag(original, "Old editor", "Old draft", null, null))
        assertEquals(current, database.hubTagDao().tag(original.id))
    }

    @Test fun editTagDoesNotRecreateDeletedTag() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Deleted").tag)
        assertEquals(1, database.hubTagDao().deleteUnused(original.id))
        assertEquals(HubTagEditResult.Missing, engine.editTag(original, "Recreate", null, null, null))
        assertNull(database.hubTagDao().tag(original.id))
    }

    @Test fun editTagNoopAndInvalidNameDoNotWriteExtraHistory() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Unchanged").tag)
        val count = editEvents(original.id)
        assertEquals(HubTagEditResult.Saved, engine.editTag(original, original.name, "", "", ""))
        assertEquals(HubTagEditResult.Invalid, engine.editTag(original, " ", null, null, null))
        assertEquals(original, database.hubTagDao().tag(original.id))
        assertEquals(count, editEvents(original.id))
    }

    private fun editEvents(id: String): Int = database.openHelper.readableDatabase.query(
        "SELECT count(*) FROM mutation_events WHERE entity_type='tag' AND entity_id=?", arrayOf(id),
    ).use { it.moveToFirst(); it.getInt(0) }

    @Test fun tagTargetRetainsAnOpaqueIdentityContainingUriReservedCharacters() = runBlocking {
        val id = "legacy/tag?name#part+space value"
        val target = requireNotNull(HubTagAdapter(context).openTarget(id))
        assertEquals(id, android.net.Uri.parse(target.uri).lastPathSegment)
        assertNull(android.net.Uri.parse(target.uri).fragment)
    }

    @Test fun globalTagSearchFindsNamesAndAliasesAcrossNamespacesWithinTheLimit() = runBlocking {
        val dao = database.hubTagDao()
        val adapter = HubTagAdapter(context, dao)
        val pinned = engine.createStable("global-search-pinned", HubTagNamespaces.PEOPLE, "Pinned tag")
        val used = engine.createStable("global-search-used", HubTagNamespaces.PLACES, "Berg QÚ_%")
        val other = engine.createStable("global-search-other", HubTagNamespaces.SOLDI, "Élan QÚ_%")
        val later = engine.createStable("global-search-later", HubTagNamespaces.GLOBAL, "Öresund QÚ_%")
        val archived = engine.createStable("global-search-archived", HubTagNamespaces.PEOPLE, "Archived tag")
        val unrelated = engine.createStable("global-search-unrelated", HubTagNamespaces.PEOPLE, "QÚxy")
        engine.addAlias(pinned.id, "QÚ_% first alias")
        engine.addAlias(pinned.id, "QÚ_% second alias")
        engine.addAlias(archived.id, "QÚ_% archived alias")
        dao.upsert(listOf(pinned.copy(pinned = true), used.copy(usageCount = 4), archived.copy(archived = true)))

        assertEquals(listOf(pinned.id, used.id, other.id), adapter.search("#Ｑú_%", 3).map { it.ref.canonicalId })
        assertEquals(listOf(pinned.id, used.id, other.id, later.id), adapter.search("#Ｑú_%", 10).map { it.ref.canonicalId })
        assertEquals(setOf(pinned.id, used.id, other.id, later.id, unrelated.id), adapter.search("", 10).map { it.ref.canonicalId }.toSet())
        assertTrue(adapter.search("QÚ_%", 0).isEmpty())
    }

    @Test fun tagSummariesResolveMultipleBatchesAndOmitMissingIds() = runBlocking {
        val adapter = HubTagAdapter(context, database.hubTagDao())
        val active = engine.createStable("summary-active", HubTagNamespaces.PEOPLE, "Active")
        val archived = engine.createStable("summary-archived", HubTagNamespaces.PLACES, "Archived")
        engine.archive(archived.id, true)
        val requested = (listOf(active.id) + List(999) { "missing-$it" } + archived.id).toSet()

        val summaries = adapter.summaries(requested)

        assertEquals(setOf(active.id, archived.id), summaries.keys)
        assertEquals(HubEntityLifecycle.ACTIVE, summaries[active.id]?.lifecycle)
        assertEquals(HubEntityLifecycle.ARCHIVED, summaries[archived.id]?.lifecycle)
        assertTrue(adapter.summaries(emptySet()).isEmpty())
    }

    @Test fun editTagPreservesUnchangedRawLegacyFieldsInsteadOfNormalizingThemOnSave() = runBlocking {
        val original = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Raw fields", description = "", icon = " ", color = "").tag)
        val count = editEvents(original.id)
        assertEquals(HubTagEditResult.Saved, engine.editTag(original, original.name, "", " ", ""))
        assertEquals(original, database.hubTagDao().tag(original.id))
        assertEquals(count, editEvents(original.id))
        assertEquals(HubTagEditResult.Saved, engine.editTag(original, original.name, "Changed", " ", ""))
        val saved = requireNotNull(database.hubTagDao().tag(original.id))
        assertEquals(" ", saved.icon); assertEquals("", saved.color); assertEquals("Changed", saved.description)
    }

    @Test fun namespaceIsolationGlobalCompatibilityAndBooleanFilters() = runBlocking {
        val people = requireNotNull(engine.create(HubTagNamespaces.PEOPLE, "Holiday").tag)
        val places = requireNotNull(engine.create(HubTagNamespaces.PLACES, "Holiday").tag)
        val global = requireNotNull(engine.create(HubTagNamespaces.GLOBAL, "Shared").tag)
        val person = canonicalFixture(database, "people", "person", "p1")
        val place = canonicalFixture(database, "places", "place", "l1")

        engine.assign(person, listOf(people.id, global.id))
        engine.assign(place, listOf(places.id, global.id))
        assertEquals(setOf(people.id, global.id), engine.tags(person).map { it.id }.toSet())
        assertEquals(setOf(places.id, global.id), engine.tags(place).map { it.id }.toSet())
        assertFails { engine.assign(person, listOf(places.id)) }
        assertTrue(engine.matches(person, HubTagFilter(include = setOf(people.id, global.id))))
        assertTrue(engine.matches(person, HubTagFilter(include = setOf(places.id, people.id), mode = HubTagMatchMode.OR)))
        assertFalse(engine.matches(person, HubTagFilter(exclude = setOf(global.id))))
        assertFalse(engine.matches(person, HubTagFilter(noTags = true)))
        assertTrue(engine.matches(canonicalFixture(database, "people", "person", "untagged"), HubTagFilter(noTags = true)))
    }

    @Test fun countdownSharesCountersButKeepsTagsAndHistorySeparate() = runBlocking {
        val dao = database.sinceWhenCounterDao()
        val sinceId = dao.insert(com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity(title = "Since", initialTimestamp = 1, createdAt = 1))
        val countdownId = dao.insert(com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity(title = "Countdown", initialTimestamp = 2, createdAt = 1,
            mode = com.gernalix.personalhub.contracts.database.CounterModes.COUNTDOWN))
        val since = requireNotNull(dao.get(sinceId))
        val countdown = requireNotNull(dao.get(countdownId))
        val sinceRef = HubEntityRef("since_when", "counter", since.canonicalId)
        val countdownRef = HubEntityRef("since_when", "counter", countdown.canonicalId)
        val sinceTag = engine.getOrCreate(HubTagNamespaces.SINCE_WHEN, "Focus")
        val countdownTag = engine.getOrCreate(HubTagNamespaces.COUNTDOWN, "Focus")
        val timerTag = engine.getOrCreate(HubTagNamespaces.TIMER_NOW, "Focus")
        engine.assign(sinceRef, listOf(sinceTag.id))
        engine.assign(countdownRef, listOf(countdownTag.id))
        assertFails { engine.assign(countdownRef, listOf(sinceTag.id)) }
        assertFails { engine.assign(sinceRef, listOf(countdownTag.id)) }
        assertFails { engine.assign(countdownRef, listOf(timerTag.id)) }
        val sql = database.openHelper.readableDatabase
        val filter = com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule.Filter(modules = setOf("countdown"))
        val query = com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
        assertEquals(listOf(countdown.canonicalId), query.records(sql, filter).groups.map { it.groupId })
        assertTrue(query.page(sql, filter).groups.isNotEmpty())
        assertTrue(query.page(sql, filter).groups.all { it.module == "countdown" })
        assertEquals(setOf(countdownTag.id), engine.tags(countdownRef).map { it.id }.toSet())
        dao.delete(countdown)
        assertTrue(query.records(sql, filter).groups.isEmpty())
        assertTrue(query.page(sql, filter).groups.isNotEmpty())
        assertEquals(setOf(sinceTag.id), engine.tags(sinceRef).map { it.id }.toSet())
    }

    @Test fun timerNamespacesRemainIndependentForRenameArchiveDeleteAndMerge() = runBlocking {
        val now = engine.createStable("timer.now:7", HubTagNamespaces.TIMER_NOW, "Focus")
        val events = engine.createStable("timer.events:7", HubTagNamespaces.TIMER_EVENTS, "Focus")
        val since = engine.createStable("timer.since_when:7", HubTagNamespaces.SINCE_WHEN, "Focus")
        engine.assign(canonicalFixture(database, "timer", "session", "1"), listOf(now.id))
        engine.assign(canonicalFixture(database, "timer", "quick_event_entry", "2"), listOf(events.id))
        engine.assign(canonicalFixture(database, "timer", "life_period", "3"), listOf(since.id))

        engine.rename(now.id, "Deep focus")
        engine.archive(events.id, true)
        assertEquals("Deep focus", database.hubTagDao().tag(now.id)?.name)
        assertEquals("Focus", database.hubTagDao().tag(events.id)?.name)
        assertEquals("Focus", database.hubTagDao().tag(since.id)?.name)
        assertTrue(database.hubTagDao().tag(events.id)?.archived == true)
        assertFalse(database.hubTagDao().tag(since.id)?.archived == true)
        assertFails { engine.merge(now.id, events.id) }
        assertFalse(engine.deleteUnused(now.id))
        engine.remove(canonicalFixture(database, "timer", "life_period", "3"), listOf(since.id))
        assertTrue(engine.deleteUnused(since.id))
        assertNull(database.hubTagDao().tag(since.id))
        assertNotNull(database.hubTagDao().tag(events.id))
    }

    @Test fun normalizationAliasesDuplicatePreventionAndSameNamespaceMerge() = runBlocking {
        val canonical = requireNotNull(engine.create(HubTagNamespaces.SOLDI, "Copenhagen").tag)
        assertEquals(canonical.id, engine.create(HubTagNamespaces.SOLDI, "  COPENHAGEN ").exactDuplicate?.id)
        engine.addAlias(canonical.id, "CPH")
        assertEquals(canonical.id, engine.search(HubTagNamespaces.SOLDI, "cph").single().id)
        val duplicate = requireNotNull(engine.create(HubTagNamespaces.SOLDI, "København", acceptNearDuplicate = true).tag)
        val transaction = canonicalFixture(database, "soldi", "transaction", "tx-1")
        engine.assign(transaction, listOf(duplicate.id))
        engine.merge(duplicate.id, canonical.id)
        assertEquals(listOf(canonical.id), engine.tags(transaction).map { it.id })
        assertNull(database.hubTagDao().tag(duplicate.id))
    }

    @Test fun searchTreatsSqlPatternCharactersAsLiteralTextInNamesAndAliases() = runBlocking {
        val percent = engine.createStable("literal-percent", HubTagNamespaces.SOLDI, "Fees 20%")
        val alias = engine.createStable("literal-alias", HubTagNamespaces.SOLDI, "Folder tag")
        engine.createStable("literal-unrelated", HubTagNamespaces.SOLDI, "Fees 200")
        engine.createStable("literal-other-namespace", HubTagNamespaces.PLACES, "Other 20%")
        val archived = engine.createStable("literal-archived", HubTagNamespaces.SOLDI, "Archived 20%")
        engine.archive(archived.id, true)
        engine.addAlias(alias.id, "folder_name")
        engine.addAlias(alias.id, "folder\\name")

        assertEquals(listOf(percent.id), engine.search(HubTagNamespaces.SOLDI, "#%").map { it.id })
        assertEquals(listOf(alias.id), engine.search(HubTagNamespaces.SOLDI, "_").map { it.id })
        assertEquals(listOf(alias.id), engine.search(HubTagNamespaces.SOLDI, "\\").map { it.id })
        assertEquals(listOf(alias.id), engine.search(HubTagNamespaces.SOLDI, "FOLDER_").map { it.id })
    }

    @Test fun refreshUsageDoesNotRewriteTagsWhenDerivedValuesAreAlreadyCurrent() = runBlocking {
        val tag = engine.createStable("timer.now:99", HubTagNamespaces.TIMER_NOW, "Stable")
        engine.assign(canonicalFixture(database, "timer", "session", "99"), listOf(tag.id))
        val sqlite = database.openHelper.writableDatabase
        fun totalChanges(): Long = sqlite.query("SELECT total_changes()").use { it.moveToFirst(); it.getLong(0) }
        val before = totalChanges()

        database.hubTagDao().refreshUsage()

        assertEquals(before, totalChanges())
    }

    @Test fun soldiCategoryIsTypedAndLimitedToOnePrimaryAssignment() = runBlocking {
        val food = requireNotNull(engine.create(HubTagNamespaces.SOLDI_CATEGORY, "Food", kind = HubTagKinds.CATEGORY).tag)
        val travel = requireNotNull(engine.create(HubTagNamespaces.SOLDI_CATEGORY, "Travel", kind = HubTagKinds.CATEGORY).tag)
        val transaction = canonicalFixture(database, "soldi", "transaction", "tx-category")
        engine.assign(transaction, listOf(food.id))
        assertFails { engine.assign(transaction, listOf(travel.id)) }
        engine.replace(transaction, HubTagNamespaces.SOLDI_CATEGORY, listOf(travel.id))
        assertEquals(listOf(travel.id), engine.tags(transaction).map { it.id })
        assertEquals(HubTagKinds.CATEGORY, database.hubTagDao().tag(travel.id)?.kind)
    }

    private suspend fun assertFails(block: suspend () -> Unit) {
        var failed = false
        try { block() } catch (_: Exception) { failed = true }
        assertTrue("Expected failure", failed)
    }
}
