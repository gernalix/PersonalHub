package com.gernalix.personalhub

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.location.CopenhagenEntranceData
import com.gernalix.personalhub.core.location.CopenhagenPublicData
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import com.gernalix.personalhub.core.location.boundaryDistanceM
import java.io.File
import java.io.OutputStreamWriter
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Full local snapshots, explicitly staged on a QA emulator. Never downloads or publishes any data. */
class CopenhagenCatalogDeviceTest {
    @Test fun completeFeedsFitTheAndroidRuntimeAndMatchTheBundledCatalog() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("citySnapshots") == "true")
        val app = ApplicationProvider.getApplicationContext<Context>()
        check(app.packageName.matches(Regex("""com\.gernalix\.personalhub\.qa[0-9]*""")))
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val inputs = File(app.filesDir, "qa-city-inputs")
        val old = runBlocking { PublicPlaceCatalog.get(app).places }
        val catalog = File(inputs, "Copenhagen.osm.gz").inputStream().use {
            CopenhagenPublicData.readOsm(it, app.cacheDir)
        }
        File(inputs, "Food.xml").inputStream().use(catalog::addAddresses)
        val entries = catalog.updated(old, System.currentTimeMillis())
        assertEquals(old.size, entries.size)
        assertEquals(old.size, entries.count { it.missingSince == 0L })
        val park = entries.first { it.id == "osm:w218537939" }
        assertEquals(677, park.radiusM)
        assertTrue(requireNotNull(park.boundaryDistanceM(park.latitude, park.longitude)) < 0)
        assertTrue(requireNotNull(park.boundaryDistanceM(park.latitude, park.longitude + 0.008)) > 0)
        val shop = entries.first { it.id == "osm:n677512543" }
        assertEquals("Netto", shop.name)
        assertEquals("Axel Heides Gade 7C, 2300 København S", shop.address)
        assertEquals(35, shop.radiusM)
        verifyAddresses(app, inputs)
    }

    private fun verifyAddresses(app: Context, inputs: File) {
        val count = app.assets.open("addresses/copenhagen.tsv.gzip").use { stream ->
            java.util.zip.GZIPInputStream(stream).bufferedReader().useLines { lines ->
                lines.sumOf { it.substringAfterLast('\t').count { c -> c == ' ' } + 1 }
            }
        }
        val data = CopenhagenEntranceData(count)
        while (data.count < data.expected) {
            File(inputs, "public-dar-${data.count}.csv").inputStream().use(data::readPage)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        fun sink() = DigestOutputStream(object : java.io.OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
        }, digest)
        OutputStreamWriter(sink(), Charsets.UTF_8).buffered().use(data::writeTo)
        val imported = digest.digest()
        app.assets.open("addresses/copenhagen.tsv.gzip").use { stream ->
            java.util.zip.GZIPInputStream(stream).use { it.copyTo(sink()) }
        }
        assertArrayEquals(digest.digest(), imported)
    }
}
