package com.gernalix.personalhub.core.database.capsules.gitdata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Retains the local validation/rollback coverage after removal of Git discovery and revision restore. */
@RunWith(AndroidJUnit4::class)
class GitDataRestoreDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun reset() {
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }
    @After fun cleanup() {
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        PersonalHubDatabase.closeInstance()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun localPatchPreviewApplyAndFailureKeepAtomicValidation() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('acct','Before','DKK','0',1,1)")
        val patch = JSONObject().put("format_version", 1).put("schema_version", PersonalHubDatabase.SCHEMA_VERSION)
            .put("patch_id", "native-local-patch").put("author", "synthetic").put("reason", "Local validation fixture")
            .put("operations", JSONArray().put(JSONObject().put("op", "update").put("table", "finance_accounts")
                .put("key", JSONObject().put("id", "acct")).put("expect", JSONObject().put("name", "Before"))
                .put("values", JSONObject().put("name", "After"))))
        fun name() = db.query("SELECT name FROM finance_accounts WHERE id='acct'").use { check(it.moveToFirst()); it.getString(0) }
        val bytes = patch.toString().toByteArray()
        assertEquals(1, GitPatchEngine.preview(context, bytes).updates)
        assertEquals("Before", name())
        GitPatchEngine.apply(context, bytes)
        assertEquals("After", name())
        assertThrows(Exception::class.java) { GitPatchEngine.apply(context, bytes) }
        val failing = JSONObject(patch.toString()).put("patch_id", "rollback-local-patch")
        failing.getJSONArray("operations").getJSONObject(0).put("expect", JSONObject().put("name", "After"))
            .put("values", JSONObject().put("name", "Must roll back"))
        failing.getJSONArray("operations").put(JSONObject().put("op", "update").put("table", "finance_accounts")
            .put("key", JSONObject().put("id", "missing")).put("values", JSONObject().put("name", "Missing")))
        assertThrows(Exception::class.java) { GitPatchEngine.apply(context, failing.toString().toByteArray()) }
        assertEquals("After", name())
        assertFalse(GitDataTracking.isPatchApplied(db, "rollback-local-patch"))
        val backup = DatabaseVault.backupCurrent(context)
        try {
            val hash = GitDataFormat.sha256(backup.readBytes())
            DatabaseVault.validate(context, backup)
            assertEquals(hash, GitDataFormat.sha256(backup.readBytes()))
        } finally { backup.delete() }
    }
}
