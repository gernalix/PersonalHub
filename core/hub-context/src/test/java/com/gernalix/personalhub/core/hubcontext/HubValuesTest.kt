package com.gernalix.personalhub.core.hubcontext

import com.gernalix.personalhub.contracts.database.HubEntityRef
import org.junit.Assert.*
import org.junit.Test

class HubValuesTest {
    @Test fun dateQueriesTraverseAllPagesAndExcludeEarlierIntervals() = kotlinx.coroutines.runBlocking {
        val owner = HubEntityRef("places", "place", "a")
        val source = object : HubTemporalProvider {
            override val moduleId = "places"
            override suspend fun queryTemporal(query: HubTemporalQuery): HubTemporalPage {
                fun visit(id: String, start: Long) = HubTemporalRecord(
                    moduleId, "visit", id, HubTemporalKind.INTERVAL, start, start + 4, id, entityRef = owner,
                )
                return if (query.cursor == null) HubTemporalPage(listOf(visit("old", 9), visit("now", 10)), "next")
                else HubTemporalPage(listOf(visit("later", 18), visit("tomorrow", 20)))
            }
        }
        val rows = mutableListOf<HubValueRecord>()
        source.readDay(10, 20) { rows.add(it) }
        assertEquals(listOf("now/a", "later/a"), rows.map { it.ref.canonicalId })
        assertTrue(rows.all { it.destination == owner })
    }

    @Test fun civilDaysUseTheIsoWeekYearAndSeparateDurationsFromPlans() {
        fun fields(date: String) = dayFields(java.time.LocalDate.parse(date)) { it.toString() }.associateBy { it.field }
        val end = fields("2024-12-30")
        val start = fields("2025-01-01")
        assertEquals(end["calendar.week"]?.key,start["calendar.week"]?.key)
        assertNotEquals(end["calendar.date"]?.key,start["calendar.date"]?.key)
        assertNotEquals(end["calendar.year"]?.key,start["calendar.year"]?.key)
        assertEquals(end["calendar.weekday"]?.key,fields("2025-01-06")["calendar.weekday"]?.key)
        assertEquals(hubDuration(60250).key,hubDuration(60000).key)
        assertNotEquals(hubDuration(60000).key,hubDuration(60000,"timer.planned").key)
    }

    private fun contact(id: String) = HubValueRecord(HubEntityRef("people", "person", id), "Same name")

    @Test fun repeatedMeansDistinctRecordsNotFieldsOrSnapshots() {
        val first = contact("one")
        val second = contact("two")
        val shared = HubValue("company", "Example")
        val other = HubValue("company", " example ")
        val wrongRole = HubValue("nationality", "Example")
        val before = HubValueBuilder().apply { record(first, listOf(shared, shared, other)) }.build()
        assertFalse(before.repeated(shared))
        val after = HubValueBuilder().apply {
            record(first, listOf(shared, wrongRole))
            record(second, listOf(other))
        }.build()
        assertTrue(after.repeated(shared))
        assertFalse(after.repeated(wrongRole))
        assertEquals(listOf(first, second), after.matches(shared.key))
        assertFalse(before.repeated(other))
    }

    @Test fun canonicalReferencesAreDeduplicatedAcrossMultiplePathsAndKeepHomonymsApart() {
        val first = contact("one")
        val twin = contact("two")
        val doctor = HubValue("doctor", "Alex", first.ref)
        val linked = HubValue("participant", "Renamed", first.ref)
        val contract = HubValueRecord(HubEntityRef("substances", "prescription", "one"), "Prescription")
        val expense = HubValueRecord(HubEntityRef("soldi", "transaction", "one"), "Payment")
        val index = HubValueBuilder().apply {
            record(contract, listOf(doctor))
            link(first.ref, contract)
            link(first.ref, expense)
            link(twin.ref, expense)
        }.build()
        assertTrue(index.repeated(linked))
        assertEquals(2, index.matches(doctor.key).size)
        assertFalse(index.repeated(HubValue("participant", "Alex", twin.ref)))
    }

    @Test fun separateDefinitionAndPersonalDataRules() {
        val value = hubCustomValue("people.custom", "a", "Language", "Italian")!!
        assertNotEquals(value.key, hubCustomValue("people.custom", "b", "Language", "Italian")!!.key)
        assertNotEquals(value.key, hubCustomValue("timer.custom", "a", "Language", "Italian")!!.key)
        for (text in listOf("", "abc@example.net", "@person", "https://example.net", "+39 000 321 1234")) {
            assertNull(hubCustomValue("people.custom", "a", "Info", text))
        }
        assertNull(hubCustomValue("people.custom", "a", "Work username", "example"))
    }

    @Test fun addressSlotsShareBuildingsButStreetsAreLocalToTheirCity() {
        fun address(raw: String, slot: String = "address") = HubAddress.parse(raw).values(slot, true)
            .associate { it.field.substringAfter('.') to it.key }
        val first = address("Via Roma 12, 00100 Roma, Italia")
        val same = address("Via Roma, 12, Roma, Italy", "address_2")
        val other = address("Via Roma 13, Roma, Italy")
        assertEquals(first, same)
        assertNotNull(first["building"])
        assertNotEquals(first["building"], other["building"])
        assertEquals(first["road"], other["road"])
        assertNotEquals(first["road"], address("Via Roma 12, Milano, Italia")["road"])
        assertTrue(address("Unstructured text").isEmpty())
        assertFalse(address("Via Roma 12").containsKey("road"))
        assertTrue(address("Parkvej 8B, 2100 København Ø, Denmark").containsKey("building"))
        assertTrue(HubAddress.parse("Via Roma 12, Roma, Italia").values("address", false).none { it.field.endsWith("building") })
    }
}
