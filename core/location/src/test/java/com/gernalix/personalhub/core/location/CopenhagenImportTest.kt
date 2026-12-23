package com.gernalix.personalhub.core.location

import java.io.ByteArrayInputStream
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

    @Test fun malformedInputsAndEntityDeclarationsAreRejected() {
        val parser = object : PublicXml() {}
        assertTrue(runCatching { parser.parse("<!DOCTYPE osm><osm/>".byteInputStream(), "osm") }.isFailure)
        assertTrue(runCatching { parser.parse("<html>Unavailable</html>".byteInputStream(), "osm") }.isFailure)
        assertTrue(runCatching { BoundedInputStream(ByteArrayInputStream(ByteArray(30)), 20L).readBytes() }.isFailure)
        assertTrue(runCatching { PublicPlace.decode("n1\tname") }.isFailure)
        assertTrue(runCatching { PublicPlace.decode("n1\tname\tshop\tkiosk\t\t\t12.58\t55.68\t{}") }.isFailure)
    }

    @Test fun radiusVariesByGeometryAndPlaceTypeAndAccountsForCourtyards() {
        assertTrue(PlaceRadius.meters("leisure", "park") > PlaceRadius.meters("shop", "clothes"))
        assertEquals(35, PlaceRadius.meters("shop", "supermarket"))
        assertTrue(PlaceRadius.meters("leisure", "park", 496) > PlaceRadius.meters("leisure", "park", 80))
        val place = PublicPlace("w1", "Museum", "tourism", "museum", "", "", 55.67, 12.57, extentM = 140,
            outline = "-100,-100;100,-100;100,100;-100,100;-100,-100/-20,-20;-20,20;20,20;20,-20;-20,-20")
        assertEquals(20.0, place.boundaryDistanceM(55.67, 12.57)!!, 0.2)
        assertTrue(place.boundaryDistanceM(55.6705, 12.57)!! < -30)
        assertTrue(place.boundaryDistanceM(55.671, 12.57)!! > 10)
        assertEquals(place, PublicPlace.decode(place.encode()))
        assertEquals(15, PublicPlace.decode("n1\tshop\tshop\tkiosk\t\t\t55.67\t12.57\t{}").radiusM)
    }

    @Test fun scanlineProducesInteriorPositionForAnLShapedBuilding() {
        val shape = OsmArea()
        for ((x, y) in listOf(0 to 0, 100 to 0, 100 to 25, 25 to 25, 25 to 100, 0 to 100, 0 to 0))
            shape.add(OsmCoordinateIndex.point(55.67 + y / PlaceRadius.NORTH, 12.57 + x / PlaceRadius.east(55.67)))
        val point = shape.point()
        val lat = OsmCoordinateIndex.latitude(point)
        val lon = OsmCoordinateIndex.longitude(point)
        val (extent, outline) = shape.dimensions(point)
        assertTrue(extent in 100..120)
        val place = PublicPlace("w2", "Pool", "leisure", "swimming_pool", "", "", lat, lon,
            extentM = extent, outline = outline)
        assertTrue(place.boundaryDistanceM(lat, lon)!! < -10)
    }
}
