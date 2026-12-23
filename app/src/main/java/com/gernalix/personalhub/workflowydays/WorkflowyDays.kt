package com.gernalix.personalhub.workflowydays

import androidx.core.content.edit
import androidx.core.net.toUri
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.openHttpsLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/** A materialized Workflowy Calendar day. The deep link is deterministic from the UUID. */
data class WorkflowyDay(val date: LocalDate, val nodeId: String) {
    val deepLink: String get() = "https://workflowy.com/#/${nodeId.takeLast(12)}"
}

/** Profile-owned, portable index. The previous download-cache file is preserved read-only. */
object WorkflowyDaysStore {
    private const val NAMESPACE = "workflowy_days_index"
    private const val ROWS = "rows"
    private data class Index(
        val raw: String, val rows: List<WorkflowyDay>, val dates: Map<LocalDate, List<WorkflowyDay>>,
        val database: PersonalHubDatabase, val generation: Long,
    )
    @Volatile private var cached: Index? = null

    private fun legacyDays(context: Context, profileId: String): List<WorkflowyDay> {
        val legacy = context.getDatabasePath("workflowy_days.db")
        if (profileId != DatabaseProfiles.DEFAULT_PROFILE_ID || !legacy.isFile) return emptyList()
        return SQLiteDatabase.openDatabase(legacy.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT date,node_id FROM workflowy_days ORDER BY date,node_id", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(WorkflowyDay(LocalDate.parse(cursor.getString(0)), cursor.getString(1)))
                }
            }
        }
    }

    private fun preferences(context: Context): DatabasePreferences = DatabaseGate.access {
        val preferences = DatabasePreferences(context, NAMESPACE)
        if (!preferences.contains(ROWS)) {
            val days = legacyDays(context, DatabaseProfiles.activeProfileId(context))
            preferences.edit().putString(ROWS, encode(days)).apply()
        }
        preferences
    }

    fun prepareBackup(context: Context) { preferences(context) }

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        snapshot.seedPreferences(NAMESPACE) { mapOf(ROWS to encode(legacyDays(context, snapshot.profileId))) }
    }

    private fun encode(days: List<WorkflowyDay>): String = JSONArray().apply {
        days.distinctBy { it.date to it.nodeId }.sortedWith(compareBy<WorkflowyDay> { it.date }.thenBy { it.nodeId })
            .forEach { put(JSONArray().put(it.date.toString()).put(it.nodeId)) }
    }.toString()

    internal fun fingerprint(context: Context): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(index(context).raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun generation(database: PersonalHubDatabase): Long =
        database.openHelper.readableDatabase.query("SELECT generation FROM hub_generation WHERE id=1").use {
            check(it.moveToFirst()); it.getLong(0)
        }

    private fun index(context: Context): Index = DatabaseGate.access {
        val database = PersonalHubDatabase.get(context)
        val generation = generation(database)
        // Constant-size warm lookup. A restored database may reuse an old generation;
        // include the actual Room instance so it cannot reuse another file's index.
        cached?.takeIf { it.database === database && it.generation == generation }?.let { return@access it }
        val raw = requireNotNull(preferences(context).getString(ROWS, null))
        cached?.takeIf { it.raw == raw }?.let {
            return@access it.copy(database = database, generation = generation(database)).also { cached = it }
        }
        val array = JSONArray(raw)
        val rows = (0 until array.length()).map { position ->
            val row = array.getJSONArray(position)
            WorkflowyDay(LocalDate.parse(row.getString(0)), row.getString(1))
        }
        Index(raw, rows, rows.groupBy { it.date }, database, generation(database)).also { cached = it }
    }

    fun replaceAll(context: Context, days: List<WorkflowyDay>) = DatabaseGate.access {
        // One atomic preference-row replacement, including the intentionally empty index.
        DatabasePreferences(context, NAMESPACE).edit().putString(ROWS, encode(days)).apply()
    }

    fun findAll(context: Context, date: LocalDate): List<WorkflowyDay> =
        index(context).dates[date].orEmpty().toList()

    /** Returns a day only when its Workflowy target is unambiguous. */
    fun find(context: Context, date: LocalDate): WorkflowyDay? = findAll(context, date).singleOrNull()

    fun between(context: Context, from: LocalDate, to: LocalDate): List<WorkflowyDay> {
        require(!to.isBefore(from))
        return index(context).rows.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
    }
}

object WorkflowyDaysFeed {
    private val uuid = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** Accepts the compact HTTPS JSON feed for workflowy_days. */
    fun parse(raw: String): List<WorkflowyDay> {
        val text = raw.trim()
        require(text.isNotEmpty()) { "Empty Workflowy-days feed" }
        val root = JSONObject(text)
        require(root.getInt("schema_version") == 1) { "Unsupported Workflowy-days schema" }
        val rows = root.getJSONArray("workflowy_days")

        val unique = linkedMapOf<Pair<LocalDate, String>, WorkflowyDay>()
        repeat(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val parsedDate = try {
                LocalDate.parse(row.getString("date"))
            } catch (error: DateTimeParseException) {
                throw IllegalArgumentException("Invalid Workflowy day date at index $index", error)
            }
            val nodeId = row.getString("node_id")
            require(uuid.matches(nodeId)) { "Invalid Workflowy node UUID at index $index" }
            unique[parsedDate to nodeId] = WorkflowyDay(parsedDate, nodeId)
        }
        return unique.values.sortedWith(compareBy<WorkflowyDay> { it.date }.thenBy { it.nodeId })
    }
}

/** One-way, optional downloader for the Workflowy day index. */
object WorkflowyDaysSync {
    private const val PREFS = "workflowy_days_sync"
    private const val KEY_URL = "feed_url"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ETAG = "etag"
    private const val KEY_ETAG_INDEX = "etag_index"
    private const val KEY_STATUS = "status"
    private const val PERIODIC_WORK = "personalhub-workflowy-days-periodic"
    private const val NOW_WORK = "personalhub-workflowy-days-now"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun portableChoice(key: String, value: Any?) =
        key == KEY_ENABLED && value is Boolean

    private fun choices(context: Context) = DatabasePreferences.fromLegacy(context, PREFS, ::portableChoice)

    fun enabled(context: Context): Boolean = choices(context).getBoolean(KEY_ENABLED, false)

    fun prepareBackup(context: Context) {
        choices(context)
        WorkflowyDaysStore.prepareBackup(context)
    }

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        snapshot.seedLegacyPreferences(context, PREFS, ::portableChoice)
        WorkflowyDaysStore.prepareSnapshot(context, snapshot)
    }

    private fun isUnsupportedArrayFeedUrl(url: String): Boolean =
        (url).toUri().getQueryParameter("_shape")?.equals("array", ignoreCase = true) == true

    private fun retireLegacyFeed(context: Context, url: String?): Boolean {
        if (url == null || !isUnsupportedArrayFeedUrl(url)) return false
        val preferences = prefs(context)
        if (!enabled(context)) return false
        choices(context).edit().putBoolean(KEY_ENABLED, false).apply()
        preferences.edit { putString(KEY_STATUS, "unsupported_feed") }
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK)
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NOW_WORK)
        return true
    }

    fun configure(context: Context, feedUrl: String, enabled: Boolean = true) {
        require(feedUrl.startsWith("https://")) { "Workflowy-days feed must use HTTPS" }
        require(!isUnsupportedArrayFeedUrl(feedUrl)) { "Legacy array feed is no longer supported" }
        DatabaseGate.access {
            if (enabled) require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
            check(prefs(context).edit().putString(KEY_URL, feedUrl).remove(KEY_ETAG).commit())
            choices(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }
        if (enabled) {
            ensureScheduled(context)
            requestNow(context)
        } else {
            cancel(context)
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        DatabaseGate.access {
            if (enabled) {
                require(WorkflowyIntegrationSettings.isEnabled(context)) { "Workflowy integration is disabled" }
                val url = prefs(context).getString(KEY_URL, null)
                require(!url.isNullOrBlank()) { "Workflowy-days feed URL is not configured" }
                require(!isUnsupportedArrayFeedUrl(url)) { "Legacy array feed is no longer supported" }
            }
            choices(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }
        if (enabled) {
            ensureScheduled(context)
            requestNow(context)
        } else {
            cancel(context)
        }
    }

    fun status(context: Context): String = prefs(context).getString(KEY_STATUS, "idle") ?: "idle"

    fun deepLinksFor(context: Context, date: LocalDate): List<String> =
        if (!WorkflowyIntegrationSettings.isEnabled(context)) emptyList()
        else WorkflowyDaysStore.findAll(context, date).map { it.deepLink }

    /** Null means either no node for that date or more than one valid Workflowy Calendar node. */
    fun deepLinkFor(context: Context, date: LocalDate): String? =
        if (!WorkflowyIntegrationSettings.isEnabled(context)) null
        else WorkflowyDaysStore.find(context, date)?.deepLink

    fun open(context: Context, date: LocalDate): Boolean {
        val link = deepLinkFor(context, date) ?: return false
        return context.openHttpsLink(link, "workflowy.com", newTask = true)
    }

    /** Safe to call repeatedly; no work is scheduled until a feed URL has been configured. */
    fun ensureScheduled(context: Context) {
        if (!WorkflowyIntegrationSettings.isEnabled(context)) {
            cancel(context)
            return
        }
        val preferences = prefs(context)
        if (retireLegacyFeed(context, preferences.getString(KEY_URL, null))) return
        if (!enabled(context) || preferences.getString(KEY_URL, null).isNullOrBlank()) {
            cancel(context)
            return
        }
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<WorkflowyDaysWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun requestNow(context: Context) {
        if (!WorkflowyIntegrationSettings.isEnabled(context)) return
        val preferences = prefs(context)
        if (retireLegacyFeed(context, preferences.getString(KEY_URL, null))) return
        if (!enabled(context) || preferences.getString(KEY_URL, null).isNullOrBlank()) return
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            NOW_WORK,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WorkflowyDaysWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build(),
        )
    }

    private fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NOW_WORK)
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK)
        prefs(context).edit { putString(KEY_STATUS, "idle")}
    }

    internal fun conditionalEtag(context: Context): String? = prefs(context).let {
        if (it.getString(KEY_ETAG_INDEX, null) == WorkflowyDaysStore.fingerprint(context))
            it.getString(KEY_ETAG, null) else null
    }

    internal fun applyDownloadedDays(
        context: Context, profileId: String, feedUrl: String, days: List<WorkflowyDay>, etag: String?,
    ): Boolean = DatabaseGate.access {
        if (DatabaseProfiles.activeProfileId(context) != profileId ||
            prefs(context).getString(KEY_URL, null) != feedUrl || !enabled(context) ||
            !WorkflowyIntegrationSettings.isEnabled(context)) return@access false
        WorkflowyDaysStore.replaceAll(context, days)
        val edit = prefs(context).edit().putString(KEY_STATUS, "complete")
            .putString(KEY_ETAG_INDEX, WorkflowyDaysStore.fingerprint(context))
        if (etag == null) edit.remove(KEY_ETAG) else edit.putString(KEY_ETAG, etag)
        check(edit.commit())
        true
    }

    internal fun run(context: Context): Boolean {
        if (!WorkflowyIntegrationSettings.isEnabled(context)) return true
        val preferences = prefs(context)
        if (!enabled(context)) return true
        val url = preferences.getString(KEY_URL, null)?.takeIf { it.isNotBlank() } ?: return true
        val profileId = DatabaseProfiles.activeProfileId(context)
        if (retireLegacyFeed(context, url)) return true
        preferences.edit { putString(KEY_STATUS, "downloading") }

        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/json")
            val etag = conditionalEtag(context)
            etag?.let { connection.setRequestProperty("If-None-Match", it) }

            when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (etag == null) {
                        preferences.edit { putString(KEY_STATUS, "retry") }
                        return false
                    }
                    preferences.edit { putString(KEY_STATUS, "complete") }
                    true
                }
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val days = WorkflowyDaysFeed.parse(body)
                    applyDownloadedDays(context, profileId, url, days, connection.getHeaderField("ETag"))
                    true
                }
                else -> {
                    preferences.edit { putString(KEY_STATUS, "retry")}
                    false
                }
            }
        } catch (_: Exception) {
            preferences.edit { putString(KEY_STATUS, "retry")}
            false
        } finally {
            connection?.disconnect()
        }
    }
}

class WorkflowyDaysWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result =
        if (WorkflowyDaysSync.run(applicationContext)) Result.success() else Result.retry()
}
