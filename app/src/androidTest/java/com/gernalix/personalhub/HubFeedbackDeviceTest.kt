package com.gernalix.personalhub

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.ui.HubFeedback
import com.gernalix.personalhub.core.ui.HubTheme
import com.gernalix.personalhub.core.database.HubActivityCapture
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Synthetic UI only: this suite must never run against the physical/user-data package. */
class HubFeedbackDeviceTest {
    @get:Rule val composeRule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun requireIsolatedEmulator() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".qa")) { "Feedback QA requires the isolated package" }
        check(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")) {
            "Feedback QA requires an emulator"
        }
    }

    @Test fun newestActionReplacesOldNoticeAndOnlyItsUndoRuns() {
        val originalUndone = AtomicInteger()
        val latestUndone = AtomicInteger()
        composeRule.setContent { HubTheme { Column(Modifier.fillMaxSize()) {} } }
        composeRule.runOnIdle {
            HubFeedback.post("Earlier action") { originalUndone.incrementAndGet(); true }
        }
        awaitText("Earlier action")
        composeRule.runOnIdle {
            // Deliberately exceed the transient buffer: the last action must still be delivered.
            repeat(100) { HubFeedback.post("Intermediate action $it") }
            HubFeedback.post("Latest action") { latestUndone.incrementAndGet(); true }
        }
        awaitText("Latest action")
        composeRule.onNodeWithText("Earlier action").assertDoesNotExist()
        composeRule.onNodeWithTag("hub-feedback-undo").performClick()
        composeRule.waitUntil(5_000) { latestUndone.get() == 1 }
        assertEquals(0, originalUndone.get())
        assertEquals(1, latestUndone.get())
    }

    @Test fun committedSemanticMutationShowsFeedbackWithoutFallbackCapture() {
        // The generic rule can resume before PH installs the foreground callbacks.
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(
            InstrumentationRegistry.getInstrumentation().targetContext).ready)
        composeRule.activityRule.scenario.recreate()
        composeRule.setContent { HubTheme { Column(Modifier.fillMaxSize()) {} } }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val uuid = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        try {
            // Reproduce the real capture mode without configuring a remote or scheduling a push.
            // PH installs capture in one schema transaction; match it rather than repeatedly
            // reparsing every existing trigger between individual DDL statements.
            db.beginTransaction()
            try {
                HubActivityCapture.uninstall(db)
                GitDataTracking.install(db, enqueueAll = false)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.execSQL(
                "INSERT INTO places(uuid,nickname,address,lat,lon,radius_m,notes,source_app,created_at,updated_at,archived,first_check_in_at_place) " +
                    "VALUES(?,'Feedback QA',NULL,NULL,NULL,NULL,NULL,'test',?,?,0,NULL)",
                arrayOf<Any?>(uuid, now, now),
            )
            awaitText("Created place “Feedback QA”")
            assertTrue(composeRule.onNodeWithTag("hub-feedback-toast").fetchSemanticsNode().boundsInWindow.height > 0)
        } finally {
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM places WHERE uuid=?", arrayOf(uuid))
                run {
                    GitDataTracking.uninstall(db)
                    HubActivityCapture.install(db, context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    @Test fun replacingNoticeDoesNotCancelUndoAlreadyRequested() {
        val started = AtomicBoolean()
        val completed = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        composeRule.setContent { HubTheme { Column(Modifier.fillMaxSize()) {} } }
        composeRule.runOnIdle {
            HubFeedback.post("Slow undo action") {
                started.set(true)
                release.await()
                completed.incrementAndGet()
                true
            }
        }
        awaitText("Slow undo action")
        composeRule.onNodeWithTag("hub-feedback-undo").performClick()
        composeRule.waitUntil(5_000) { started.get() }
        composeRule.runOnIdle { HubFeedback.post("Following action") }
        awaitText("Following action")
        release.complete(Unit)
        composeRule.waitUntil(5_000) { completed.get() == 1 }
        assertEquals(1, completed.get())
    }

    @Test fun nativeLocalHistoryKeepsOriginalBlobAndNulTextWithoutGitOrOversizedCursors() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE history_qa(id TEXT PRIMARY KEY NOT NULL,title TEXT COLLATE NOCASE,photo BLOB,number REAL)")
                        HubActivityCapture.createInternalTables(db)
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade expected")
                }).build(),
        )
        try {
            val db = helper.writableDatabase
            val store = com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
            store.install(db)
            GitDataTracking.setEditContext(db, "user", "qa", "Synthetic original", "original")
            val photo = ByteArray(3 * 1024 * 1024 + 7) { (it * 37).toByte() }
            val title = "Before\u0000after:é雪"
            val number = Math.nextUp(1.0)
            db.execSQL("INSERT INTO history_qa(id,title,photo,number) VALUES('item',?,?,?)", arrayOf<Any>(title, photo, number))
            val original = store.byTransaction(db, "original").single()
            val restored = requireNotNull(store.payload(db, original, before = false))
            org.junit.Assert.assertArrayEquals(photo, restored["photo"] as ByteArray)
            assertEquals(title, restored["title"])
            assertEquals(number.toBits(), (restored["number"] as Double).toBits())
            GitDataTracking.setEditContext(db, "user", "qa", "Synthetic rename", "rename")
            db.execSQL("UPDATE history_qa SET title=? WHERE id='item'", arrayOf(title.lowercase()))
            val renamed = store.byTransaction(db, "rename").single()
            assertEquals(listOf("title"), renamed.columns)
            assertEquals(mapOf("title" to title), store.payload(db, renamed, before = true))
            db.beginTransaction()
            try {
                GitDataTracking.setEditContext(db, "user", "qa", null, "rolled-back")
                db.execSQL("DELETE FROM history_qa WHERE id='item'")
            } finally { db.endTransaction() }
            assertTrue(store.byTransaction(db, "rolled-back").isEmpty())
            db.query("SELECT name FROM sqlite_master WHERE name IN ('hub_git_events','hub_git_pending')").use {
                assertTrue("Local capture created Git transport state", !it.moveToFirst())
            }
        } finally { helper.close() }
    }

    @Test fun undoRemainsVisibleAndClickableAboveActualKeyboard() {
        val undone = AtomicInteger()
        composeRule.setContent {
            HubTheme {
                var text by remember { mutableStateOf("") }
                Column(Modifier.fillMaxSize()) {
                    OutlinedTextField(text, { text = it }, Modifier.testTag("feedback-editor"))
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var activity: android.app.Activity? = null
        instrumentation.runOnMainSync {
            activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single()
        }
        val window = checkNotNull(activity).window
        instrumentation.runOnMainSync {
            // Match PH's edge-to-edge Activities and their manifest's adjustResize contract.
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        composeRule.onNodeWithTag("feedback-editor").performClick()
        fun imeBottom(): Int {
            var result = 0
            instrumentation.runOnMainSync {
                result = window.decorView.rootWindowInsets?.let {
                    WindowInsetsCompat.toWindowInsetsCompat(it, window.decorView)
                        .getInsets(WindowInsetsCompat.Type.ime()).bottom
                } ?: 0
            }
            return result
        }
        composeRule.waitUntil(10_000) { imeBottom() > 0 }
        composeRule.runOnIdle { HubFeedback.post("Keyboard action") { undone.incrementAndGet(); true } }
        awaitText("Keyboard action")
        var screenBottom = 0
        instrumentation.runOnMainSync {
            screenBottom = checkNotNull(activity).windowManager.currentWindowMetrics.bounds.height()
        }
        val notice = composeRule.onNodeWithTag("hub-feedback-toast").fetchSemanticsNode()
        androidx.test.uiautomator.UiDevice.getInstance(instrumentation).takeScreenshot(
            java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "feedback-above-ime.png"),
        )
        assertTrue(
            "Feedback overlaps the IME: bottom=${notice.boundsInWindow.bottom}, window=$screenBottom, ime=${imeBottom()}",
            notice.boundsInWindow.bottom <= screenBottom - imeBottom() + 2,
        )
        composeRule.onNodeWithTag("hub-feedback-undo").performClick()
        composeRule.waitUntil(5_000) { undone.get() == 1 }
        assertEquals(1, undone.get())
    }

    private fun awaitText(text: String) = composeRule.waitUntil(5_000) {
        runCatching { composeRule.onNodeWithText(text).fetchSemanticsNode() }.isSuccess
    }
}
