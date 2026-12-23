package com.gernalix.personalhub.core.location

import java.io.StringWriter
import org.junit.Assert.*
import org.junit.Test

class CopenhagenImportTest {
    private val header = "FID,objectid,vejnavn,husnummer,husbogstav,postnummer,postdistrikt,longitude,latitude"
    private fun page(vararg rows: String) = (listOf(header) + rows).joinToString("\n").byteInputStream()
    private fun row(id: Int, number: Int) = "F$id,$id,Testgade,$number,,1150,København K,12.57,55.67"

    @Test fun orderedPagesAreSortedByHouseNumberAndCannotPublishPartialData() {
        val data = CopenhagenEntranceData(2)
        data.readPage(page(row(14, 10)))
        assertTrue(runCatching { data.writeTo(StringWriter()) }.isFailure)
        data.readPage(page(row(15, 2)))
        val output = StringWriter()
        data.writeTo(output)
        assertEquals("Testgade\t1150 København K\t2,55.67,12.57 10,55.67,12.57\n", output.toString())
        assertTrue(runCatching { CopenhagenEntranceData(2).readPage(page(row(1, 3), row(1, 4))) }.isFailure)
        assertTrue(runCatching { CopenhagenEntranceData(2).readPage(page(row(1, 3), row(2, 3))) }.isFailure)
        assertTrue(runCatching { CopenhagenEntranceData(1).readPage(page(row(1, 3).replace("55.67", "0"))) }.isFailure)
    }

    @Test fun radiusVariesByGeometryAndPlaceType() {
        assertTrue(PlaceRadius.meters("leisure", "park") > PlaceRadius.meters("shop", "clothes"))
        assertEquals(35, PlaceRadius.meters("shop", "supermarket"))
        assertTrue(PlaceRadius.meters("leisure", "park", 496) > PlaceRadius.meters("leisure", "park", 80))
    }
}
