package com.gernalix.personalhub

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.room.withTransaction
import androidx.security.state.SecurityPatchState
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Actual device state, not an OTA download/install timestamp. */
internal data class AndroidSystemSnapshot(
    val device: String,
    val androidVersion: String,
    val sdk: Int,
    val buildId: String,
    val incremental: String,
    val fingerprint: String,
    val securityPatch: String,
) {
    fun asJson(): JSONObject = JSONObject()
        .put("device", device)
        .put("android_version", androidVersion)
        .put("sdk", sdk)
        .put("build_id", buildId)
        .put("incremental", incremental)
        .put("fingerprint", fingerprint)
        .put("security_patch", securityPatch)
}

/**
 * Record independent system OTA and Google Play system (Mainline) observations in the existing
 * mutation_events stream shared by History and Audit. The first sample is a baseline, never an
 * invented installation; subsequent samples record the first detection of a changed state.
 */
internal suspend fun recordAndroidSystemSnapshots(
    db: PersonalHubDatabase,
    deviceId: String,
    system: AndroidSystemSnapshot,
    mainlinePatch: String?,
): Int = db.withTransaction {
    require(deviceId.isNotBlank())
    val sql = db.openHelper.writableDatabase
    var count = 0
    if (appendDeviceSnapshot(
            sql, deviceId, "system", "android_system", system.asJson(),
            "${system.device}: Android ${system.androidVersion} · build ${system.buildId} · patch ${system.securityPatch}",
        )
    ) count++
    if (!mainlinePatch.isNullOrBlank() && appendDeviceSnapshot(
            sql, deviceId, "mainline", "android_mainline",
            JSONObject().put("patch_level", mainlinePatch),
            "${system.device}: Google Play System · patch $mainlinePatch",
        )
    ) count++
    count
}

private fun appendDeviceSnapshot(
    sql: SupportSQLiteDatabase,
    deviceId: String,
    kind: String,
    entityType: String,
    after: JSONObject,
    title: String,
): Boolean {
    val previous = sql.query(
        """SELECT after_json FROM mutation_events
           WHERE module='settings' AND entity_type=? AND entity_id=?
             AND event_type IN (?,?)
           ORDER BY occurred_at DESC, rowid DESC LIMIT 1""",
        arrayOf(entityType, deviceId, "android.$kind.observed", "android.$kind.updated"),
    ).use { cursor ->
        if (cursor.moveToFirst()) JSONObject(cursor.getString(0)) else null
    }
    if (previous != null && previous.length() == after.length() &&
        after.keys().asSequence().all { key -> previous.has(key) && previous.opt(key) == after.opt(key) }
    ) return false
    val firstObservation = previous == null
    val before = previous ?: JSONObject().also { empty ->
        after.keys().forEach { key -> empty.put(key, JSONObject.NULL) }
    }
    MutationEventStore.append(sql, MutationEventDraft(
        transactionId = MutationEventStore.newTransactionId(),
        module = "settings",
        eventType = "android.$kind.${if (firstObservation) "observed" else "updated"}",
        entityType = entityType,
        entityId = deviceId,
        actorType = "system",
        actorSource = "device-state",
        beforeJson = before.toString(),
        afterJson = after.toString(),
        contextJson = JSONObject().put(
            "name",
            if (firstObservation) "$title (first observed)" else "$title (new version detected)",
        ).toString(),
    ))
    return true
}

/** No service or scheduler: sample on foreground entry, at most once per six hours per device. */
internal object AndroidSystemUpdateTracker {
    private const val TAG = "AndroidSystemUpdate"
    private const val PREFS = "android-system-update-observation"
    private val minIntervalMs = TimeUnit.HOURS.toMillis(6)

    @SuppressLint("UseKtx")
    suspend fun captureIfDue(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val previousCheck = prefs.getLong("last-check", 0L)
        val fingerprint = Build.FINGERPRINT
        if (now >= previousCheck && now - previousCheck < minIntervalMs &&
            prefs.getString("last-fingerprint", null) == fingerprint
        ) return

        val snapshot = AndroidSystemSnapshot(
            device = Build.MODEL,
            androidVersion = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            buildId = Build.ID,
            incremental = Build.VERSION.INCREMENTAL,
            fingerprint = fingerprint,
            securityPatch = Build.VERSION.SECURITY_PATCH,
        )
        // A Mainline read failure must not prevent OS tracking or replace a known patch with null.
        val mainlinePatch = runCatching {
            SecurityPatchState(context).getDeviceSecurityPatchLevel(
                SecurityPatchState.COMPONENT_SYSTEM_MODULES,
            ).toString()
        }.onFailure {
            Log.w(TAG, "Google Play System patch level unavailable; OS snapshot still recorded")
        }.getOrNull()

        val androidId = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID,
        )?.takeIf(String::isNotBlank) ?: "${Build.MANUFACTURER}:${Build.DEVICE}"
        recordAndroidSystemSnapshots(PersonalHubDatabase.get(context), androidId, snapshot, mainlinePatch)
        check(prefs.edit().putLong("last-check", now).putString("last-fingerprint", fingerprint).commit())
    }
}
