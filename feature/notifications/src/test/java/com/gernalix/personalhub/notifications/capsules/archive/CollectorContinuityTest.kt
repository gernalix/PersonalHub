package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import android.content.Intent
import android.content.pm.ServiceInfo
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectorContinuityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val snapshots = mutableListOf<File>()
    private val services = mutableListOf<org.robolectric.android.controller.ServiceController<CollectorService>>()

    @Before fun setup() {
        val field = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? ArchiveStore)?.close(); field.set(null, null)
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        CollectorContinuity.preferences(context).edit(commit = true) { clear() }
        shadowOf(manager).setNotificationListenerAccessGranted(ComponentName(context, CollectorService::class.java), true)
    }
    private fun service(): CollectorService = Robolectric.buildService(CollectorService::class.java).also {
        services += it; it.create()
    }.get()
    @After fun cleanup() = runBlocking {
        for (lifecycle in services) {
            val service = lifecycle.get()
            lifecycle.destroy()
            val scope = CollectorService::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(service) as kotlinx.coroutines.CoroutineScope
            withTimeout(5000) { scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() } }
        }
        snapshots.forEach { it.delete() }
        ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.let {
            (it.get(null) as? ArchiveStore)?.close(); it.set(null, null)
        }
    }
    @Test fun foregroundIsStickyAndSilentAndCannotInventConnectedStatus() {
        val service = service()
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
        val note = shadowOf(service).lastForegroundNotification
        assertNotNull(note)
        assertTrue(note.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(note.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(CollectorContinuity.CHANNEL).importance)
        assertNull(manager.getNotificationChannel(CollectorContinuity.CHANNEL).sound)
        assertFalse(CollectorContinuity.preferences(context).getBoolean("connected", true))
    }
    @Test fun userCanDisableAndReenableForegroundWithoutDeletingArchive() {
        val service = service()
        val store = ArchiveStore.get(context)
        val before = store.query().size
        CollectorContinuity.setEnabled(context, false)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 2))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).notificationShouldRemoved)
        assertEquals(before, store.query().size)
        assertFalse(CollectorContinuity.enabled(context))
        CollectorContinuity.setEnabled(context, true)
        assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 3))
    }
    @Test fun revokedAccessCannotKeepForegroundStartedState() {
        val service = service()
        shadowOf(manager).setNotificationListenerAccessGranted(ComponentName(context, CollectorService::class.java), false)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).notificationShouldRemoved)
    }
    @Test fun persistentStatusDoesNotPolluteArchive() {
        val service = service()
        val store = ArchiveStore.get(context)
        val before = store.query().size
        @Suppress("DEPRECATION")
        val own = StatusBarNotification(context.packageName, context.packageName, CollectorContinuity.NOTIFICATION_ID,
            null, 1, 1, 0, Notification.Builder(context, CollectorContinuity.CHANNEL).setContentText("status").build(),
            android.os.Process.myUserHandle(), 1000)
        service.onNotificationPosted(own)
        service.onNotificationRemoved(own)
        assertEquals(before, store.query().size)
    }
    @Test fun disabledPreferenceSurvivesReceiverAndUnknownBroadcastDoesNothing() {
        ArchiveStore.get(context).setContinuityEnabled(false)
        val app = shadowOf(context as android.app.Application)
        while (app.nextStartedService != null) { /* drain */ }
        CollectorRestoreReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        CollectorRestoreReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(app.nextStartedService)
        CollectorRestoreReceiver().onReceive(context, Intent("untrusted.action"))
        assertNull(app.nextStartedService)
    }
    @Test fun bootAndPackageReplacementRestoreEnabledCollectionOnlyWithAccess() {
        val app = shadowOf(context as android.app.Application)
        while (app.nextStartedService != null) { /* drain */ }
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            CollectorRestoreReceiver().onReceive(context, Intent(action))
            assertEquals(ComponentName(context, CollectorService::class.java), app.nextStartedService.component)
        }
        shadowOf(manager).setNotificationListenerAccessGranted(ComponentName(context, CollectorService::class.java), false)
        CollectorRestoreReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(app.nextStartedService)
    }
    private fun snapshotChoice(enabled: Boolean): File {
        val store = ArchiveStore.get(context)
        store.setContinuityEnabled(enabled)
        return File.createTempFile("continuity-restore-", ".sqlite", context.cacheDir).also {
            snapshots += it; check(it.delete()); store.backupSnapshot(it)
        }
    }
    private fun drainServiceRequests() {
        val app = shadowOf(context as android.app.Application)
        while (app.nextStartedService != null) { }
    }
    @Test fun standaloneRestoreDisablesPreviouslyRunningForegroundCollection() {
        val backup = snapshotChoice(false)
        ArchiveStore.get(context).setContinuityEnabled(true)
        val service = service()
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
        drainServiceRequests()
        NotificationsArchiveBackup.restore(context, Uri.fromFile(backup))
        val request = shadowOf(context as android.app.Application).nextStartedService
        assertEquals(ComponentName(context, CollectorService::class.java), request.component)
        assertFalse(CollectorContinuity.enabled(context))
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(request, 0, 2))
        assertTrue(shadowOf(service).notificationShouldRemoved)
    }
    @Test fun standaloneRestoreEnablesForegroundOnlyWithExistingAndroidAccess() {
        val backup = snapshotChoice(true)
        ArchiveStore.get(context).setContinuityEnabled(false)
        drainServiceRequests()
        NotificationsArchiveBackup.restore(context, Uri.fromFile(backup))
        val request = shadowOf(context as android.app.Application).nextStartedService
        assertEquals(ComponentName(context, CollectorService::class.java), request.component)
        assertTrue(CollectorContinuity.enabled(context))
        assertEquals(Service.START_STICKY, service().onStartCommand(request, 0, 1))
    }
    @Test fun standaloneRestoreCannotInventNotificationListenerAccess() {
        val backup = snapshotChoice(true)
        ArchiveStore.get(context).setContinuityEnabled(false)
        shadowOf(manager).setNotificationListenerAccessGranted(ComponentName(context, CollectorService::class.java), false)
        drainServiceRequests()
        NotificationsArchiveBackup.restore(context, Uri.fromFile(backup))
        assertTrue(CollectorContinuity.enabled(context))
        assertFalse(CollectorContinuity.granted(context))
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
    }
    @Test fun rejectedArchiveDoesNotChangeForegroundModeOrRequestServiceWork() {
        val bad = File.createTempFile("continuity-invalid-", ".sqlite", context.cacheDir).also {
            snapshots += it; it.writeText("not a database")
        }
        assertTrue(CollectorContinuity.enabled(context))
        drainServiceRequests()
        assertThrows(Exception::class.java) { NotificationsArchiveBackup.restore(context, Uri.fromFile(bad)) }
        assertTrue(CollectorContinuity.enabled(context))
        assertNull(shadowOf(context as android.app.Application).nextStartedService)
    }
    @Test fun deniedRuntimeCommandDoesNotMisreportACommittedArchiveAsFailed() {
        val backup = snapshotChoice(false)
        ArchiveStore.get(context).setContinuityEnabled(true)
        val denied = object : ContextWrapper(context) {
            override fun startService(intent: Intent): ComponentName? = throw SecurityException("fixture denial")
        }
        NotificationsArchiveBackup.restore(denied, Uri.fromFile(backup))
        assertFalse(CollectorContinuity.enabled(context))
        assertTrue(CollectorContinuity.preferences(context).getBoolean("continuity_error", false))
    }

}
