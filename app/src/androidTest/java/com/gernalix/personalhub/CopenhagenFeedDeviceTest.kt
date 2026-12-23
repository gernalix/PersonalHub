package com.gernalix.personalhub

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.gernalix.luoghi.capsules.addressautocomplete.PlaceCatalogWorker
import com.gernalix.personalhub.core.location.CopenhagenAddressProvider
import com.gernalix.personalhub.core.location.PlaceCatalogFile
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional integration test. Uses the real fixed public feeds on an empty, unmetered QA guest. */
class CopenhagenFeedDeviceTest {
    @Test fun refreshOnlyPublicFilesWithAOneTimeGrant() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("refreshPublicCatalog") == "true")
        val app = ApplicationProvider.getApplicationContext<Context>()
        check(app.packageName.matches(Regex("""com\.gernalix\.personalhub\.qa[0-9]*""")))
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in listOf("ranchu", "goldfish"))
        val prefs = app.getSharedPreferences("places_geocoding", Context.MODE_PRIVATE)
        val key = "offline_catalog_generation"
        val token = UUID.randomUUID().toString()
        val manager = WorkManager.getInstance(app)
        val files = listOf(PlaceCatalogFile.ADDRESSES, PlaceCatalogFile.PLACES)
        check(!prefs.contains(key) && files.none { it.destination(app).exists() })
        val work = files.map { file ->
            OneTimeWorkRequestBuilder<PlaceCatalogWorker>()
                .setInputData(workDataOf("catalog" to file.name, "generation" to token))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresCharging(true).setRequiresStorageNotLow(true).build())
                .build()
        }
        try {
            check(prefs.edit().putString(key, token).commit())
            for ((index, request) in work.withIndex()) {
                manager.enqueue(request).result.get(30, TimeUnit.SECONDS)
                val result = withTimeout(570_000) {
                    manager.getWorkInfoByIdFlow(request.id).filterNotNull().first {
                        it.state.isFinished || it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0
                    }
                }
                assertEquals(files[index].name, WorkInfo.State.SUCCEEDED, result.state)
            }
            assertTrue(PlaceCatalogFile.ADDRESSES.updatedAt(app) > 0L)
            assertTrue(CopenhagenAddressProvider(app).search("Rådhuspladsen").isNotEmpty())
            // An unchanged edition returns 304 and uses the bundled city index.
            assertTrue(PublicPlaceCatalog.get(app).places.size > 23_000)
        } finally {
            check(prefs.edit().remove(key).commit())
            work.forEach { manager.cancelWorkById(it.id).result.get(30, TimeUnit.SECONDS) }
            files.forEach { file ->
                val created = file.destination(app)
                if (created.exists()) check(created.delete())
            }
        }
    }
}
