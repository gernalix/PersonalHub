package com.example.multitimetracker.hub

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@OptIn(CapsuleWriteApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerChainHistoryRouteTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val sql get() = PersonalHubDatabase.get(context).openHelper.writableDatabase

    @Before fun setup() {
        DatabaseGate.resume()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        context.getExternalFilesDir(null)?.resolve("snapshot.json")?.delete()
        SnapshotStore.save(context, tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(), tagSessions = emptyList(),
            installAtMs = 1, appUsageMs = 0, activeSessionStart = emptyMap(), activeTagStart = emptyList(),
            tagParents = emptyList(), chains = listOf(TaskChain(7, "Synthetic chain", listOf(TaskChainStep("Step")))))
    }

    @After fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("multitimetracker_snapshot", 0).edit().clear().commit()
        DatabaseGate.resume()
    }

    private fun root() = sql.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); it.getString(0) }

    @Test fun existingChainResolvesToItsOwnedEditorWithoutChangingDataOrRegisteringAFakeIdentity() {
        val before = root()
        val revision = SnapshotFieldRevisions.read(sql, "*")
        val prefs = context.getSharedPreferences("multitimetracker_snapshot", 0).all.toMap()
        val intent = requireNotNull(TimerChainHistoryRoute.editIntent(context, "7"))
        assertEquals(Intent.ACTION_EDIT, intent.action)
        assertEquals("7", intent.data?.getQueryParameter("chainId"))
        assertEquals("/timer", intent.data?.path)
        assertEquals("com.example.multitimetracker.MainActivity", intent.component?.className)
        assertEquals(before, root())
        assertEquals(revision, SnapshotFieldRevisions.read(sql, "*"))
        assertEquals(prefs, context.getSharedPreferences("multitimetracker_snapshot", 0).all)
        assertEquals(0L, sql.query("SELECT count(*) FROM hub_entities WHERE entity_kind='timer/chain'").use {
            check(it.moveToFirst()); it.getLong(0)
        })
    }

    @Test fun absentDeletedAndMalformedReferencesCannotOpenAnUnrelatedChain() {
        for (id in listOf("8", "0", "-1", "x", "9223372036854775808", "7 OR 1=1")) {
            assertNull(TimerChainHistoryRoute.editIntent(context, id))
        }
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[0].isDeleted',json('true')) WHERE id=1")
        assertNull(TimerChainHistoryRoute.editIntent(context, "7"))
    }

    @Test fun duplicateLocalIdsAreRejectedEvenIfOneIsTombstoned() {
        sql.execSQL("UPDATE snapshot SET json=json_insert(json,'$.chains[#]',json_extract(json,'$.chains[0]')) WHERE id=1")
        sql.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains[1].isDeleted',json('true')) WHERE id=1")
        assertNull(TimerChainHistoryRoute.editIntent(context, "7"))
    }

    @Test fun navigationWaitsUntilTheDatabaseReplacementBarrierResumes() {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        DatabaseGate.replace { }
        try {
            val result = executor.submit<Intent?> { started.countDown(); TimerChainHistoryRoute.editIntent(context, "7") }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            try { result.get(100, TimeUnit.MILLISECONDS); fail("Navigation must wait for replacement to finish") }
            catch (_: TimeoutException) { }
            DatabaseGate.resume()
            assertEquals("7", result.get(5, TimeUnit.SECONDS)?.data?.getQueryParameter("chainId"))
        } finally { DatabaseGate.resume(); executor.shutdownNow() }
    }
}
