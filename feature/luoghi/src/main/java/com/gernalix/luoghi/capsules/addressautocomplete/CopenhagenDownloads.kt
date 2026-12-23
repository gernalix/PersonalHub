package com.gernalix.luoghi.capsules.addressautocomplete

import android.content.Context
import com.gernalix.personalhub.core.location.BoundedInputStream
import com.gernalix.personalhub.core.location.CopenhagenEntranceData
import com.gernalix.personalhub.core.location.CopenhagenPublicData
import com.gernalix.personalhub.core.location.PlaceCatalogFile
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import java.io.InputStream
import java.io.Writer
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Fixed public feeds. Never append a location, name, user ID, credential or search query.
 * WorkManager owns cancellation and retries. Keep the current catalog until validation passes.
 */
internal class CopenhagenDownloads(
    private val context: Context,
    private val checkActive: () -> Unit,
    private val publish: (PlaceCatalogFile, Long, (Writer) -> Unit) -> Unit,
) {
    suspend fun refresh(file: PlaceCatalogFile) = when (file) {
        PlaceCatalogFile.PLACES -> venues()
        PlaceCatalogFile.ADDRESSES -> addresses()
    }

    private suspend fun venues() {
        val file = PlaceCatalogFile.PLACES
        val previous = file.effectiveDate(context)
        val update = download(CITY, 180_000_000L, previous) { input, stamp ->
            require(stamp > 0 && stamp <= System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1))
            if (stamp <= previous) return@download null
            check(context.cacheDir.usableSpace >= 260_000_000L)
            stamp to CopenhagenPublicData.readOsm(input, context.cacheDir)
        } ?: return
        val (stamp, catalog) = update
        download(FOOD, 120_000_000L) { input, _ -> catalog.addAddresses(input) }
        checkActive()
        val places = catalog.updated(PublicPlaceCatalog.get(context).places, stamp)
        publish(file, stamp) { writer ->
            for (place in places) {
                writer.write(place.encode())
                writer.write("\n")
            }
        }
    }

    private fun addresses() {
        val hits = requireNotNull(download("$DAR&resultType=hits", 64_000L) { input, _ ->
            val response = input.bufferedReader().readText()
            requireNotNull(Regex("""numberMatched=["']([0-9]+)["']""").find(response)).groupValues[1].toInt()
        })
        require(hits in 73_000..140_000) { "Incomplete address coverage" }
        val data = CopenhagenEntranceData(hits)
        var pages = 0
        while (data.count < hits) {
            require(++pages <= 32)
            val page = "$DAR&outputFormat=csv&propertyName=$COLUMNS&sortBy=objectid+A&startIndex=${data.count}&count=20000"
            download(page, 15_000_000L) { input, _ -> data.readPage(input) }
        }
        publish(PlaceCatalogFile.ADDRESSES, System.currentTimeMillis(), data::writeTo)
    }

    private fun <T> download(
        endpoint: String, max: Long, since: Long = 0L, parse: (InputStream, Long) -> T,
    ): T? {
        checkActive()
        val http = URL(endpoint).openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.connectTimeout = 15_000
            http.readTimeout = 60_000
            http.setRequestProperty("User-Agent", "PersonalHub/1.0 (Copenhagen offline catalog)")
            if (since > 0L) {
                http.ifModifiedSince = since
                http.setRequestProperty("Accept-Encoding", "identity")
            }
            val status = http.responseCode
            if (since > 0L && status == HttpURLConnection.HTTP_NOT_MODIFIED) return null
            check(status == HttpURLConnection.HTTP_OK && http.contentLengthLong <= max)
            return http.inputStream.use { input ->
                parse(BoundedInputStream(input, max, checkActive).buffered(64 * 1024), http.lastModified)
            }
        } finally {
            http.disconnect()
        }
    }

    private companion object {
        const val CITY = "https://download.bbbike.org/osm/bbbike/Copenhagen/Copenhagen.osm.gz"
        const val FOOD = "https://pub.fvst.dk/publikationer/Smileydata.xml"
        const val DAR = "https://wfs-kbhkort.kk.dk/k101/ows?service=WFS&version=2.0.0&request=GetFeature" +
            "&typeNames=k101%3Adar_adgangsadresser&cql_filter=status%3D%27G%C3%A6ldende%27"
        const val COLUMNS = "vejnavn%2Chusnummer%2Chusbogstav%2Cpostnummer%2Cpostdistrikt%2Clongitude%2Clatitude"
    }
}
