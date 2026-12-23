package com.gernalix.personalhub.core.database.capsules.backup

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** Installation-local delivery of a verified SAF publication receipt. */
object BackupMonitoring {
    private const val URL_KEY = "push_url"
    private const val SENT_KEY = "sent_receipt"
    private val path = Regex("/api/push/[a-zA-Z0-9_-]{10,128}")
    private val deliveryLock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("backup_monitoring", Context.MODE_PRIVATE)

    fun configured(context: Context): Boolean = prefs(context).contains(URL_KEY)

    fun validUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && path.matches(uri.rawPath.orEmpty())
    }.getOrDefault(false)

    fun configure(context: Context, value: String) {
        val url = value.trim()
        require(url.isEmpty() || validUrl(url))
        val preferences = prefs(context)
        synchronized(preferences) {
            val edit = preferences.edit().remove(SENT_KEY)
            if (url.isEmpty()) edit.remove(URL_KEY) else edit.putString(URL_KEY, url)
            check(edit.commit())
        }
    }

    internal fun due(context: Context, lastExport: Long, now: Long = System.currentTimeMillis()): Boolean =
        configured(context) && (lastExport <= 0 || lastExport > now || now - lastExport >= BackupRetentionPolicy.DAY_MS)

    // Serializes the two existing WorkManager entry points without taking the database vault lock.
    // Unsent receipts are retried by periodic recovery, independently of backup creation.
    internal fun deliver(context: Context, isStopped: () -> Boolean) = synchronized(deliveryLock) {
        val preferences = prefs(context)
        val url = preferences.getString(URL_KEY, null) ?: return@synchronized
        val receipt = CompleteBackupExport.monitorReceipt(context) ?: return@synchronized
        if (isStopped() || preferences.getString(SENT_KEY, null) == receipt) return@synchronized
        try {
            val connection = URI("$url?status=up&msg=Verified%20SAF%20backup").toURL().openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.instanceFollowRedirects = false
                check(connection.responseCode == 200)
                val buffer = ByteArray(1025)
                val size = connection.inputStream.use { input ->
                    var total = 0
                    while (total < buffer.size) {
                        val count = input.read(buffer, total, buffer.size - total)
                        if (count == -1) break
                        total += count
                    }
                    total
                }
                check(size < buffer.size && JSONObject(buffer.decodeToString(endIndex = size)).optBoolean("ok"))
            } finally {
                connection.disconnect()
            }
            synchronized(preferences) {
                if (preferences.getString(URL_KEY, null) == url) {
                    check(preferences.edit().putString(SENT_KEY, receipt).commit())
                }
            }
        } catch (error: Exception) {
            Log.w("HubAutoExport", "Kuma receipt delivery failed: ${error.javaClass.simpleName}")
        }
    }
}
