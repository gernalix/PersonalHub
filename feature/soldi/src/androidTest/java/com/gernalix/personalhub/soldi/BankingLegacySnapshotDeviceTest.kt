package com.gernalix.personalhub.soldi

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.*
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import com.gernalix.personalhub.soldi.api.SoldiBackupSettings
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class BankingLegacySnapshotDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = BankingSecureStore(context)
    private var owned = false
    private val cacheAlias = "personalhub.soldi.banking.cache"
    private val reconciliationAlias = "personalhub.soldi.banking.reconciliation"
    private val cacheFile get() = File(context.noBackupFilesDir, "soldi-banking-cache.enc")
    private val reconciliationFile get() = File(context.noBackupFilesDir, "soldi-banking-reconciliation.enc")
    private val credentialFile get() = File(context.noBackupFilesDir, "soldi-banking-credential.enc")
    private val reconciliation = """{"account_links":{"old-bank":"local"},"alerts":{"enabled":true,"threshold":"37.50"},"accepted_suggestions":{"old-bank:charge":"transaction"},"matched_transactions":{"charge":"transaction"},"observed_alerts":{"old-bank":"observed"},"notified_alerts":{"old-bank":"notified"}}"""

    @Before fun reset() {
        check(context.packageName == "com.gernalix.personalhub.soldi.test")
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk") || android.os.Build.HARDWARE.contains("ranchu"))
        owned = true
        resetOwnedData()
    }

    @After fun cleanup() { if (owned) resetOwnedData() }

    private fun resetOwnedData() {
        DatabaseGate.resume()
        PersonalHubDatabase.resetForTests()
        context.getSharedPreferences("personalhub_profiles", 0).edit().clear().commit()
        context.getSharedPreferences("personalhub_transfer", 0).edit().clear().commit()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        File(context.filesDir, "database-profiles").deleteRecursively()
        HubAutoExport.resetSchedulerForTests()
        store.disconnect()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    private fun sample(name: String) = BankingSnapshot(
        accounts = listOf(BankingAccount(
            MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }.take(24),
            "Fixture $name", listOf("EUR", "DKK"), listOf("ITAV"))),
        balances = emptyList(), transactions = emptyList(),
        cache = BankingCacheInfo(Instant.parse("2026-10-17T10:00:00Z"), 0, false, true, null, null),
    )

    private fun encrypted(plain: String, alias: String): ByteArray {
        val method = BankingSecureStore::class.java.getDeclaredMethod("encrypt", String::class.java, String::class.java)
        method.isAccessible = true
        return method.invoke(store, plain, alias) as ByteArray
    }

    private fun keys(): Set<String> = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList().toSet()
    private fun sourceHashes(): Map<String, String> = listOf(cacheFile, reconciliationFile, credentialFile)
        .flatMap { listOf(it, File(it.path + ".bak"), File(it.path + ".new")) }.filter(File::exists)
        .associate { it.name to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { b -> "%02x".format(b) } }

    private fun bundle(): File {
        HubAutoExport.registerPreparation { error("Bundle must not run live migrations") }
        HubAutoExport.registerSnapshotPreparation { app, snapshot -> SoldiBackupSettings.prepareSnapshot(app, snapshot) }
        return DatabaseVault.prepareDatabaseBundle(context)
    }

    private fun row(file: File): JSONObject = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='soldi.banking.v1'", null).use {
            assertTrue(it.moveToFirst()); JSONObject(it.getString(0))
        }
    }

    private fun verifyUnchanged(before: Map<String, String>, aliases: Set<String>, generation: Long) {
        assertEquals(before, sourceHashes())
        assertEquals(aliases, keys())
        assertEquals(generation, DatabaseVault.currentGeneration(context))
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("banking-snapshot-") })
    }

    @Test fun inactivePersonalAcquiresProtectedDataButNotCredentialsAndKeepsSources() {
        val personal = sample("personal-cache")
        cacheFile.writeBytes(encrypted(BankingJson.encode(personal), cacheAlias))
        reconciliationFile.writeBytes(encrypted(reconciliation, reconciliationAlias))
        credentialFile.writeBytes(byteArrayOf(1, 2, 3)) // No credential key: successful acquisition cannot depend on it.
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.EMPTY)
        try {
            assertTrue(DatabaseProfiles.switch(context, other.id))
            PersonalHubDatabase.resetForTests(); DatabaseGate.resume()
            val otherCache = sample("other-cache")
            store.saveCache(otherCache)
            val sources = sourceHashes(); val aliases = keys(); val generation = DatabaseVault.currentGeneration(context)
            val zip = bundle()
            try {
                DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { verified ->
                    assertEquals(other.id, verified.metadata.activeProfileId)
                    val restored = row(verified.members.getValue("profiles/personal.db"))
                    assertEquals(personal, BankingJson.decode(restored.getString("cache")))
                    val links = JSONObject(restored.getString("reconciliation"))
                    assertEquals("local", links.getJSONObject("account_links").getString("old-bank"))
                    assertEquals("37.50", links.getJSONObject("alerts").getString("threshold"))
                    assertEquals("transaction", links.getJSONObject("matched_transactions").getString("charge"))
                    assertEquals(setOf("cache", "reconciliation"), restored.keys().asSequence().toSet())
                    val otherData = row(verified.members.getValue("profiles/${other.id}.db"))
                    assertEquals(otherCache, BankingJson.decode(otherData.getString("cache")))
                    assertFalse(otherData.has("reconciliation"))
                }
                verifyUnchanged(sources, aliases, generation)
                assertEquals(other.id, DatabaseProfiles.activeProfileId(context))
                assertEquals(otherCache, store.readCache())
            } finally { zip.delete() }
        } finally {
            DatabaseGate.resume()
            DatabaseProfiles.switch(context, DatabaseProfiles.DEFAULT_PROFILE_ID)
            PersonalHubDatabase.resetForTests(); DatabaseGate.resume()
            DatabaseProfiles.delete(context, other.id)
        }
    }

    @Test fun canonicalCacheWinsWhileOnlyMissingReconciliationIsAcquired() {
        val canonical = sample("canonical")
        store.saveCache(canonical)
        cacheFile.writeBytes(byteArrayOf(1, 2, 3)) // Must not be decoded.
        reconciliationFile.writeBytes(encrypted(reconciliation, reconciliationAlias))
        val sources = sourceHashes(); val aliases = keys(); val generation = DatabaseVault.currentGeneration(context)
        val zip = bundle()
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use {
                val restored = row(it.members.getValue("profiles/personal.db"))
                assertEquals(canonical, BankingJson.decode(restored.getString("cache")))
                assertEquals("local", JSONObject(restored.getString("reconciliation")).getJSONObject("account_links").getString("old-bank"))
            }
            verifyUnchanged(sources, aliases, generation)
        } finally { zip.delete() }
    }

    @Test fun atomicRecoveryRunsOnlyInPrivateCopiesAndKeepsEveryOriginalGeneration() {
        val committed = sample("committed-backup")
        cacheFile.writeBytes(encrypted(BankingJson.encode(sample("interrupted-base")), cacheAlias))
        File(cacheFile.path + ".bak").writeBytes(encrypted(BankingJson.encode(committed), cacheAlias))
        File(cacheFile.path + ".new").writeBytes(byteArrayOf(4, 5, 6))
        File(reconciliationFile.path + ".bak").writeBytes(encrypted(reconciliation, reconciliationAlias))
        val sources = sourceHashes(); val aliases = keys(); val generation = DatabaseVault.currentGeneration(context)
        val zip = bundle()
        try {
            DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use {
                val restored = row(it.members.getValue("profiles/personal.db"))
                assertEquals(committed, BankingJson.decode(restored.getString("cache")))
                assertTrue(restored.has("reconciliation"))
            }
            verifyUnchanged(sources, aliases, generation)
            assertFalse(reconciliationFile.exists())
        } finally { zip.delete() }
    }

    private fun assertRefusedWithoutSourceChanges() {
        val sources = sourceHashes(); val aliases = keys(); val generation = DatabaseVault.currentGeneration(context)
        val error = assertThrows(IllegalStateException::class.java) { bundle() }
        assertEquals("Cannot acquire protected legacy banking data", error.message)
        verifyUnchanged(sources, aliases, generation)
        assertTrue(DatabasePreferences(context, "soldi.banking.v1").all.isEmpty())
    }

    @Test fun missingKeyRefusesAcquisitionWithoutCreatingAReplacementKey() {
        cacheFile.writeBytes(encrypted(BankingJson.encode(sample("needs-original-key")), cacheAlias))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(cacheAlias) }
        assertRefusedWithoutSourceChanges()
        assertFalse(keys().contains(cacheAlias))
    }

    @Test fun decryptedInvalidDataIsRefusedWithoutExposingParserInput() {
        cacheFile.writeBytes(encrypted("fixture-parser-input-must-not-appear-in-error", cacheAlias))
        assertRefusedWithoutSourceChanges()
    }

    @Test fun onlyUncommittedNewGenerationIsNotTreatedAsACompleteBackup() {
        File(cacheFile.path + ".new").writeBytes(encrypted(BankingJson.encode(sample("uncommitted")), cacheAlias))
        assertRefusedWithoutSourceChanges()
    }
}
