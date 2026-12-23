package com.gernalix.luoghi

import com.gernalix.luoghi.capsules.places.PlaceSearch
import com.gernalix.luoghi.data.PlaceEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceSearchTest {
    private val place = PlaceEntity(uuid = "internal-id", nickname = "Café Central", address = "Main Street", notes = "Quiet courtyard")

    @Test fun noTagsExcludesEvenArchivedAssignmentsAndCombinesWithSearch() {
        assertTrue(PlaceSearch.matchesTags(emptySet(), emptySet(), true))
        assertFalse(PlaceSearch.matchesTags(setOf("archived"), emptySet(), true))
        assertTrue(PlaceSearch.matchesTags(setOf("x", "y"), setOf("x"), false))
        assertFalse(PlaceSearch.matchesTags(emptySet(), setOf("x"), false))
    }

    @Test fun tagCountsUseOnlyUniqueVisibleRecords() {
        val assignments = mapOf("a" to setOf("x", "y"), "b" to setOf("x"), "hidden" to setOf("y"))
        org.junit.Assert.assertEquals(mapOf("x" to 2, "y" to 1),
            PlaceSearch.countTaggedRecords(listOf("a", "a", "b", "untagged"), assignments))
        org.junit.Assert.assertEquals(emptyMap<String, Int>(), PlaceSearch.countTaggedRecords(emptyList(), assignments))
    }

    @Test fun searchesAcrossFieldsWithCaseAccentsTagsAndWhitespace() {
        assertTrue(PlaceSearch.matches(place, listOf("Lunch"), " CAFE   street LUNCH "))
        assertTrue(PlaceSearch.matches(place, emptyList(), "QUIET"))
        assertTrue(PlaceSearch.matches(place, emptyList(), " "))
        assertFalse(PlaceSearch.matches(place, emptyList(), "cafe missing"))
        assertFalse(PlaceSearch.matches(place, emptyList(), "internal-id"))
        assertTrue(PlaceSearch.matches(place, emptyList(), "Amager", "Amagerbro Amager Copenhagen Denmark"))
        assertTrue(PlaceSearch.matches(place, emptyList(), "amager denmark", "Amager Copenhagen Denmark"))
        assertFalse(PlaceSearch.matches(place, emptyList(), "Amager", ""))
    }
}
