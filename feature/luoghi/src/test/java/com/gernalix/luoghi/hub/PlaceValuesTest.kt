package com.gernalix.luoghi.hub

import com.gernalix.luoghi.capsules.visits.VisitPairingStatus
import com.gernalix.luoghi.capsules.visits.VisitUiModel
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceValuesTest {
    private fun place(id: String, provider: String, city: String = "Nord"): HubPlaceAddress {
        val metadata = JSONObject().put("name", provider).put("category", "shop").put("type", "coffee_shop")
            .put("extratags", JSONObject().put("brand", "Beans"))
        return HubPlaceAddress(HubEntityRef("places", "place", id), "Cafe", "Maple 14, $city",
            HubAddress("Maple", "14", "Canals", city, "Denmark", "dk"), metadata)
    }

    @Test fun sameNameDoesNotJoinVenuesOrMakeAnUnverifiedNeighbourAChain() {
        val first = place("a", "Cafe")
        val second = place("b", "Cafe", "South")
        val neighbour = place("c", "Unrelated")
        val index = HubValueBuilder().apply {
            for (p in listOf(first, second, neighbour)) record(HubValueRecord(p.ref, p.name), p.placeFields())
        }.build()
        fun ids(field: String) = index.matches(index.field(first.ref, field)!!.key).map { it.ref.canonicalId }.toSet()
        assertEquals(setOf("a", "b"), ids("place.type"))
        assertEquals(setOf("a", "b"), ids("place.brand"))
        assertEquals(setOf("a", "c"), ids("address.road"))
        assertEquals(setOf("a", "c"), ids("address.neighbourhood"))
        assertEquals(3, ids("address.country").size)
        assertTrue(index.fields(first.ref).none { it.label == first.name || it.field.endsWith("building") })
        assertNull(index.field(neighbour.ref, "place.brand"))
        assertNull(index.field(neighbour.ref, "place.type"))
    }

    @Test fun visitIdentityDistinguishesLocationsAndKeepsTheOriginalTimerSession() {
        val visit = VisitUiModel(
            stableId = "session:v", sessionUuid = "v", placeId = "a", placeName = "Cafe", address = null,
            checkInEventId = 1L, checkOutEventId = 2L, checkInEventUuid = "in", checkOutEventUuid = "out",
            startedAt = 1000L, endedAt = 2000L, durationMs = 1000L, isActive = false,
            pairingStatus = VisitPairingStatus.PAIRED, anomalies = emptySet(), underlyingEventIds = listOf(1L, 2L),
        )
        assertEquals(HubEntityRef("places", "visit", "v/a"), visitRef(visit))
        assertNotEquals(visitRef(visit), visitRef(visit.copy(placeId = "b")))
        val projected = visit.copy(stableId = "hub:context", checkInEventId = null, checkOutEventId = null,
            checkInEventUuid = null, checkOutEventUuid = null, underlyingEventIds = emptyList())
        assertEquals(HubEntityRef("timer", "session", "v"), visitRef(projected))
    }

    @Test fun exactLookupAndAddressAreasPreserveVenueIdsAndCountryScopes() {
        val north = place("a","Cafe")
        val duplicate = north.copy(ref=HubEntityRef("places","place","b"))
        val foreign = north.copy(ref=HubEntityRef("places","place","c"),parts=north.parts.copy(country="Sweden",countryCode="SE"))
        north.metadata!!.put("address",JSONObject().put("postcode","2150").put("municipality","North"))
        val index = HubValueBuilder().apply {
            for (p in listOf(north,duplicate,foreign)) record(HubValueRecord(p.ref,p.name),p.extraLocationValues())
        }.build()
        val name = index.field(north.ref,"place.name")!!
        assertNull(name.ref)
        assertEquals(3,index.matches(name.key).size)
        for (f in listOf("place.postcode", "place.municipality", "address.building")) {
            assertEquals(2,index.matches(index.field(north.ref,f)!!.key).size)
        }
        assertTrue(place("other","Elsewhere").extraLocationValues().none { it.field=="place.category" })
    }
}
