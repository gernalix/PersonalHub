package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.notifications.R
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CollectorContinuityScreenTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: ArchiveStore

    @Before fun prepareArchive() {
        closeArchive()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        CollectorContinuity.preferences(context).edit().clear().commit()
        store = ArchiveStore.get(context)
        assertTrue(store.continuityEnabled())
    }

    @After fun closeArchive() {
        val field = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? ArchiveStore)?.close()
        field.set(null, null)
    }

    @Test fun screenRendersWhileTheArchiveIsLocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val locked = thread(name = "fixture-archive-lock") {
            store.withRestoreLock {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            openArchive().use {
                waitForText(R.string.archive_limits)
                assertTrue("The archive lock should still be held", locked.isAlive)
                compose.onNode(isToggleable()).assertIsNotEnabled()
                release.countDown()
                waitForChoice(enabled = true)
            }
        } finally {
            release.countDown()
            locked.join(2_000)
        }
    }

    @Test fun rejectedSettingWriteKeepsTheConfirmedValueAndCanBeRetried() {
        openArchive().use {
            waitForChoice(enabled = true)
            store.writableDatabase.execSQL("""CREATE TEMP TRIGGER reject_collector_choice BEFORE UPDATE ON collector_settings
                BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END""")
            compose.onNode(isToggleable()).performClick()
            waitForText(R.string.collector_mode_setting_error)
            compose.onNode(isToggleable()).assertIsOn()
            assertTrue(store.continuityEnabled())

            store.writableDatabase.execSQL("DROP TRIGGER reject_collector_choice")
            compose.onNode(isToggleable()).performClick()
            waitForChoice(enabled = false)
            assertFalse(store.continuityEnabled())
            compose.onNodeWithText(context.getString(R.string.collector_mode_setting_error)).assertDoesNotExist()
        }
    }

    @Test fun updatesTheVisibleChoiceWhenTheArchiveOwnerChangesIt() {
        openArchive().use {
            waitForChoice(enabled = true)
            store.setContinuityEnabled(false)
            waitForChoice(enabled = false)
        }
    }

    private fun openArchive() = Robolectric.buildActivity(
        NotificationsActivity::class.java, Intent(context, NotificationsActivity::class.java),
    ).setup()

    private fun waitForChoice(enabled: Boolean) {
        val state = if (enabled) isOn() else isOff()
        compose.waitUntil(5_000) {
            compose.onAllNodes(isToggleable() and isEnabled() and state).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForText(resource: Int) {
        val text = context.getString(resource)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
