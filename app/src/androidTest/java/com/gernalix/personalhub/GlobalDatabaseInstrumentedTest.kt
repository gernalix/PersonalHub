package com.gernalix.personalhub

import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAttachment
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ExistingWorkPolicy
import com.gernalix.personalhub.core.database.*
import com.supercontacts.app.data.repository.PeoplePhotoBinding
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import com.gernalix.personalhub.notifications.api.NotificationsHistory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Runs only on an emulator with an imported real-data copy and an explicit SAF test folder. */
@RunWith(AndroidJUnit4::class)
class GlobalDatabaseInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private class CountingExportScheduler : HubAutoExport.Scheduler {
        val cancelledLegacy = AtomicInteger(0)
        val recovery = AtomicInteger(0)
        val export = AtomicInteger(0)
        override fun cancelLegacyWork(context: Context) { cancelledLegacy.incrementAndGet() }
        override fun enqueuePeriodicRecovery(context: Context) { recovery.incrementAndGet() }
        override fun enqueueAutoExport(context: Context, policy: ExistingWorkPolicy) { export.incrementAndGet() }
    }
    private class MemoryExportPublisher : DatabaseVault.ExportPublisher {
        val files = mutableMapOf<String, MemoryExportFile>()
        override fun create(name: String): DatabaseVault.ExportFile = MemoryExportFile(name, this).also { files[name] = it }
        override fun open(identity: String): DatabaseVault.ExportFile? = files[identity]
        override fun find(name: String): DatabaseVault.ExportFile? = files[name]
        override fun list(): List<DatabaseVault.ExportFile> = files.values.toList()
        override fun rename(source: DatabaseVault.ExportFile, newName: String): DatabaseVault.ExportFile {
            val current = source as MemoryExportFile
            val bytes = current.bytes
            files.remove(requireNotNull(current.name))
            return MemoryExportFile(newName, this).also {
                it.bytes = bytes
                files[newName] = it
            }
        }
        override fun writeFrom(source: File, target: DatabaseVault.ExportFile) {
            (target as MemoryExportFile).bytes = source.readBytes()
        }
        override fun openRead(source: DatabaseVault.ExportFile) =
            (source as MemoryExportFile).bytes.inputStream()
    }
    private class MemoryExportFile(private val displayName: String, private val owner: MemoryExportPublisher) : DatabaseVault.ExportFile {
        var bytes = ByteArray(0)
        override val identity: String get() = displayName
        override val name: String get() = displayName
        override fun delete(): Boolean {
            owner.files.remove(displayName)
            return true
        }
    }
    private class QaExportDestination(private val context: Context) : AutoCloseable {
        private val transfer = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
        private val previousFolder = transfer.getString("tree_uri", null)
        private val useRealFolder = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("realSaf") == "true"
        private val publisher = if (useRealFolder) null else MemoryExportPublisher()
        private val folder = if (useRealFolder) {
            check(previousFolder?.contains("PersonalHubQA-AutoExport") == true) {
                "Select the dedicated PersonalHubQA-AutoExport folder before testing"
            }
            requireNotNull(DocumentFile.fromTreeUri(context, Uri.parse(requireNotNull(previousFolder))))
        } else null

        init {
            HubAutoExport.setSchedulerForTests(CountingExportScheduler())
            if (publisher != null) {
                DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
                check(transfer.edit().putString("tree_uri", "content://personalhub.test/export").commit())
            }
        }

        fun bytes(name: String): ByteArray {
            if (publisher != null) return publisher.files.getValue(name).bytes
            val file = requireNotNull(folder?.findFile(name)) { "Missing export $name" }
            return requireNotNull(context.contentResolver.openInputStream(file.uri)).use { it.readBytes() }
        }

        fun sourceFile(name: String): DocumentFile =
            requireNotNull(folder?.createFile("application/pdf", name)) { "The fixture requires real SAF" }

        override fun close() {
            transfer.edit().apply {
                if (previousFolder == null) remove("tree_uri") else putString("tree_uri", previousFolder)
            }.commit()
            DatabaseVault.setExportPublisherFactoryForTests(null)
            HubAutoExport.resetSchedulerForTests()
        }
    }

    private fun requireEmulatorOnly() {
        check(android.os.Build.MODEL.contains("sdk", ignoreCase = true) &&
            android.os.Build.HARDWARE in setOf("ranchu", "goldfish")) { "Mutation QA must run on the emulator" }
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*"))) {
            "Mutation QA requires the isolated QA package"
        }
    }
    private fun requireEmulator() {
        requireEmulatorOnly()
        check(DatabaseVault.folder(context)?.contains("PersonalHubQA") == true) { "Choose the isolated PersonalHubQA SAF folder first" }
    }
    private fun exportCopy(): File {
        val root = requireNotNull(DocumentFile.fromTreeUri(context, Uri.parse(DatabaseVault.folder(context))))
        val file = requireNotNull(root.findFile("personalhub.db"))
        return File(context.cacheDir, "qa-readback.db").also { local ->
            context.contentResolver.openInputStream(file.uri).use { input -> local.outputStream().use { requireNotNull(input).copyTo(it) } }
        }
    }
    private fun scalar(sql: String): Long = PersonalHubDatabase.get(context).openHelper.readableDatabase.query(sql).use { c -> assertTrue(c.moveToFirst()); c.getLong(0) }
    private fun generation() = scalar("SELECT generation FROM hub_generation WHERE id=1")
    @Test fun completeProfileRoundTripPreservesEveryOwnedTableAndWidgetTargets() {
        requireEmulatorOnly()
        val destination = QaExportDestination(context)
        val backup = File.createTempFile("qa-complete-profile-", ".db", context.cacheDir)
        val substances = com.gernalix.sostanze.widget.SubstancesWidgetPrefs
        val timer = com.example.multitimetracker.widget.QuickEventWidgetPrefs
        val widgetId = 950021
        val timerTarget = com.example.multitimetracker.core.quickevent.QuickEventTarget.Template(804L)
        val namespace = "qa-profile-completeness"
        try {
            substances.save(context, widgetId, 725L)
            timer.save(context, widgetId, timerTarget)
            DatabasePreferences(context, namespace).edit().putString("marker", "before export").commit()
            assertTrue(DatabaseVault.exportNow(context))
            backup.writeBytes(destination.bytes("personalhub.db"))
            val asset = "com.gernalix.personalhub.core.database.PersonalHubDatabase/${PersonalHubDatabase.SCHEMA_VERSION}.json"
            val entities = org.json.JSONObject(context.assets.open(asset).bufferedReader().use { it.readText() })
                .getJSONObject("database").getJSONArray("entities")
            val domainTables = (0 until entities.length()).mapTo(mutableSetOf()) {
                entities.getJSONObject(it).getString("tableName")
            }.apply {
                removeAll(setOf("hub_sync_pending", "hub_sync_known", "hub_generation", "sync_meta", "sync_queue", "sync_shadow"))
                addAll(setOf("mutation_events", "personalhub_backup_profile"))
            }
            val before = logicalHashes(backup, domainTables)
            assertEquals(domainTables, before.keys)
            substances.save(context, widgetId, 999L)
            timer.save(context, widgetId, com.example.multitimetracker.core.quickevent.QuickEventTarget.Template(999L))
            DatabasePreferences(context, namespace).edit().putString("marker", "after export").commit()
            DatabaseVault.importDatabaseFile(context, backup)
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            assertEquals(725L, substances.read(context, widgetId))
            assertEquals(timerTarget, timer.read(context, widgetId))
            val copy = DatabaseVault.backupCurrent(context)
            try {
                val after = logicalHashes(copy, domainTables)
                assertEquals(domainTables, after.keys)
                assertTrue("Restored rows differ in " + before.keys.filter { before[it] != after[it] }, before == after)
                Log.i("PersonalHubQA", "Restored and compared ${before.size} authoritative profile tables")
            } finally { copy.delete() }
        } finally {
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            substances.delete(context, intArrayOf(widgetId))
            timer.delete(context, intArrayOf(widgetId))
            DatabasePreferences(context, namespace).edit().clear().commit()
            backup.delete()
            destination.close()
        }
    }

    @Test fun automaticPreparationIncludesLegacyBankReconciliationButNotCredentials() {
        requireEmulatorOnly()
        val destination = QaExportDestination(context)
        val legacy = File(context.noBackupFilesDir, "soldi-banking-reconciliation.enc")
        val credential = File(context.noBackupFilesDir, "soldi-banking-credential.enc")
        val backup = File.createTempFile("qa-banking-backup-", ".db", context.cacheDir)
        val namespace = "soldi.banking.v1"
        val keyAlias = "personalhub.soldi.banking.reconciliation"
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val prefs = DatabasePreferences(context, namespace)
        val fixture = "qa-existing-bank-account"
        val credentialMarker = "QA-DEVICE-LOCAL-CREDENTIAL-ONLY"
        var ownsFixture = false
        try {
            assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
            check(!legacy.exists() && !credential.exists() && !store.containsAlias(keyAlias))
            check(!prefs.contains("reconciliation"))
            ownsFixture = true
            val purposes = android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            val key = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                init(android.security.keystore.KeyGenParameterSpec.Builder(keyAlias, purposes)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            }.generateKey()
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            }
            val payload = org.json.JSONObject().put(
                "account_links", org.json.JSONObject().put(fixture, "qa-existing-local-account"),
            ).toString().toByteArray()
            legacy.writeBytes(cipher.iv + cipher.doFinal(payload))
            credential.writeText(credentialMarker)

            HubAutoExport.prepare(context)
            assertTrue(requireNotNull(prefs.getString("reconciliation", null)).contains(fixture))
            assertFalse(legacy.exists())
            assertEquals(credentialMarker, credential.readText())
            assertTrue(DatabaseVault.exportNow(context))
            val bytes = destination.bytes("personalhub.db")
            assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(credentialMarker))
            backup.writeBytes(bytes)
            prefs.edit().remove("reconciliation").commit()
            DatabaseVault.importDatabaseFile(context, backup)
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            assertTrue(requireNotNull(DatabasePreferences(context, namespace)
                .getString("reconciliation", null)).contains(fixture))
        } finally {
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            if (ownsFixture) {
                DatabasePreferences(context, namespace).edit().remove("reconciliation").commit()
                legacy.delete()
                credential.delete()
                if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
            }
            backup.delete()
            destination.close()
        }
    }

    @Test fun restoredSubstanceAlertRearmsOnlyTheSavedSchedule() = runBlocking {
        requireEmulatorOnly()
        val destination = QaExportDestination(context)
        val namespace = "sostanze_random_alerts"
        val legacy = context.getSharedPreferences(namespace, Context.MODE_PRIVATE)
        val alerts = com.gernalix.sostanze.hub.SubstancesAlerts
        val id = 291011L
        val fireAt = System.currentTimeMillis() + 86_400_000L
        val scopedIdentity = "${DatabaseProfiles.DEFAULT_PROFILE_ID}.substance-$id"
        val backup = File.createTempFile("qa-substance-backup-", ".db", context.cacheDir)

        fun pending(identity: String): android.app.PendingIntent? {
            val intent = android.content.Intent()
                .setClassName(context, "com.gernalix.sostanze.notifications.SostanzeNotificationReceiver")
                .setAction("com.gernalix.sostanze.RANDOM_ALERT.$identity.$fireAt")
                .setData(com.gernalix.personalhub.contracts.database.HubDeepLinkContract.featureUri(
                    "sostanze", "random-alert", identity, fireAt.toString(),
                ))
            return android.app.PendingIntent.getBroadcast(
                context, identity.hashCode() xor fireAt.hashCode(), intent,
                android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        }

        try {
            assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
            legacy.edit().putStringSet("ids", setOf(id.toString()))
                .putString("$id.label", "QA alert fixture")
                .putBoolean("$id.enabled", true).putInt("$id.count", 1)
                .putString("$id.window", "DAY").putStringSet("$id.scheduled", setOf(fireAt.toString())).commit()
            com.gernalix.sostanze.hub.SubstancesBackupSettings.migrate(context)
            val prefs = DatabasePreferences(context, namespace)
            assertEquals("QA alert fixture", prefs.getString("$id.label", null))
            assertTrue(alerts.restore(context, replanExpired = false))
            assertNotNull(pending(scopedIdentity))
            assertNull(pending("substance-$id"))
            assertTrue(DatabaseVault.exportNow(context))
            backup.writeBytes(destination.bytes("personalhub.db"))

            alerts.retire(context)
            assertNull(pending(scopedIdentity))
            prefs.edit().putBoolean("$id.enabled", false).commit()
            legacy.edit().clear().commit()
            DatabaseVault.importDatabaseFile(context, backup)
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            assertTrue(DatabasePreferences(context, namespace).getBoolean("$id.enabled", false))
            assertTrue(alerts.restore(context, replanExpired = false))
            assertNotNull(pending(scopedIdentity))
        } finally {
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            alerts.retire(context)
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
                "DELETE FROM hub_preferences WHERE namespace=?", arrayOf(namespace),
            )
            legacy.edit().clear().commit()
            backup.delete()
            destination.close()
        }
    }

    @Test fun restoredSoldiAttachmentRetainsExactBytesWithoutItsSource() = runBlocking {
        requireEmulatorOnly()
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("realSaf") == "true")
        val destination = QaExportDestination(context)
        val original = destination.sourceFile("qa-soldi-${java.util.UUID.randomUUID()}.pdf")
        val exported = File.createTempFile("qa-soldi-export-", ".db", context.cacheDir)
        val bytes = ByteArray(600_019).also { java.util.Random(9042L).nextBytes(it) }
        val accountId = java.util.UUID.randomUUID().toString()
        var transaction = 0L
        try {
            val source = original.uri
            requireNotNull(context.contentResolver.openOutputStream(source, "wt")).use { it.write(bytes) }
            val finance = com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule(context)
            finance.saveAccount(com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount(
                id = accountId, name = "QA portable attachment", currency = "EUR",
            ))
            transaction = finance.saveTransaction(com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft(
                title = "QA portable attachment", amount = "-12", accountId = accountId, currency = "EUR",
            ))
            // Model a database created before attachments became photo-only.
            // Keep the PDF backup and recovery checks independent of new entry rules.
            suspend fun legacyDocument(title: String): FinanceAttachment {
                val row = FinanceAttachment(transactionId = transaction, kind = "URI", uri = source.toString(),
                    title = title, mimeType = "application/pdf")
                PersonalHubDatabase.get(context).financeDao().add(row)
                return row
            }
            val attachment = legacyDocument("QA original")
            assertTrue(DatabaseVault.exportNow(context))
            assertTrue(original.delete())
            val reopenedSource = runCatching { context.contentResolver.openInputStream(source) }.getOrNull()
            reopenedSource?.close()
            assertNull(reopenedSource)
            DatabasePreferences(context, "qa-attachment-export").edit().putString("value", "second export").commit()
            assertTrue(DatabaseVault.exportNow(context))
            val lastGood = destination.bytes("personalhub.db").copyOf()
            val missing = legacyDocument("QA missing")
            assertTrue(runCatching { DatabaseVault.exportNow(context) }.isFailure)
            assertArrayEquals(lastGood, destination.bytes("personalhub.db"))
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
                "DELETE FROM finance_attachments WHERE id=?", arrayOf(missing.id),
            )

            exported.writeBytes(lastGood)
            DatabaseVault.importDatabaseFile(context, exported)
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            val restored = Uri.Builder().scheme("content").authority("${context.packageName}.soldi.attachments")
                .appendPath(attachment.id).build()
            assertArrayEquals(bytes, context.contentResolver.openInputStream(restored)!!.use { it.readBytes() })
            Log.i("PersonalHubQA", "Soldi attachment matched its original bytes after source removal and import")
            assertEquals("second export", DatabasePreferences(context, "qa-attachment-export").getString("value", null))
        } finally {
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            val cleanup = PersonalHubDatabase.get(context).openHelper.writableDatabase
            if (transaction != 0L) cleanup.execSQL("DELETE FROM finance_transactions WHERE id=?", arrayOf(transaction))
            cleanup.execSQL("DELETE FROM finance_accounts WHERE id=?", arrayOf(accountId))
            DatabasePreferences(context, "qa-attachment-export").edit().clear().commit()
            if (original.exists()) original.delete()
            exported.delete()
            destination.close()
        }
    }

    @Test fun backupAndRestoreProfileAndSeparateNotificationsOnAndroid() {
        requireEmulatorOnly()
        val destination = QaExportDestination(context)
        val profileFile = File(context.cacheDir, "qa-profile-roundtrip.db")
        val archiveFile = File(context.cacheDir, "qa-notifications-roundtrip.sqlite")
        val archivePath = File(context.noBackupFilesDir, "notifications.sqlite")
        val namespace = "qa-backup-roundtrip"
        var testProfile: DatabaseProfile? = null
        try {
            DatabasePreferences(context, namespace).edit().putString("value", "profile fixture").commit()
            testProfile = DatabaseProfiles.create(context, "QA backup fixture", DatabaseProfileInitMode.CLONE_CURRENT)
            val profile = testProfile
            NotificationsArchiveBackup.revision(context)
            val captured = "2026-10-09T10:00:00Z"
            val fixtureId = SQLiteDatabase.openDatabase(archivePath.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT min(coalesce((SELECT min(id) FROM events),0),0)-1", null).use {
                    check(it.moveToFirst())
                    it.getLong(0)
                }
            }
            val laterKey = "qa-later-$fixtureId"
            val payload = org.json.JSONObject().put("text", "QA backup message")
                .put("package", "qa.backup").put("captured", captured).toString()
            SQLiteDatabase.openDatabase(archivePath.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL(
                    "INSERT INTO events(id,kind,package,nkey,captured,payload) VALUES(?,'POSTED','qa.backup','qa-fixture',?,?)",
                    arrayOf<Any>(fixtureId, captured, payload),
                )
                db.execSQL("INSERT INTO event_search(docid,content) VALUES(?,'qa backup message')", arrayOf(fixtureId))
            }
            assertTrue(DatabaseVault.exportNow(context))
            assertTrue(DatabaseVault.exportInactiveProfiles(context))
            assertTrue(DatabaseVault.exportAuxiliaryNow(context, NotificationsArchiveBackup))
            val profileName = "personalhub-${profile.id}.db"
            assertTrue(destination.bytes("personalhub.db").isNotEmpty())
            profileFile.writeBytes(destination.bytes(profileName))
            archiveFile.writeBytes(destination.bytes("notifications.sqlite"))

            DatabaseProfiles.delete(context, profile.id)
            assertEquals(profile, DatabaseVault.restoreInactiveProfile(context, Uri.fromFile(profileFile)))
            assertEquals(DatabaseProfiles.DEFAULT_PROFILE_ID, DatabaseProfiles.activeProfileId(context))
            assertTrue(DatabaseProfiles.switch(context, profile.id))
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            assertEquals("profile fixture", DatabasePreferences(context, namespace).getString("value", null))
            assertTrue(DatabaseProfiles.switch(context, DatabaseProfiles.DEFAULT_PROFILE_ID))
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()

            SQLiteDatabase.openDatabase(archivePath.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("INSERT INTO active VALUES(?)", arrayOf(laterKey))
            }
            NotificationsArchiveBackup.restore(context, Uri.fromFile(archiveFile))
            val found = NotificationsHistory.query(context, "qa backup message", null, null, null, null, 10)
            assertTrue(found.any { it.eventId == fixtureId && it.body == "QA backup message" })
            SQLiteDatabase.openDatabase(archivePath.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT 1 FROM active WHERE nkey=?", arrayOf(laterKey)).use { assertFalse(it.moveToFirst()) }
            }
            SQLiteDatabase.openDatabase(archivePath.path + ".pre-restore", null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("SELECT 1 FROM active WHERE nkey=?", arrayOf(laterKey)).use { assertTrue(it.moveToFirst()) }
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            DatabaseGate.resume()
            testProfile?.let { profile ->
                if (DatabaseProfiles.activeProfileId(context) == profile.id) {
                    DatabaseProfiles.switch(context, DatabaseProfiles.DEFAULT_PROFILE_ID)
                    PersonalHubDatabase.closeInstance()
                    DatabaseGate.resume()
                }
                if (DatabaseProfiles.list(context).any { it.id == profile.id }) DatabaseProfiles.delete(context, profile.id)
            }
            DatabasePreferences(context, namespace).edit().clear().commit()
            profileFile.delete()
            archiveFile.delete()
            destination.close()
        }
    }

    @Test fun roomAndTimerWritesScheduleAndProduceExportWithoutPolling() = runBlocking {
        val scheduler = CountingExportScheduler()
        val publisher = MemoryExportPublisher()
        HubAutoExport.setSchedulerForTests(scheduler)
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val prefs = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
        val previousFolder = DatabaseVault.folder(context)
        val previousExportedGeneration = DatabaseVault.exportedGeneration(context)
        val previousError = DatabaseVault.error(context)
        val owner = PersonalHubDatabase.get(context)
        val db = owner.openHelper.writableDatabase
        prefs.edit().putString("tree_uri", "content://personalhub.test/export").putLong("exported_generation", generation()).remove("error").commit()
        var contactId = 0L
        try {
            owner.withTransaction {
                contactId = owner.contactsDao().insertContact(com.supercontacts.app.data.local.ContactEntity(publicId = "qa-export-trigger", createdAt = 1, updatedAt = 1))
            }
            val roomGeneration = generation()
            assertEquals(1, scheduler.export.get())
            assertTrue(DatabaseVault.exportNow(context))
            assertEquals(roomGeneration, DatabaseVault.exportedGeneration(context))
            assertTrue(publisher.files.getValue(PersonalHubDatabase.DB_NAME).bytes.isNotEmpty())
            assertEquals(setOf(PersonalHubDatabase.DB_NAME), publisher.files.keys)

            val beforeTimerExportRequests = scheduler.export.get()
            DatabasePreferences(context, "qa_timer_export_trigger").edit().putInt("value", 1).commit()
            assertTrue(scheduler.export.get() > beforeTimerExportRequests)
            assertTrue(DatabaseVault.exportNow(context))
            assertEquals(generation(), DatabaseVault.exportedGeneration(context))
            assertEquals(setOf(PersonalHubDatabase.DB_NAME), publisher.files.keys)
        } finally {
            if (contactId != 0L) db.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(contactId))
            db.execSQL("DELETE FROM hub_preferences WHERE namespace='qa_timer_export_trigger'")
            prefs.edit().apply {
                if (previousFolder == null) remove("tree_uri") else putString("tree_uri", previousFolder)
                putLong("exported_generation", previousExportedGeneration)
                if (previousError == null) remove("error") else putString("error", previousError)
            }.commit()
            DatabaseVault.setExportPublisherFactoryForTests(null)
            HubAutoExport.resetSchedulerForTests()
        }
    }
    @Test fun autoExportRetiresLegacyBackupAndKeepsOnlyCanonicalFile() {
        requireEmulatorOnly()
        val publisher = MemoryExportPublisher()
        DatabaseVault.setExportPublisherFactoryForTests { _, _ -> publisher }
        val prefs = context.getSharedPreferences("personalhub_transfer", Context.MODE_PRIVATE)
        val previousFolder = DatabaseVault.folder(context)
        val previousBackupIdentity = prefs.getString("backup_document_uri", null)
        try {
            prefs.edit()
                .putString("tree_uri", "content://personalhub.test/export")
                .putString("backup_document_uri", "personalhub.db.bak")
                .commit()
            publisher.create("personalhub.db.bak")
            assertTrue(DatabaseVault.exportNow(context))
            assertEquals(setOf(PersonalHubDatabase.DB_NAME), publisher.files.keys)
            assertNull(prefs.getString("backup_document_uri", null))
        } finally {
            prefs.edit().apply {
                if (previousFolder == null) remove("tree_uri") else putString("tree_uri", previousFolder)
                if (previousBackupIdentity == null) remove("backup_document_uri")
                else putString("backup_document_uri", previousBackupIdentity)
            }.commit()
            DatabaseVault.setExportPublisherFactoryForTests(null)
        }
    }

    @Test fun backupCurrentUsesOneTransientFileAndCleansLegacyCopies() {
        requireEmulatorOnly()
        val databaseDir = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!
        val legacyA = File(databaseDir, "personalhub-backup-legacy-a.db").apply { writeText("legacy") }
        val legacyB = File(databaseDir, "personalhub-backup-legacy-b.db").apply { writeText("legacy") }
        val first = DatabaseVault.backupCurrent(context)
        val second = DatabaseVault.backupCurrent(context)
        try {
            assertEquals(first.canonicalPath, second.canonicalPath)
            assertEquals(context.cacheDir.canonicalPath, second.parentFile!!.canonicalPath)
            assertTrue(second.isFile)
            assertFalse(legacyA.exists())
            assertFalse(legacyB.exists())
            assertTrue(
                databaseDir.listFiles().orEmpty().none {
                    it.name.startsWith("personalhub-backup-") && it.name.endsWith(".db")
                },
            )
        } finally {
            second.delete()
        }
    }

    @Test fun cleanIdleStartupHasRecoveryButNoDirtyPollingThread() {
        val scheduler = CountingExportScheduler()
        HubAutoExport.setSchedulerForTests(scheduler)
        try {
            val before = Thread.getAllStackTraces().keys.count { it.name == "personalhub-dirty-check" }
            HubAutoExport.start(context)
            Thread.sleep(2500)
            val after = Thread.getAllStackTraces().keys.count { it.name == "personalhub-dirty-check" }
            assertEquals(1, scheduler.cancelledLegacy.get())
            assertEquals(1, scheduler.recovery.get())
            assertEquals(before, after)
        } finally {
            HubAutoExport.resetSchedulerForTests()
        }
    }
    private fun automaticCopy() = readAutomaticProfile(context, File(context.cacheDir, "qa-automatic-readback.db"))
    private fun waitForExport(expectedGeneration: Long, label: String) {
        val deadline = System.currentTimeMillis() + 45_000
        var actual = -1L
        while (System.currentTimeMillis() < deadline) {
            try { actual = DatabaseVault.validate(context, automaticCopy()) } catch (_: Exception) { }
            if (actual >= expectedGeneration) {
                advanceSyntheticInterval(context)
                Log.i("PersonalHubQA", "$label generation=$expectedGeneration exported=$actual integrity=ok")
                return
            }
            Thread.sleep(300)
        }
        fail("$label not exported; expected=$expectedGeneration actual=$actual error=${DatabaseVault.error(context)}")
    }
    @Test fun committedAddEditDeleteInEveryModuleReachSafWithoutManualExport() {
        requireEmulator()
        advanceSyntheticInterval(context)
        DatabaseVault.exportNow(context)
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val cases = listOf(
            Triple("contacts", "id", "updated_at"),
            Triple("sessions", "id", "title"),
            Triple("places", "uuid", "nickname"),
            Triple("substances", "id", "name"),
            Triple("word_entries", "id", "original_word"),
        )
        for ((table, primary, changedColumn) in cases) {
            val id = if (primary == "uuid") "'00000000-7316-4840-8000-000000000001'" else "-731684"
            val before = scalar("SELECT COUNT(*) FROM `$table`")
            val columns = db.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            val projection = columns.joinToString(",") { column -> when {
                column == primary -> id
                table == "contacts" && column == "public_id" -> "'qa-731684-person'"
                table in listOf("sessions", "substances") && column == "canonical_id" -> "'qa-731684-$table'"
                table == "substances" && column == "canonical_name" -> "'qa-731684-name'"
                else -> "`$column`"
            } }
            try {
                db.beginTransaction()
                try { db.execSQL("INSERT INTO `$table` (${columns.joinToString(",") { "`$it`" }}) SELECT $projection FROM `$table` LIMIT 1"); db.setTransactionSuccessful() }
                finally { db.endTransaction() }
                assertEquals(before + 1, scalar("SELECT COUNT(*) FROM `$table`"))
                waitForExport(generation(), "$table add")
                db.execSQL("UPDATE `$table` SET `$changedColumn` = ? WHERE `$primary` = $id", arrayOf<Any>(if (changedColumn == "updated_at") System.currentTimeMillis() else "PersonalHub QA edited"))
                waitForExport(generation(), "$table edit")
                db.execSQL("DELETE FROM `$table` WHERE `$primary` = $id")
                waitForExport(generation(), "$table delete")
                assertEquals(before, scalar("SELECT COUNT(*) FROM `$table`"))
            } finally { db.execSQL("DELETE FROM `$table` WHERE `$primary` = $id") }
        }
        val beforeRollback = generation()
        db.beginTransaction()
        try { db.execSQL("UPDATE contacts SET updated_at=updated_at+1") } finally { db.endTransaction() }
        assertEquals("Rolled-back changes must not advance the durable generation", beforeRollback, generation())
    }
    private fun logicalHash(): String {
        val file = DatabaseVault.backupCurrent(context)
        return try {
            HubPhotoMediaStore.sha256(logicalHashes(file).entries.joinToString("\n").toByteArray())
        } finally { file.delete() }
    }

    private fun logicalHashes(file: File, included: Set<String>? = null): Map<String, String> =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val tables = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT IN ('android_metadata','room_master_table') ORDER BY name",
                null,
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }.filter { included == null || it in included }
            tables.associateWith { table ->
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val rows = db.rawQuery("SELECT * FROM `$table`", null).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) add((0 until cursor.columnCount).joinToString("") { column ->
                            val type = cursor.getType(column)
                            val value = when (type) {
                                android.database.Cursor.FIELD_TYPE_NULL -> ""
                                android.database.Cursor.FIELD_TYPE_BLOB -> HubPhotoMediaStore.sha256(cursor.getBlob(column))
                                else -> cursor.getString(column)
                            }
                            "$type:${value.length}:$value"
                        })
                    }
                }
                rows.sorted().forEach { digest.update(it.toByteArray()); digest.update(0.toByte()) }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }

    @Test fun settingsAndConcurrentWritesReachExport() {
        requireEmulator()
        advanceSyntheticInterval(context)
        val preferences = DatabasePreferences(context, "qa_731684")
        val executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 20).map { key -> executor.submit { preferences.edit().putInt("key$key", key).commit() } }
            val exporting = executor.submit { DatabaseVault.exportNow(context) }
            jobs.forEach { it.get() }; exporting.get()
            assertEquals(20, preferences.all.size)
            waitForExport(generation(), "20 concurrent preference commits")
            val copy = automaticCopy()
            SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='qa_731684'", null).use { c -> assertTrue(c.moveToFirst()); assertEquals(20, org.json.JSONObject(c.getString(0)).length()) }
            }
            val before = generation()
            preferences.edit().putInt("key0", 0).apply()
            assertEquals("Unchanged preference writes must not create export loops", before, generation())
        } finally {
            executor.shutdownNow()
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL("DELETE FROM hub_preferences WHERE namespace='qa_731684'")
        }
        waitForExport(generation(), "preference cleanup")
    }
    @Test fun reopeningFailureRollsBackEveryTable() {
        requireEmulator()
        val before = logicalHash()
        val invalid = DatabaseVault.backupCurrent(context)
        SQLiteDatabase.openDatabase(invalid.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("UPDATE room_master_table SET identity_hash='invalid-identity'") }
        val error = runCatching { DatabaseVault.importDatabase(context, Uri.fromFile(invalid)) }.exceptionOrNull()
        assertTrue(error is ImportRolledBack)
        assertEquals(before, logicalHash())
        invalid.delete()
        Log.i("PersonalHubQA", "post-replacement Room reopen failure: complete logical rollback verified")
    }
    @Test fun invalidImportsPreserveRowsAndGeneration() {
        requireEmulator()
        val before = logicalHash()
        val initialGeneration = generation()
        val people = scalar("SELECT COUNT(*) FROM contacts")
        val corrupt = File(context.cacheDir, "qa-corrupt.db").apply { writeText("not sqlite") }
        assertTrue(runCatching { DatabaseVault.importDatabase(context, Uri.fromFile(corrupt)) }.isFailure)
        assertEquals(initialGeneration, generation())
        DatabaseVault.exportNow(context)
        val incompatible = exportCopy()
        SQLiteDatabase.openDatabase(incompatible.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 999 }
        assertTrue(runCatching { DatabaseVault.importDatabase(context, Uri.fromFile(incompatible)) }.isFailure)
        assertEquals(initialGeneration, generation())
        assertEquals(people, scalar("SELECT COUNT(*) FROM contacts"))
        assertEquals(before, logicalHash())
        Log.i("PersonalHubQA", "corrupt+incompatible imports rejected; every table logically unchanged")
    }
    @Test fun repeatedImportsDeleteOrphansButProtectAPendingRollbackCopy() {
        requireEmulatorOnly()
        // CI invokes this scenario three times, each in a fresh QA process.
        DatabaseVault.requireReplacementAvailable(context)
        val databaseDir = context.getDatabasePath(PersonalHubDatabase.DB_NAME).parentFile!!
        val pending = DatabaseVault.backupCurrent(context).renameTo(File(databaseDir, "personalhub-pre-import-pending.db"))
        assertTrue(pending)
        val pendingFile = File(databaseDir, "personalhub-pre-import-pending.db")
        val orphan = DatabaseVault.backupCurrent(context).renameTo(File(databaseDir, "personalhub-pre-import-orphan.db"))
        assertTrue(orphan)
        val orphanFile = File(databaseDir, "personalhub-pre-import-orphan.db")
        val marker = File(context.filesDir, "personalhub-import.pending")
        try {
            marker.writeText(pendingFile.path)
            DatabaseVault.cleanupOrphanedPreImportBackups(context)
            assertTrue("The pending marker must protect its rollback copy", pendingFile.isFile)
            assertFalse("Unreferenced pre-import copies must be removed", orphanFile.exists())
        } finally {
            marker.delete()
            DatabaseVault.cleanupOrphanedPreImportBackups(context)
        }
        val source = DatabaseVault.backupCurrent(context)
        try {
            DatabaseVault.importDatabase(context, Uri.fromFile(source))
            assertFalse("A committed import must retire its journal", marker.exists())
            assertThrows(DatabaseReplacementPending::class.java) {
                DatabaseVault.requireReplacementAvailable(context)
            }
            val leftovers = databaseDir.listFiles().orEmpty().filter {
                it.name.startsWith("personalhub-pre-import-") && it.name.endsWith(".db")
            }
            assertTrue("Completed imports must not accumulate rollback copies: $leftovers", leftovers.isEmpty())
        } finally {
            source.delete()
        }
    }
    @Test fun newMultiplePhotosCommitExportAndCascadeTogether() = runBlocking {
        requireEmulator()
        advanceSyntheticInterval(context)
        val owner = PersonalHubDatabase.get(context)
        val db = owner.openHelper.writableDatabase
        val photoBytes = db.query("SELECT bytes FROM people_photos LIMIT 2").use { c -> buildList { while(c.moveToNext()) add(c.getBlob(0)) } }
        assertEquals("Two source photos required", 2, photoBytes.size)
        val references = photoBytes.map { HubPhotoMediaStore.stageOriginal(it, "image/*").reference }
        var contactId = 0L
        try {
            owner.withTransaction {
                contactId = owner.contactsDao().insertContact(com.supercontacts.app.data.local.ContactEntity(publicId = "qa-731684-photo", createdAt = 1, updatedAt = 1))
                references.forEachIndexed { index, reference ->
                    owner.contactsDao().insertField(com.supercontacts.app.data.local.ContactFieldEntity(contactId = contactId, fieldType = "photo", value = reference, addedAt = 1, position = index))
                }
                PeoplePhotoBinding.attach(owner, contactId)
            }
            references.forEach(HubPhotoMediaStore::discard)
            references.forEachIndexed { index, reference -> assertNull(HubPhotoMediaStore.staged(reference)); assertArrayEquals(photoBytes[index], owner.photoDao().find(reference)!!.bytes) }
            waitForExport(generation(), "two photo BLOBs committed with one person")
            assertEquals(2L, scalar("SELECT COUNT(*) FROM people_photos WHERE contact_id=$contactId"))
            val replacement = HubPhotoMediaStore.stageOriginal(photoBytes[1], "image/*").reference
            owner.withTransaction {
                db.execSQL("UPDATE contact_fields SET value=? WHERE contact_id=? AND position=0", arrayOf<Any>(replacement, contactId))
                PeoplePhotoBinding.attach(owner, contactId)
            }
            HubPhotoMediaStore.discard(replacement)
            assertArrayEquals(photoBytes[1], owner.photoDao().find(replacement)!!.bytes)
            waitForExport(generation(), "photo BLOB replacement")
            db.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(contactId))
            assertEquals(0L, scalar("SELECT COUNT(*) FROM people_photos WHERE contact_id=$contactId"))
            waitForExport(generation(), "person deletion cascades photos")
        } finally {
            if (contactId != 0L) db.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(contactId))
            references.forEach(HubPhotoMediaStore::discard)
        }
    }
    @Test fun photoBlobsAndRelationshipsRemainValidAfterOpeningAllDaos() {
        requireEmulator()
        val owner = PersonalHubDatabase.get(context)
        owner.contactsDao(); owner.placeDao(); owner.dao(); owner.wordPulseDao()
        assertEquals(37L, scalar("SELECT COUNT(*) FROM people_photos"))
        assertEquals(0L, scalar("SELECT COUNT(*) FROM people_photos p LEFT JOIN contacts c ON p.contact_id=c.id LEFT JOIN contact_fields f ON p.field_id=f.id WHERE c.id IS NULL OR f.id IS NULL"))
        DatabaseVault.exportNow(context)
        DatabaseVault.validate(context, exportCopy())
        Log.i("PersonalHubQA", "all DAOs share one owner; photos=37 SHA256+FK verified")
    }
}
