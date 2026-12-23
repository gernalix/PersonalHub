package com.gernalix.luoghi.capsules.addressautocomplete

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.location.CopenhagenAddressProvider
import com.gernalix.personalhub.core.location.PlaceCatalogFile
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceCatalogUpdatesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = PlaceCatalogUpdates.preferences(context)
    private val file = PlaceCatalogFile.ADDRESSES
    private val edition = file.bundledAt + 3600_000L
    private val token = "enabled-for-fixture"

    @Before @After fun clean() {
        prefs.edit().clear().commit()
        for (source in PlaceCatalogFile.entries) source.destination(context).delete()
    }

    @Test fun noPermissionByDefaultAndNoBackgroundRequestWhenRevoked() = runBlocking {
        assertFalse(PlaceCatalogUpdates.enabled(context))
        assertFalse(prefs.getBoolean(AddressAutocompleteRepository.GOOGLE_ENABLED, false))
        assertEquals(7L, PlaceCatalogUpdates.days(PlaceCatalogFile.PLACES))
        assertEquals(30L, PlaceCatalogUpdates.days(file))
        for (source in PlaceCatalogFile.entries) {
            var checks = 0
            val downloads = CopenhagenDownloads(context, {
                checks++
                throw IllegalStateException("No consent")
            }) { _, _, _ -> fail("Cannot publish when disabled") }
            assertTrue(runCatching { downloads.refresh(source) }.isFailure)
            assertEquals(1, checks)
            assertFalse(source.destination(context).exists())
        }
    }

    @Test fun interruptedStaleAndRevokedDownloadsKeepTheLastValidCatalog() = runBlocking {
        val provider = CopenhagenAddressProvider(context)
        assertTrue(provider.search("Christians").isNotEmpty())
        prefs.edit().putString("offline_catalog_generation", token).commit()
        fun install(at: Long, body: (java.io.Writer) -> Unit) {
            PlaceCatalogUpdates.install(context, file, at, token, {}, body)
        }
        install(edition) { it.write("Ny Prøvevej\t1000 København\t1,55.67,12.57\n") }
        assertEquals("Ny Prøvevej 1", provider.search("Ny Prøvevej").single().primaryText)
        assertTrue(runCatching { install(edition + 1) { it.write("partial"); throw IOException("truncated") } }.isFailure)
        install(edition - 1) { it.write("older") }
        install(edition + 2) {
            it.write("revoked")
            prefs.edit().remove("offline_catalog_generation").commit()
        }
        assertEquals(edition, file.updatedAt(context))
        assertTrue(file.read(context) { it.bufferedReader().readText() }.startsWith("Ny Prøvevej"))
        assertTrue(requireNotNull(file.destination(context).parentFile).listFiles().orEmpty().none { it.extension == "part" })
        assertTrue(provider.search("Ny Prøvevej").isNotEmpty())
    }

    @Test fun readableGzipWithAnUnknownFormatCannotHideTheOfflineDirectory() = runBlocking {
        val bad = file.destination(context)
        bad.parentFile?.mkdirs()
        java.util.zip.GZIPOutputStream(bad.outputStream()).bufferedWriter().use { it.write("unexpected format") }
        assertTrue(bad.setLastModified(edition))
        assertTrue(CopenhagenAddressProvider(context).search("Rådhuspladsen").isNotEmpty())
    }

    @Test fun truncatedCacheFallsBackToBundledAssetsWithoutNetwork() = runBlocking {
        val bad = file.destination(context)
        bad.parentFile?.mkdirs()
        bad.writeText("corrupt")
        assertTrue(bad.setLastModified(edition))
        assertTrue(CopenhagenAddressProvider(context).search("Christians").isNotEmpty())
        assertTrue(PublicPlaceCatalog.get(context).places.size > 25_000)
    }
}
