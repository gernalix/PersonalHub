package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Notification
import android.app.Person
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualAssetsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var store: ArchiveStore
    @Before fun setup() {
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        store = ArchiveStore(context)
    }
    @After fun close() { store.close() }
    private fun snapshot(text: String = "original") = JSONObject().put("package", "test.app")
        .put("key", "key").put("captured", "2026-11-14T10:00:00Z").put("text", text)
    private fun bitmap(color: Int = Color.BLUE) = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun count() = store.read { db -> db.rawQuery("SELECT count(*) FROM visual_assets", null).use { it.moveToFirst(); it.getInt(0) } }
    private fun refs(id: Long) = store.event(id)!!.snapshot.getJSONObject("visuals")
    private fun sbn(notification: Notification): StatusBarNotification {
        @Suppress("DEPRECATION")
        return StatusBarNotification(context.packageName, context.packageName, 1, null, 1, 1, 0,
            notification, android.os.Process.myUserHandle(), 1000)
    }
    @Test fun repeatedImagesShareBytesAcrossRolesAndEventsWithoutMutatingInput() {
        val image = bitmap()
        val input = snapshot().put("visuals", JSONObject().put("forged", "external"))
        val first = store.append(input, "POSTED", visuals = listOf(CapturedVisual("app", image), CapturedVisual("avatar", image)))
        repeat(20) { store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("avatar", image))) }
        assertEquals(1, count())
        assertEquals(refs(first).getString("app"), refs(first).getString("avatar"))
        assertEquals("external", input.getJSONObject("visuals").getString("forged"))
        assertFalse(refs(first).has("forged"))
        assertEquals(21, store.query("original").size)
        store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("avatar", bitmap(Color.RED))))
        assertEquals(2, count())
        assertArrayEquals(VisualAssets.encode(image)!!.second, store.visual(refs(first).getString("app")))
        assertFalse(visibleSnapshot(store.event(first)!!.snapshot).contains("visuals"))
    }
    @Test fun appIconIsReusedUntilPackageChangeWithoutRerenderingOrRehashing() {
        val packages = org.robolectric.Shadows.shadowOf(context.packageManager)
        packages.setApplicationIcon(context.packageName, android.graphics.drawable.BitmapDrawable(context.resources, bitmap()))
        val notification = sbn(Notification.Builder(context, "test").build())
        VisualAssets.invalidateApp(context.packageName)
        val first = VisualAssets.capture(context, notification).single { it.role == "app" }
        val encoded = requireNotNull(first.encoded())
        repeat(20) {
            val next = VisualAssets.capture(context, notification).single { it.role == "app" }
            assertSame(first, next)
            assertSame(encoded, next.encoded())
        }
        packages.setApplicationIcon(context.packageName, android.graphics.drawable.BitmapDrawable(context.resources, bitmap(Color.RED)))
        VisualAssets.invalidateApp(context.packageName)
        val refreshed = VisualAssets.capture(context, notification).single { it.role == "app" }
        assertNotSame(first, refreshed)
        // An actual package-icon change preserves both historical images.
        val a = store.append(snapshot(), "POSTED", visuals = listOf(first))
        val b = store.append(snapshot(), "POSTED", visuals = listOf(refreshed))
        assertNotEquals(refs(a).getString("app"), refs(b).getString("app"))
        assertEquals(2, count())
    }
    @Test fun oversizedNoisyImageIsDownscaledAndByteBounded() {
        val image = Bitmap.createBitmap(500, 500, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(7)
        image.setPixels(IntArray(500 * 500) { random.nextInt() }, 0, 500, 0, 0, 500, 500)
        val (scaled, bytes) = requireNotNull(VisualAssets.encode(image))
        assertTrue(maxOf(scaled.width, scaled.height) <= 48)
        assertTrue(bytes.size in 1..32768)
        val id = store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("avatar", image)))
        assertNotNull(store.visual(refs(id).getString("avatar")))
        VisualAssets.validate(store.readableDatabase, true)
    }
    @Test fun brokenOptionalImageDoesNotDropTextOrValidImage() {
        val broken = bitmap().apply { recycle() }
        val id = store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("avatar", broken), CapturedVisual("app", bitmap())))
        assertEquals("original", store.event(id)!!.snapshot.getString("text"))
        assertEquals(1, refs(id).length())
        assertTrue(context.getSharedPreferences("notification_status", 0).getBoolean("visuals_limited", false))
    }
    @Test fun quotaScanOnlyRunsForNewImagesAndRunsOncePerEvent() {
        SQLiteDatabase.create(null).use { db ->
            var quotaReads = 0
            db.setCustomScalarFunction("count_quota_read") { value ->
                quotaReads++
                value
            }
            db.execSQL("CREATE TABLE assets(hash TEXT PRIMARY KEY, data BLOB, bytes INTEGER, width INTEGER, height INTEGER)")
            db.execSQL("""CREATE VIEW visual_assets AS
                SELECT hash, data, CAST(count_quota_read(bytes) AS INTEGER) AS bytes, width, height FROM assets""")
            db.execSQL("""CREATE TRIGGER save_visual INSTEAD OF INSERT ON visual_assets
                BEGIN INSERT INTO assets VALUES(NEW.hash, NEW.data, NEW.bytes, NEW.width, NEW.height); END""")
            val existing = CapturedVisual("app", bitmap())
            val hash = requireNotNull(existing.encoded()).hash
            db.execSQL("INSERT INTO assets(hash,bytes) VALUES(?,1)", arrayOf(hash))

            val text = snapshot()
            assertFalse(VisualAssets.persist(db, emptyList(), text))
            assertFalse(text.has("visuals"))
            assertEquals("Text-only events never read image quotas", 0, quotaReads)

            val broken = CapturedVisual("avatar", bitmap().apply { recycle() })
            assertTrue(VisualAssets.persist(db, listOf(broken), snapshot()))
            assertEquals("Unusable images never read image quotas", 0, quotaReads)

            val repeated = snapshot()
            assertFalse(VisualAssets.persist(db, listOf(existing), repeated))
            assertEquals(hash, repeated.getJSONObject("visuals").getString("app"))
            assertEquals("Existing images never read image quotas", 0, quotaReads)

            val newImages = listOf(CapturedVisual("avatar", bitmap(Color.RED)), CapturedVisual("notification", bitmap(Color.GREEN)))
            val expanded = snapshot()
            assertFalse(VisualAssets.persist(db, newImages, expanded))
            assertEquals(2, expanded.getJSONObject("visuals").length())
            // There was one stored row when the event first needed space.
            assertEquals("New images share a single quota scan", 1, quotaReads)
        }
    }
    @Test fun imagesWithinOneEventShareTheRemainingCountAndPreserveExistingReferences() {
        val image = bitmap()
        val first = store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("app", image)))
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            repeat(VisualAssets.MAX_COUNT - 2) { i ->
                db.execSQL("INSERT INTO visual_assets VALUES(?,?,1,1,1)", arrayOf("fixture-$i", byteArrayOf(1)))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val id = store.append(snapshot("still captured"), "POSTED", visuals = listOf(
            CapturedVisual("app", image), CapturedVisual("avatar", bitmap(Color.RED)), CapturedVisual("notification", bitmap(Color.GREEN)),
        ))
        assertEquals(VisualAssets.MAX_COUNT, count())
        assertEquals(refs(first).getString("app"), refs(id).getString("app"))
        assertTrue(refs(id).has("avatar"))
        assertFalse(refs(id).has("notification"))
        assertEquals(1, store.query("still captured").size)
    }
    @Test fun aggregateByteLimitStopsNewImagesWhileTextContinues() {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val bytes = ByteArray(32768)
            repeat(1024) { i -> db.execSQL("INSERT INTO visual_assets VALUES(?,?,32768,1,1)", arrayOf("fixture-$i", bytes)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val id = store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("avatar", bitmap())))
        assertFalse(store.event(id)!!.snapshot.has("visuals"))
        assertEquals(1024, count())
        assertEquals(1, store.query("original").size)
    }
    @Test fun backupAndRestorePreserveImagesReferencesAndRevision() {
        val before = store.backupRevision()
        val id = store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("app", bitmap())))
        val hash = refs(id).getString("app")
        val bytes = store.visual(hash)!!
        assertTrue(store.backupRevision() > before)
        val file = context.cacheDir.resolve("visual-roundtrip.sqlite").apply { delete() }
        try {
            store.backupSnapshot(file)
            store.append(snapshot("later"), "POSTED", visuals = listOf(CapturedVisual("avatar", bitmap(Color.RED))))
            file.inputStream().use(store::restoreSnapshot)
            assertEquals(1, count())
            assertEquals(hash, refs(id).getString("app"))
            assertArrayEquals(bytes, store.visual(hash))
            VisualAssets.validate(store.readableDatabase, true)
        } finally { file.delete() }
    }
    @Test fun oldV2BackupRestoresWithoutImagesAndKeepsItsText() {
        store.append(snapshot(), "POSTED")
        val file = context.cacheDir.resolve("visual-legacy.sqlite").apply { delete() }
        try {
            store.backupSnapshot(file)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("DROP TABLE visual_assets")
            }
            file.inputStream().use(store::restoreSnapshot)
            assertEquals(0, count())
            assertEquals("original", store.query().single().snapshot.getString("text"))
            assertEquals(2, store.readableDatabase.version)
        } finally { file.delete() }
    }
    @Test fun restoreRejectsCorruptImageBytesWithoutReplacingLiveArchive() {
        store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("app", bitmap())))
        val file = context.cacheDir.resolve("visual-corrupt.sqlite").apply { delete() }
        try {
            store.backupSnapshot(file)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("UPDATE visual_assets SET data=zeroblob(bytes)")
            }
            assertTrue(runCatching { file.inputStream().use(store::restoreSnapshot) }.isFailure)
            assertEquals("original", store.query().single().snapshot.getString("text"))
            VisualAssets.validate(store.readableDatabase, true)
        } finally { file.delete() }
    }
    @Test fun restoreRejectsMissingReferencedImageWithoutReplacingLiveArchive() {
        store.append(snapshot(), "POSTED", visuals = listOf(CapturedVisual("app", bitmap())))
        val file = context.cacheDir.resolve("visual-missing.sqlite").apply { delete() }
        try {
            store.backupSnapshot(file)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("DELETE FROM visual_assets")
            }
            assertTrue(runCatching { file.inputStream().use(store::restoreSnapshot) }.isFailure)
            assertEquals(1, count())
            VisualAssets.validate(store.readableDatabase, true)
        } finally { file.delete() }
    }
    @Test fun manySendersAreBoundedAndHistoricalPersonIconsAreCaptured() {
        fun person(index: Int) = Person.Builder().setName("Sender $index").setKey("sender-$index")
            .setIcon(Icon.createWithBitmap(bitmap(Color.BLUE + index))).build()
        val historicalStyle = Notification.MessagingStyle(Person.Builder().setName("Me").build())
            .addHistoricMessage(Notification.MessagingStyle.Message("earlier", 900, person(0)))
            .addMessage("latest", 1000, Person.Builder().setName("No icon").build())
        val historical = VisualAssets.capture(context, sbn(Notification.Builder(context, "test").setStyle(historicalStyle).build()))
        assertTrue(historical.any { it.role == "sender:" + stableKey("sender-0", "", "Sender 0") })
        val many = Notification.MessagingStyle(Person.Builder().setName("Me").build())
        repeat(12) { many.addMessage("message $it", 1000L + it, person(it)) }
        val captured = VisualAssets.capture(context, sbn(Notification.Builder(context, "test").setStyle(many).build()))
        assertEquals(4, captured.size)
        assertTrue(captured.any { it.role == "sender:" + stableKey("sender-11", "", "Sender 11") })
        val fallback = VisualAssets.capture(context, sbn(Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info).build()))
        assertTrue(fallback.any { it.role == "notification" })
    }
    @Test fun captureUsesDeliveredAvatarAndPersonIconsAndIgnoresUriIcons() {
        val image = bitmap()
        val person = Person.Builder().setName("Alex").setKey("sender").setIcon(Icon.createWithBitmap(image)).build()
        val style = Notification.MessagingStyle(Person.Builder().setName("Me").build()).addMessage("hello", 1000, person)
        val notification = Notification.Builder(context, "test").setLargeIcon(Icon.createWithBitmap(image)).setStyle(style).build()
        val captured = VisualAssets.capture(context, sbn(notification))
        assertTrue(captured.any { it.role == "avatar" })
        assertTrue(captured.any { it.role.startsWith("sender:") })
        assertTrue(captured.size <= 4)
        assertTrue(captured.all { maxOf(it.bitmap.width, it.bitmap.height) <= 96 })
        val uriNotification = Notification.Builder(context, "test")
            .setLargeIcon(Icon.createWithContentUri("content://not-authorized/secret")).build()
        assertFalse(VisualAssets.capture(context, sbn(uriNotification)).any { it.role == "avatar" })
    }
}
