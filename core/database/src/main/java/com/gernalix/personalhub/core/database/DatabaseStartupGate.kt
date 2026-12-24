package com.gernalix.personalhub.core.database

import android.app.Activity
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.CompletableFuture

data class DatabaseStartupStatus(
    val ready: Boolean,
    val currentVersion: Int?,
    val requiredVersion: Int,
    val reason: String?,
)

object DatabaseStartupGate {
    @Volatile private var preparedInProcess = false
    @Volatile private var applicationStartup: CompletableFuture<DatabaseStartupStatus>? = null
    private val startupThread = ThreadLocal<Boolean>()

    fun requiresDatabaseRecovery(): Boolean = applicationStartup?.getNow(null)?.ready == false

    /** Reuse the validated application startup on every resume. Never reopen a frozen profile. */
    internal fun readyForWidgetUpdate(context: Context): Boolean {
        if (applicationStartup == null) return status(context).ready
        // accessIfOpen waits for startup before taking the database lock. Release that
        // lock before a provider needs to dispatch a Room query to another thread.
        return DatabaseGate.accessIfOpen { preparedInProcess } == true
    }

    /** Opportunistic operational logging must never bootstrap a database ahead of its owner. */
    internal fun readyForOperationalHistory(): Boolean {
        val startup = applicationStartup
        return if (startup == null) PersonalHubDatabase.hasOpenInstance()
        else startup.getNow(null)?.ready == true
    }

    fun startApplicationStartup(context: Context, prepare: () -> Boolean, installUi: () -> Unit) {
        check(applicationStartup == null)
        val completion = CompletableFuture<DatabaseStartupStatus>()
        val main = Handler(Looper.getMainLooper())
        applicationStartup = completion
        Thread({
            startupThread.set(true)
            val result = try {
                readStatus(context, prepare(), validate = false)
            } catch (error: Exception) {
                Log.e("DatabaseStartup", "Database preparation failed", error)
                startupFailed(context)
            } finally {
                startupThread.remove()
            }
            main.post {
                startupThread.set(true)
                try {
                    if (result.ready) installUi()
                    preparedInProcess = result.ready
                    completion.complete(result)
                } catch (error: Exception) {
                    Log.e("DatabaseStartup", "Application wiring failed", error)
                    preparedInProcess = false
                    completion.complete(startupFailed(context))
                } finally {
                    startupThread.remove()
                }
            }
        }, "personalhub-database-startup").start()
    }

    /** Wait before acquiring any database lock. Activities defer instead of blocking Android UI. */
    internal fun awaitApplicationStartup() {
        val completion = applicationStartup ?: return
        if (completion.isDone || startupThread.get() == true) return
        check(Looper.myLooper() != Looper.getMainLooper()) { "Database startup is still in progress" }
        completion.join()
    }

    /** Recovery UI also waits for interrupted imports to settle, then opens even on failure. */
    fun deferRecoveryUntilStartupCompletes(activity: Activity): Boolean {
        val completion = applicationStartup ?: return false
        if (completion.isDone) return false
        showPreparing(activity)
        onStartupComplete(activity, completion) { activity.recreate() }
        return true
    }

    private fun onStartupComplete(
        activity: Activity,
        completion: CompletableFuture<DatabaseStartupStatus>,
        onResult: (DatabaseStartupStatus) -> Unit,
    ) {
        val main = Handler(Looper.getMainLooper())
        completion.thenAccept { result ->
            main.post {
                if (!activity.isFinishing && !activity.isDestroyed) onResult(result)
            }
        }
    }

    private fun startupFailed(context: Context) = DatabaseStartupStatus(
        ready = false,
        currentVersion = null,
        requiredVersion = PersonalHubDatabase.SCHEMA_VERSION,
        reason = context.getString(R.string.personalhub_database_startup_failed),
    )

    /**
     * Restore can invalidate readiness before replacing the database. Reopening the gate
     * requires the expected schema on disk.
     */
    fun onApplicationStartupChecked(context: Context, ready: Boolean) {
        val file = context.applicationContext.getDatabasePath(PersonalHubDatabase.DB_NAME)
        preparedInProcess = ready && file.isFile && runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, DatabaseVault.preserveOnCorruption).use {
                it.version == PersonalHubDatabase.SCHEMA_VERSION
            }
        }.getOrDefault(false)
    }

    fun status(context: Context): DatabaseStartupStatus {
        awaitApplicationStartup()
        val initial = applicationStartup?.getNow(null)
        return readStatus(context, initial?.ready != false)
    }

    private fun readStatus(context: Context, canOpen: Boolean, validate: Boolean = true): DatabaseStartupStatus {
        val app = context.applicationContext
        val file = app.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val currentVersion = if (file.isFile) {
            runCatching {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, DatabaseVault.preserveOnCorruption).use { it.version }
            }.getOrNull()
        } else null
        val requiredVersion = PersonalHubDatabase.SCHEMA_VERSION
        if (file.isFile && currentVersion != requiredVersion && !DatabaseVault.supportsStartupUpgrade(currentVersion)) {
            return DatabaseStartupStatus(
                ready = false,
                currentVersion = currentVersion,
                requiredVersion = requiredVersion,
                reason = if (currentVersion == null) {
                    "The PersonalHub database is unreadable. Existing data was preserved."
                } else {
                    "Database schema $currentVersion is installed, but this PersonalHub build requires schema $requiredVersion. Existing data was preserved."
                },
            )
        }
        val ready = canOpen && if (validate) DatabaseVault.ensureStartupReady(app) else currentVersion == requiredVersion
        return DatabaseStartupStatus(
            ready = ready,
            currentVersion = currentVersion,
            requiredVersion = requiredVersion,
            reason = if (ready) null else DatabaseVault.error(app),
        )
    }

    fun blockIfNotReady(activity: Activity): Boolean {
        val completion = applicationStartup
        if (preparedInProcess && completion?.isDone != false) return false
        showPreparing(activity)

        if (completion != null && (!completion.isDone || completion.getNow(null)?.ready == false)) {
            onStartupComplete(activity, completion) { result ->
                if (result.ready) activity.recreate() else showBlocked(activity, result)
            }
            return true
        }
        val app = activity.applicationContext
        Thread {
            val result = runCatching {
                status(app).also { ready ->
                    if (ready.ready) PersonalHubDatabase.get(app).openHelper.writableDatabase
                }
            }.getOrElse { startupFailed(app) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (result.ready) {
                    preparedInProcess = true
                    activity.recreate()
                } else {
                    showBlocked(activity, result)
                }
            }
        }.start()
        return true
    }

    private fun showPreparing(activity: Activity) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val preparing = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        preparing.addView(ProgressBar(activity))
        preparing.addView(TextView(activity).apply {
            text = activity.getString(R.string.personalhub_database_preparing)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        activity.setContentView(preparing)
    }

    private fun showBlocked(activity: Activity, status: DatabaseStartupStatus) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val current = status.currentVersion?.toString() ?: activity.getString(R.string.personalhub_database_schema_unreadable)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.personalhub_database_update_required)
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(activity).apply {
            text = activity.getString(
                R.string.personalhub_database_blocked_details,
                current,
                status.requiredVersion,
                status.reason ?: activity.getString(R.string.personalhub_database_not_ready),
            )
            textSize = 16f
            setPadding(0, dp(16), 0, dp(20))
        })
        root.addView(Button(activity).apply {
            text = activity.getString(R.string.personalhub_database_close)
            setOnClickListener { activity.finishAffinity() }
        })
        activity.setContentView(root)
    }
}
