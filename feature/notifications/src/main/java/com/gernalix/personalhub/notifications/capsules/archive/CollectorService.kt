package com.gernalix.personalhub.notifications.capsules.archive

import androidx.core.content.edit
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter

/** Callbacks detach small text snapshots; a single bounded writer preserves callback order. */
class CollectorService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val visualSlots = java.util.concurrent.Semaphore(32)
    private val queue = Channel<() -> Unit>(256)
    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.data?.schemeSpecificPart?.let(VisualAssets::invalidateApp)
        }
    }
    override fun onCreate() {
        super.onCreate()
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        androidx.core.content.ContextCompat.registerReceiver(this, packageChanges, packages,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        getSharedPreferences("notification_status",MODE_PRIVATE).edit { putBoolean("connected",false) }
        CollectorContinuity.apply(this)
        scope.launch { for (write in queue) try { write() } catch (_: Exception) { failure() } }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (CollectorContinuity.apply(this)) START_STICKY else START_NOT_STICKY

    private fun failure() {
        val prefs = CollectorContinuity.preferences(this)
        if (!prefs.getBoolean("capture_error", false)) {
            prefs.edit { putBoolean("capture_error", true) }
            android.os.Handler(mainLooper).post { CollectorContinuity.apply(this) }
        }
    }
    private fun enqueue(write: () -> Unit): Boolean { val sent=queue.trySend(write).isSuccess; if(!sent) failure(); return sent }
    private fun capture(sbn: StatusBarNotification, kind: String, ranking: RankingMap? = null, reason: Int? = null) {
        // Do not archive our own persistent status (including updates/removal on toggles).
        if (sbn.packageName == packageName && sbn.id == CollectorContinuity.NOTIFICATION_ID &&
            sbn.notification.channelId == CollectorContinuity.CHANNEL) return
        com.gernalix.personalhub.core.alerts.NotificationHistory.observed(this, sbn, kind, reason)
        try {
            val rank = Ranking()
            val channel = if (ranking?.getRanking(sbn.key, rank) == true) rank.channel else null
            val conversation = if (android.os.Build.VERSION.SDK_INT >= 30) channel?.conversationId else null
            val snapshot = NotificationSnapshot.capture(sbn, conversation = conversation)
            channel?.name?.toString()?.takeIf(String::isNotBlank)?.let { snapshot.put("channelName", it) }
            val reserved = kind != "REMOVED" && visualSlots.tryAcquire()
            if (kind != "REMOVED" && !reserved) visualLimit()
            val visuals = if(reserved) runCatching { VisualAssets.capture(this,sbn) }
                .onFailure { visualLimit() }.getOrDefault(emptyList()) else emptyList()
            val queued = enqueue {
                try {
                    ArchiveStore.get(this).recordCapture(snapshot, kind, reason, visuals)
                } finally {
                    if (reserved) visualSlots.release()
                }
            }
            if (!queued && reserved) visualSlots.release()
        } catch (_: Exception) { failure() }
    }
    private fun visualLimit() {
        getSharedPreferences("notification_status", MODE_PRIVATE).edit { putBoolean("visuals_limited", true) }
    }
    override fun onListenerConnected() {
        enqueue { val store = ArchiveStore.get(this); store.connected(); store.requestBackup() }
        // Snapshot of current state, never a claim that we observed its original post.
        try { activeNotifications?.forEach { capture(it,"OBSERVED") } } catch (_: Exception) { failure() }
        getSharedPreferences("notification_status",MODE_PRIVATE).edit { putBoolean("connected",true)}
        CollectorContinuity.apply(this)
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) = capture(sbn,"POSTED")
    override fun onNotificationRemoved(sbn: StatusBarNotification) = capture(sbn,"REMOVED")
    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) = capture(sbn,"POSTED",rankingMap)
    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) = capture(sbn,"REMOVED",rankingMap,reason)
    override fun onListenerDisconnected() {
        getSharedPreferences("notification_status",MODE_PRIVATE).edit { putBoolean("connected",false)}
        CollectorContinuity.apply(this)
        requestRebind(ComponentName(this,CollectorService::class.java))
    }
    override fun onDestroy() {
        unregisterReceiver(packageChanges)
        getSharedPreferences("notification_status",MODE_PRIVATE).edit { putBoolean("connected",false) }
        queue.close() // drain detached snapshots; no permanent worker or timer
        super.onDestroy()
    }
}
