package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubCreateRequest
import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubOpenTarget
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubTagBacklinksTest {
    private lateinit var context: Context
    private lateinit var database: PersonalHubDatabase

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = PersonalHubDatabase.get(context)
        HubContextRuntime.initialize(context, listOf(
            FakeAdapter("people", "person"),
            FakeAdapter("places", "place"),
            FakeAdapter("soldi", "transaction"),
        ))
    }

    @After fun tearDown() = runBlocking {
        database.hubContextDao().contextsByType(HubContextRuntime.FINANCE_TRANSACTION_CONTEXT_TYPE).forEach {
            runCatching { database.hubContextDao().deleteContext(it.id) }
        }
    }

    @Test fun transactionIsBacklinkedFromPersonPlaceAndEveryTagAndKeepsOriginalTarget() = runBlocking {
        val transaction = canonicalFixture(database, "soldi", "transaction", "tx-backlink")
        val person = canonicalFixture(database, "people", "person", "person-a")
        val place = canonicalFixture(database, "places", "place", "place-p")
        val first = requireNotNull(HubContextRuntime.tags().create(HubTagNamespaces.SOLDI, "Trip backlink").tag)
        val second = requireNotNull(HubContextRuntime.tags().create(HubTagNamespaces.SOLDI, "Shared backlink").tag)
        try {
            HubContextRuntime.saveFinanceTransactionLinksIfInitialized(transaction.canonicalId, person.canonicalId, place.canonicalId)
            HubContextRuntime.tags().assign(transaction, listOf(first.id, second.id))

            assertTrue(transaction in HubContextRuntime.linked(person).map { it.ref })
            assertTrue(transaction in HubContextRuntime.linked(place).map { it.ref })
            assertTrue(transaction in HubContextRuntime.linked(canonicalFixture(database, "tags", "tag", first.id)).map { it.ref })
            assertTrue(transaction in HubContextRuntime.linked(canonicalFixture(database, "tags", "tag", second.id)).map { it.ref })
            assertEquals(setOf(person, place, canonicalFixture(database, "tags", "tag", first.id), canonicalFixture(database, "tags", "tag", second.id)), HubContextRuntime.linked(transaction).map { it.ref }.toSet())
            assertEquals("personalhub://soldi/transaction/tx-backlink", HubContextRuntime.adapter("soldi", "transaction").openTarget(transaction.canonicalId)?.uri)
        } finally {
            HubContextRuntime.tags().clear(transaction)
            HubContextRuntime.tags().deleteUnused(first.id)
            HubContextRuntime.tags().deleteUnused(second.id)
        }
    }

    @Test fun resourcesUseTheSameSavedReferenceAcrossContextsAndNeverTheTitle() = runBlocking {
        val resources = ResourceHubAdapter(context)
        HubContextRuntime.initialize(context, listOf(
            FakeAdapter("people", "person"), FakeAdapter("places", "place"), resources,
        ))
        val person = canonicalFixture(database, "people", "person", "design-partner")
        val place = canonicalFixture(database, "places", "place", "design-studio")
        val other = canonicalFixture(database, "people", "person", "other-partner")
        val paper = requireNotNull(resources.create(HubCreateRequest("Sketch", mapOf("value" to "Draft one")))).ref
        val copy = requireNotNull(resources.create(HubCreateRequest("Sketch", mapOf("value" to "Draft two")))).ref
        val contexts = mutableListOf<String>()
        suspend fun links(owner: HubEntityRef) = HubValueBuilder().apply {
            record(HubValueRecord(owner, "Studio"))
            includeSharedValues(context, DatabaseProfiles.activeProfileId(context))
        }.build()
        try {
            contexts += HubContextRuntime.createContext(listOf(person to "anchor", paper to "attachment"))
            contexts += HubContextRuntime.createContext(listOf(person to "", paper to ""))
            contexts += HubContextRuntime.createContext(listOf(other to "anchor", copy to "attachment"))
            contexts += HubContextRuntime.createContext(
                listOf(person to "anchor", place to "participant", paper to "attachment"),
            )
            for (owner in listOf(person, place)) {
                val index = links(owner)
                val field = index.fields(owner).single { it.ref == paper }
                assertEquals("Sketch", field.label)
                assertFalse(field.personalTag)
                assertTrue(index.repeated(field))
                val matches = index.matches(field.key)
                assertEquals(2, matches.size)
                assertEquals(setOf(person, place), matches.map { it.ref }.toSet())
                assertEquals(setOf(person, place), matches.map { it.destination }.toSet())
            }
            val separate = links(other)
            assertFalse(separate.repeated(separate.fields(other).single { it.ref == copy }))
            HubContextRuntime.deleteContext(contexts.removeAt(contexts.lastIndex))
            val refreshed = links(person)
            assertEquals(listOf(person), refreshed.matches(HubValueKey.Entity(paper)).map { it.ref })
            assertFalse(refreshed.repeated(refreshed.fields(person).single { it.ref == paper }))
            assertTrue(links(place).fields(place).none { it.ref == paper })
        } finally {
            contexts.forEach { HubContextRuntime.deleteContext(it) }
            resources.delete(paper.canonicalId)
            resources.delete(copy.canonicalId)
        }
    }

    @Test fun universalFacetSearchCombinesTypedProvidersAndNamespaceScopedTags() = runBlocking {
        val tag = requireNotNull(HubContextRuntime.tags().create(HubTagNamespaces.SOLDI, "Alpha trip").tag)
        try {
            val page = HubContextRuntime.searchFacets("Alpha", HubTagNamespaces.SOLDI)
            val all = page.results
            assertFalse(page.incomplete)
            assertEquals(setOf("people", "places", "soldi", "tags"), all.map { it.summary.ref.moduleId }.toSet())
            assertTrue(all.first { it.summary.ref.moduleId == "tags" }.isTag)

            val tagOnly = HubContextRuntime.searchFacets("#Alpha", HubTagNamespaces.SOLDI).results
            assertEquals(listOf("tags"), tagOnly.map { it.summary.ref.moduleId }.distinct())
            assertEquals(tag.id, tagOnly.single().summary.ref.canonicalId)

            val limited = HubContextRuntime.searchFacets("Alpha", HubTagNamespaces.SOLDI,
                limit = 1, allowedModules = setOf("soldi"), allowTags = false)
            assertEquals(listOf("soldi"), limited.results.map { it.summary.ref.moduleId })
            assertFalse(limited.incomplete)
            val unavailableFilter = HubContextRuntime.searchFacets("Alpha", HubTagNamespaces.SOLDI,
                allowedModules = setOf("unknown-module"), allowTags = false)
            assertTrue(unavailableFilter.results.isEmpty())
        } finally {
            HubContextRuntime.tags().deleteUnused(tag.id)
        }
    }

    @Test fun aSelectedTagLeavesRoomForTheNextMatchInItsNamespace() = runBlocking {
        val tags = HubContextRuntime.tags()
        val selected = requireNotNull(tags.create(HubTagNamespaces.SOLDI, "Backfill Alpha").tag)
        val available = requireNotNull(tags.create(HubTagNamespaces.SOLDI, "Backfill Beta").tag)
        try {
            val page = HubContextRuntime.searchFacets(
                "#Backfill", HubTagNamespaces.SOLDI, limit = 1,
                excludedRefs = setOf(HubEntityRef("tags", "tag", selected.id)),
            )
            assertEquals(listOf(available.id), page.results.map { it.summary.ref.canonicalId })
            assertFalse(page.incomplete)
        } finally {
            tags.deleteUnused(selected.id)
            tags.deleteUnused(available.id)
        }
    }

    @Test fun composerHasFiveNewSuggestionsEvenWhenTheFirstFiftyMatchesAreAlreadyLinked() = runBlocking {
        val selected = List(50) { HubEntitySummary(HubEntityRef("people", "person", "selected-$it"), "Alice") }
        val available = List(5) { HubEntitySummary(HubEntityRef("people", "person", "new-$it"), "Alice $it") }
        HubContextRuntime.initialize(context, listOf(FakeAdapter("people", "person", selected + available)))
        val state = HubComposerState(null, null, selected.map { ComposerMember(it) },
            restoredQuery = "alice", restoredKind = "people/person")
        state.refresh()
        assertEquals(available, state.results)
        assertFalse(state.searchIncomplete)
    }

    private class FakeAdapter(
        override val moduleId: String,
        override val entityKind: String,
        private val searchRows: List<HubEntitySummary>? = null,
    ) : HubEntityAdapter {
        override val capabilities = setOf("facet")
        override suspend fun exists(canonicalId: String) = true
        override suspend fun lifecycle(canonicalId: String) = HubEntityLifecycle.ACTIVE
        override suspend fun summaries(canonicalIds: Set<String>) = canonicalIds.associateWith { id ->
            HubEntitySummary(HubEntityRef(moduleId, entityKind, id), id)
        }
        override suspend fun search(query: String, limit: Int) = searchRows?.take(limit)
            ?: listOf(HubEntitySummary(HubEntityRef(moduleId, entityKind, "$moduleId-$query"), query))
        override suspend fun openTarget(canonicalId: String) = HubOpenTarget("personalhub://$moduleId/$entityKind/$canonicalId")
    }
}
