package com.gernalix.personalhub.core.location

import java.io.File
import java.io.StringWriter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opt-in integration check on complete, local public files. Never fetch anything from a build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CopenhagenSnapshotTest {
    private fun source(): File {
        val directory = System.getenv("PH_PUBLIC_CATALOG_SOURCES")
        assumeTrue("See core/location/ADDRESSES.md for the public snapshots", !directory.isNullOrBlank())
        return File(requireNotNull(directory))
    }

    private fun bundled(file: PlaceCatalogFile) =
        GZIPInputStream(File("src/main/assets/addresses", file.filename).inputStream()).bufferedReader()

    @Test fun allCurrentEntrancesRoundTrip() {
        val directory = source()
        val bundledText = bundled(PlaceCatalogFile.ADDRESSES).use { it.readText() }
        val count = bundledText.lineSequence().filter { it.isNotBlank() }.sumOf {
            it.substringAfterLast('\t').count { c -> c == ' ' } + 1
        }
        val data = CopenhagenEntranceData(count)
        while (data.count < data.expected) {
            File(directory, "public-dar-${data.count}.csv").inputStream().use(data::readPage)
        }
        val output = StringWriter()
        data.writeTo(output)
        assertTrue("The imported DAR entrances differ from the bundled edition",
            bundledText == output.toString())
    }

    @Test fun cityUpdateRetainsCoverageAndRetiresOnlyAfterTwoDistinctSnapshots() {
        val directory = source()
        val catalog = File(directory, "Copenhagen.osm.gz").inputStream().use {
            CopenhagenPublicData.readOsm(it, directory)
        }
        File(directory, "Food.xml").inputStream().use(catalog::addAddresses)
        val old = bundled(PlaceCatalogFile.PLACES).useLines { lines -> lines.map(PublicPlace::decode).toList() }
        val gone = old.first().copy(osmId = "n9999999999999")
        val first = catalog.updated(old + gone, 10)
        val next = catalog.updated(first, 11)
        assertTrue(first.any { it.id == gone.id && it.missingSince == 10L })
        assertEquals(first, catalog.updated(first, 10))
        assertFalse(next.any { it.id == gone.id })
        assertEquals(catalog.places.size, next.size)
        assertTrue(next.size > 25_000)
        assertTrue(next.count { it.name == "Netto" } > 150)
        assertTrue(next.single { it.id == "osm:n677512543" }.address.startsWith("Axel Heides Gade 7C"))
        assertTrue(next.count { it.address.isNotBlank() } >= 6_000)
        assertTrue(next.map { it.id }.distinct().size == next.size)
        val output = File(directory, "imported-places.tsv.gzip")
        GZIPOutputStream(output.outputStream()).bufferedWriter().use { writer ->
            for (place in next.sortedBy { it.osmId }) {
                val line = place.encode()
                assertEquals(place, PublicPlace.decode(line))
                writer.appendLine(line)
            }
        }
        println("Current venues=${next.size}, linked addresses=${next.count { it.address.isNotEmpty() }}, removed=${first.size - next.size}")
    }
}
