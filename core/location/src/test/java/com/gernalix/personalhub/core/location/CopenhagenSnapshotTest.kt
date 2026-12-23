package com.gernalix.personalhub.core.location

import java.io.File
import java.io.StringWriter
import java.util.zip.GZIPInputStream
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
        val directory = System.getenv("PH_DAR_SOURCES")
        assumeTrue("See core/location/ADDRESSES.md for the DAR street index", !directory.isNullOrBlank())
        return File(requireNotNull(directory))
    }

    @Test fun allCurrentEntrancesRoundTrip() {
        val directory = source()
        val bundledText = GZIPInputStream(File("src/main/assets/addresses/copenhagen.tsv.gzip").inputStream()).bufferedReader().use { it.readText() }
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
}
