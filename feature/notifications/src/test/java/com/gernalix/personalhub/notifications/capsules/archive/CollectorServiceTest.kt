package com.gernalix.personalhub.notifications.capsules.archive
import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import com.gernalix.personalhub.core.database.HubAutoExport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CollectorServiceTest {
    @Test fun callbacksPersistOrderedSnapshotsAsynchronously() = runBlocking {
        val context:Context=ApplicationProvider.getApplicationContext()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        val lifecycle=Robolectric.buildService(CollectorService::class.java).create()
        val service=lifecycle.get();val store=ArchiveStore.get(context)
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        service.onNotificationPosted(notification(context, "first", image))
        service.onNotificationPosted(notification(context, "second", image))
        service.onNotificationRemoved(notification(context, "second", image))
        withTimeout(5000){ArchiveStore.changes.first { store.query().size==3 }}
        val rows=store.query();assertEquals(listOf("REMOVED","UPDATED","POSTED"),rows.map{it.kind})
        assertEquals("first",rows.last().snapshot.getString("text"))
        val hash=rows.last().snapshot.getJSONObject("visuals").getString("avatar")
        assertEquals(hash,rows[1].snapshot.getJSONObject("visuals").getString("avatar"))
        assertNotNull(store.visual(hash))
        assertEquals(1,store.readableDatabase.rawQuery("SELECT count(*) FROM visual_assets",null).use { it.moveToFirst();it.getInt(0) })
        lifecycle.destroy()
        drainWriter(service)
        store.close()
        ArchiveStore::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,null)
        ArchiveStore(context).use { assertEquals(3,it.query().size) }
    }

    @Test fun eachCommittedEventRequestsOneBackupEvenWhenNormalizationFails() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val singleton = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (singleton.get(null) as? ArchiveStore)?.close()
        singleton.set(null, null)
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        val store = ArchiveStore.get(context)
        val folder = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
        folder.edit().putString("tree_uri", "content://personalhub-test/tree").apply()
        val requests = mutableListOf<Pair<Int, ExistingWorkPolicy>>()
        HubAutoExport.setSchedulerForTests(object : HubAutoExport.Scheduler {
            override fun cancelLegacyWork(context: Context) = Unit
            override fun enqueuePeriodicRecovery(context: Context) = Unit
            override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) {
                requests += store.query().size to policy
            }
        })
        try {
            store.writableDatabase.execSQL(
                """CREATE TRIGGER reject_second_normalization BEFORE UPDATE ON normalization_state
                   WHEN NEW.last_event = 2 BEGIN SELECT RAISE(ABORT, 'normalization failed'); END""",
            )
            val lifecycle = Robolectric.buildService(CollectorService::class.java).create()
            val service = lifecycle.get()
            try {
                service.onNotificationPosted(notification(context, "first captured"))
                service.onNotificationPosted(notification(context, "second captured"))
            } finally {
                lifecycle.destroy()
                drainWriter(service)
            }

            assertEquals("second captured", store.query("second").single().snapshot.getString("text"))
            assertEquals(1L, store.readableDatabase.rawQuery("SELECT last_event FROM normalization_state", null).use {
                assertTrue(it.moveToFirst())
                it.getLong(0)
            })
            assertTrue(CollectorContinuity.preferences(context).getBoolean("capture_error", false))
            assertEquals(listOf(1 to ExistingWorkPolicy.KEEP, 2 to ExistingWorkPolicy.KEEP), requests)
        } finally {
            HubAutoExport.resetSchedulerForTests()
            folder.edit().remove("tree_uri").apply()
            store.close()
            singleton.set(null, null)
        }
    }

    private suspend fun drainWriter(service: CollectorService) {
        val scope = CollectorService::class.java.getDeclaredField("scope").apply { isAccessible = true }
            .get(service) as CoroutineScope
        withTimeout(5_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
    }

    @Suppress("DEPRECATION")
    private fun notification(context: Context, text: String, image: Bitmap? = null): StatusBarNotification {
        val builder = Notification.Builder(context, "synthetic").setContentTitle("Synthetic").setContentText(text)
        if (image != null) builder.setLargeIcon(Icon.createWithBitmap(image))
        return StatusBarNotification(
            "synthetic.app", "synthetic.app", 5, null, 1, 1, 0,
            builder.build(), android.os.Process.myUserHandle(), 1000,
        )
    }
}
