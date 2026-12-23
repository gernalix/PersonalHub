package com.gernalix.personalhub.core.database

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Native SQLite and filesystem boundaries, only inside the disposable library APK. */
@RunWith(AndroidJUnit4::class)
class InitialDatabaseDeviceTest {
    @Test fun interruptedPublicationCanRetryAndSurviveReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        check(!target.exists() && !PersonalHubDatabase.hasOpenInstance())

        try {
            var reachedPublication = false
            DatabaseVault.setTransferHooksForTests(object : DatabaseVault.TransferHooks {
                override fun beforeInitialDatabasePublish(stage: File) {
                    DatabaseVault.validate(context, stage)
                    reachedPublication = !target.exists()
                    error("Interrupted during first launch")
                }
            })
            assertFalse(DatabaseVault.ensureStartupReady(context))
            assertTrue("Database never reached publication", reachedPublication)
            assertFalse(target.exists())

            DatabaseVault.setTransferHooksForTests(null)
            assertTrue(DatabaseVault.ensureStartupReady(context))
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('first-open-test','{}')")
            PersonalHubDatabase.closeInstance()
            DatabaseVault.validate(context, target)
            assertTrue(DatabaseVault.ensureStartupReady(context))
            val reopened = PersonalHubDatabase.get(context).openHelper.readableDatabase
            reopened.query("SELECT json FROM hub_preferences WHERE namespace='first-open-test'").use {
                assertTrue(it.moveToFirst())
                assertEquals("{}", it.getString(0))
            }
        } finally {
            DatabaseVault.setTransferHooksForTests(null)
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }
}
