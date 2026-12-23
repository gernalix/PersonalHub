package com.gernalix.luoghi

import com.gernalix.luoghi.data.PlaceAliasEntity
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceIdentity
import org.junit.Assert.*
import org.junit.Test

class PlaceIdentityTest {
    private val store = PlaceEntity(uuid = "manual", nickname = "Lidl",
        address = "Testvej 1, 2200 København, Denmark", lat = 55.67, lon = 12.56, sourceApp = "Luoghi")
    private val imported = store.copy(uuid = "imported", nickname = "Lidl Supermarked", sourceApp = "Google Timeline")

    @Test fun nameVariantsResolveWithoutMergingOtherStores() {
        assertTrue(PlaceIdentity.matches(imported.nickname, imported.address, imported.lat, imported.lon, store, emptyList()))
        assertTrue(PlaceIdentity.matches("Lidl København", store.address, store.lat, store.lon, store, emptyList()))
        assertFalse(PlaceIdentity.matches("Netto", store.address, store.lat, store.lon, store, emptyList()))
        assertFalse(PlaceIdentity.matches("Lidl", "Testvej 2, 2200 København, Denmark", store.lat, store.lon, store, emptyList()))
        assertFalse(PlaceIdentity.matches("Lidl", store.address, 55.69, store.lon, store, emptyList()))
        val pairs = PlaceIdentity.pairs(listOf(store, imported, store.copy(uuid = "other", nickname = "Netto")))
        val safe = PlaceIdentity.safePairs(pairs)
        assertEquals(1, safe.size)
        assertEquals("manual", safe.single().target.uuid)
        assertEquals("imported", safe.single().source.uuid)
        assertTrue(pairs.any { !it.strong })
    }

    @Test fun approvedAliasAndAmbiguousIdentity() {
        val alias = PlaceAliasEntity(placeUuid = store.uuid, alias = "Local grocery")
        assertEquals(listOf(store), PlaceIdentity.candidates("Local grocery", store.address, store.lat, store.lon, listOf(store), listOf(alias)))
        assertTrue(PlaceIdentity.candidates("Local grocery", store.address, store.lat, store.lon, listOf(store),
            listOf(alias.copy(appScope = "Some other app"))).isEmpty())
        assertTrue(PlaceIdentity.safePairs(PlaceIdentity.pairs(listOf(store, imported, imported.copy(uuid = "third")))).isEmpty())
    }

    @Test fun nearbyButNotSameAddressCannotMerge() {
        val other = imported.copy(address = "Testvej 3, 2200 København, Denmark")
        assertTrue(PlaceIdentity.safePairs(PlaceIdentity.pairs(listOf(store, other))).isEmpty())
    }
}
