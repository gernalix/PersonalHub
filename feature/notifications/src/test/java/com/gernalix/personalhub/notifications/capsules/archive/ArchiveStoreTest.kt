package com.gernalix.personalhub.notifications.capsules.archive
import android.app.Notification
import android.app.Person
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId


@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
class ArchiveStoreTest {
    private lateinit var store: ArchiveStore
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Before fun setup(){ context.noBackupFilesDir.resolve("notifications.sqlite").delete(); store=ArchiveStore(context) }
    @After fun close(){
        store.close()
        // The public History API opens its own singleton; release that owner too
        // so the next test cannot reuse a connection to a deleted fixture file.
        val field=ArchiveStore::class.java.getDeclaredField("instance").apply{isAccessible=true}
        (field.get(null) as? ArchiveStore)?.close()
        field.set(null,null)
    }
    private fun snapshot(key:String="key", text:String="hello", captured:String="2026-10-09T10:00:00Z", app:String="test.app")=JSONObject().put("package",app).put("key",key).put("text",text).put("captured",captured)
    @Test fun eventPropertiesSelectAcrossTheArchiveWithoutOpeningAttachments() {
        fun sample(key: String) = snapshot(key,app="org.example.$key").put("category","msg").put("user",0)
            .put("isGroup",true).put("messages",org.json.JSONArray().put(JSONObject()
                .put("mime","IMAGE/JPEG; source=demo").put("dataUri","content://private/example")))
        val first = store.append(sample("a"),"POSTED")
        store.append(sample("b"),"POSTED")
        store.append(snapshot("c").put("user",4).put("category","call"),"POSTED")
        val item = requireNotNull(store.event(first))
        val fields = item.properties(context).toSet()
        assertEquals(4,fields.size)
        assertEquals(fields,store.repeated(fields))
        assertEquals(3,store.relatedEvents(item.eventLink(context),null).rows.size)
        fields.forEach {
            assertFalse(it.label.contains("content://"))
            val one = store.relatedEvents(it,null,1)
            assertEquals(1,one.rows.size)
            val two = store.relatedEvents(it,requireNotNull(one.next),1)
            assertEquals(first,two.rows.single().id)
            assertNull(two.next)
        }
        val removed = store.append(sample("a"),"REMOVED",2)
        store.append(sample("b"),"REMOVED",2)
        val reason = store.event(removed)!!.properties(context).single { it.field == ArchiveProperty.REASON }
        assertEquals(2,store.relatedEvents(reason,null).rows.size)
    }

    @Test fun appendOnlyRestartRemovalAndReconnection(){
        val first=store.append(snapshot(),"POSTED")
        store.append(snapshot(text="edited"),"POSTED");store.append(snapshot(),"REMOVED",7)
        assertEquals(listOf("REMOVED","UPDATED","POSTED"),store.query().map{it.kind})
        assertEquals("hello",store.event(first)!!.snapshot.getString("text"))
        try {store.writableDatabase.execSQL("UPDATE events SET kind='REMOVED'");fail()}catch(_:android.database.SQLException){}
        try {store.writableDatabase.execSQL("DELETE FROM events");fail()}catch(_:android.database.SQLException){}
        store.close();store=ArchiveStore(context)
        assertEquals(3,store.query().size)
        store.connected();store.append(snapshot(),"OBSERVED");store.append(snapshot(),"POSTED")
        assertEquals("UPDATED",store.query().first().kind)
        assertEquals(5,store.query().size)
    }
    @Test fun phraseLinksCountDistinctNotificationsAcrossAppsAndPreserveReposts() {
        val phrase = "Marta Rossi"
        fun sample(key: String) = snapshot(key, "Meet at Nordhavn").put("title", phrase)
        store.append(sample("one"),"POSTED")
        val edited = store.append(sample("one"),"POSTED")
        store.append(sample("one"),"OBSERVED")
        store.append(sample("one"),"REMOVED",7)
        assertTrue(ArchivePhraseLookup(store).visible(phrase).isEmpty())
        val second = store.append(snapshot("two","Call marta ROSSI in Nordhavn",app="other.chat"),"POSTED")
        val lookup = ArchivePhraseLookup(store)
        assertEquals(listOf(phrase), lookup.visible(phrase).map { it.words })
        assertEquals(listOf("Nordhavn"), lookup.visible("New message in Nordhavn").map { it.words })
        assertEquals(2, store.phraseEvents(phrase).size)
        val third = store.append(sample("one"),"POSTED")
        val results = store.phraseEvents(phrase)
        assertEquals(3, results.size)
        assertEquals(listOf(third,second), results.take(2))
        assertTrue(results.last() >= edited)
        assertTrue(store.phraseEvents("Marta Ros").isEmpty())
    }

    @Test fun phrasesNeverJoinFieldsOrLinkAccountNamesUrlsCodesAndCommonWords() {
        repeat(2) { i ->
            store.append(snapshot("a$i", "Rossi").put("title", "Marta"),"POSTED")
            store.append(snapshot("b$i", "https://example.test/Marta/Rossi @Nordhavn amber@example.invalid A123456"),"POSTED")
            store.append(snapshot("c$i","Good morning").put("messages", "[Marta Rossi]"),"POSTED")
        }
        assertTrue(store.phraseEvents("Marta Rossi").isEmpty())
        assertTrue(store.phraseEvents("Nordhavn").isEmpty())
        assertTrue(phraseCandidates("New message • Nuovo messaggio • besked @Nordhavn amber@example.invalid A123456").isEmpty())
        assertTrue(phraseCandidates("https://example.test/receipt order6789").isEmpty())
        assertTrue(store.phraseEvents("a* OR one").isEmpty())
    }

    @Test fun phraseResultsBeyondFirstPageAndOutsideCurrentDay() {
        repeat(104) { i ->
            val t=java.time.Instant.parse("2025-03-03T11:00:00Z").plusSeconds(i * 86400L)
            store.append(snapshot("daily$i", "Østerbro market", captured=t.toString()),"POSTED")
        }
        assertEquals(104, store.phraseEvents("Østerbro market").distinct().size)
        assertEquals(2, store.phraseEvents("Østerbro market", thresholdOnly=true).size)
        assertEquals(listOf("Østerbro market"), ArchivePhraseLookup(store).visible("Østerbro market!").map { it.words })
    }

    @Test fun repeatedNamesAreLongestFirstAndLinksNeverChangeTheArchiveOrPersistKeywords() {
        val first = store.append(snapshot("one","New message").put("bigText", "Meet Victoria Gonzales in Nordhavn"), "POSTED")
        val second = store.append(snapshot("two","Victoria  Gonzales and Nordhavn").put("package","other.app"), "POSTED")
        val snapshot = store.event(first)!!.snapshot.toString()
        val revision = store.backupRevision()
        val lookup = ArchivePhraseLookup(store)
        val fields = lookup.visible("Victoria Gonzales, Victoria Gonzales in Nordhavn!")
        assertEquals(listOf("Victoria Gonzales", "Victoria Gonzales", "Nordhavn"), fields.map { it.words })
        assertEquals(listOf(second, first), store.phraseEvents("victoria gonzales"))
        assertEquals(revision, store.backupRevision())
        assertEquals(snapshot, store.event(first)!!.snapshot.toString())
        assertTrue(phraseCandidates("Good morning • Buona giornata • hello_world • report_2026").isEmpty())
    }

    @Test fun longUnbrokenStringsAreSkippedAndCancelledLookupsStopBeforeTheNextBatch() {
        assertTrue(phraseCandidates("x".repeat(90_000)).isEmpty())
        var checks = 0
        repeat(40) { store.append(snapshot("z$it", "Nordhavn"), "POSTED") }
        try {
            store.phraseEvents("Nordhavn") {
                if (++checks > 1) throw kotlinx.coroutines.CancellationException()
            }
            fail("Expected cancellation between batches")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(2, checks)
        }
        assertEquals(40, store.phraseEvents("Nordhavn").size)
    }

    @Test fun ftsAppDateAndSafeQuery(){
        store.append(snapshot(text="hello world"),"POSTED")
        store.append(snapshot(key="b",text="other",app="second",captured="2026-10-08T10:00:00Z"),"POSTED")
        assertEquals(1,store.query("hello", "test.app", "2026-10-09T00:00:00Z","2026-10-10T00:00:00Z").size)
        assertEquals(0,store.query("hello","second").size)
        assertEquals(0,store.query("quote OR secret").size)
        assertTrue(store.query("\"'").isEmpty())
        assertEquals("2026-03-28T23:00:00Z" to "2026-03-29T22:00:00Z",archiveDateBounds("2026-03-29","2026-03-29",ZoneId.of("Europe/Copenhagen")))
    }
    @Test fun multiWordPrefixesMatchInBothArchiveAndSharedHistory(){
        store.append(snapshot(text="PH shared History QA 12345 Caffè Århus"),"POSTED")
        store.append(snapshot(key="other",text="PH unrelated QA 12345"),"POSTED")
        listOf("PH shared History QA 12345", "ph shar hist 123", "Caffè Årh 123").forEach { query ->
            assertEquals(query,1,store.query(query).size)
            assertEquals(query,1,store.historyEvents(query,null,null,null,null,10).size)
        }
        assertTrue(store.query("PH shared absent").isEmpty())
        assertTrue(store.historyEvents("PH shared absent",null,null,null,null,10).isEmpty())
    }
    @Test fun structuredAndMissingNotificationFields(){
        val sender=Person.Builder().setName("Same name").setKey("sender-id").build()
        val n=Notification.Builder(context,"channel").setStyle(Notification.MessagingStyle(Person.Builder().setName("Me").build()).addMessage("hello",1000,sender)).build()
        // The public SDK exposes only the deprecated priority constructor for this fixture.
        @Suppress("DEPRECATION")
        val sbn=StatusBarNotification("test.app","test.app",1,null,1,1,0,n,android.os.Process.myUserHandle(),2000)
        val s=NotificationSnapshot.capture(sbn,3000,"thread")
        assertEquals("sender-id",s.getJSONArray("messages").getJSONObject(0).getJSONObject("sender").getString("key"))
        assertEquals("1970-01-01T00:00:01Z",s.getJSONArray("messages").getJSONObject(0).getString("timestamp"))
        assertEquals("thread",s.getString("conversation"))
        @Suppress("DEPRECATION")
        val emptyNotification=StatusBarNotification("test.app","test.app",2,null,1,1,0,Notification(),android.os.Process.myUserHandle(),2000)
        assertEquals(0,NotificationSnapshot.capture(emptyNotification).getJSONArray("messages").length())
    }
    @Test fun pagingUsesCapturedTimeWithNonMonotonicClock(){
        repeat(105){i->store.append(snapshot(key="$i", captured=if(i==104)"2026-10-08T10:00:00Z" else "2026-10-09T10:00:00Z"),"POSTED")}
        val first=store.query();val rest=store.query(before=first.last().id)
        assertEquals(100,first.size);assertEquals(5,rest.size);assertEquals(105,(first+rest).map{it.id}.distinct().size)
    }
    @Test fun pageOnlyOffersAContinuationWhenAnOlderMatchExists() {
        repeat(100) { i -> store.append(snapshot(key = "page-$i"), "POSTED") }
        assertNull(store.queryPage("", "", "", "").next)

        val older = store.append(snapshot(key = "older", captured = "2026-10-08T10:00:00Z"), "POSTED")
        val first = store.queryPage("  ", "", "", "")
        assertEquals(100, first.rows.size)
        assertEquals(first.rows.last().id, first.next)
        val last = store.queryPage("", "", "", "", first.next)
        assertEquals(listOf(older), last.rows.map { it.id })
        assertNull(last.next)
        val filtered = store.queryPage("! …", "", "", "", first.next)
        assertTrue(filtered.rows.isEmpty())
        assertNull(filtered.next)
    }

    @Test fun rawArchiveRefreshKeepsTheOpenedPageDepth() = kotlinx.coroutines.runBlocking {
        val ids = (1..105).map { store.append(snapshot(key = "page-$it"), "POSTED") }
        val state = ArchivePageState<ArchiveEvent, Long>()
        fun page(before: Long?) = store.queryPage("", "", "", "", before)
        state.refresh(ArchiveStore.changes.value, ArchiveEvent::id, ::page)
        state.requestMore()
        state.refresh(ArchiveStore.changes.value, ArchiveEvent::id, ::page)
        assertEquals(ids.asReversed(), state.rows.map { it.id })

        val latest = store.append(snapshot(key = "latest"), "POSTED")
        state.refresh(ArchiveStore.changes.value, ArchiveEvent::id, ::page)
        assertEquals(listOf(latest) + ids.asReversed(), state.rows.map { it.id })
        assertFalse(state.hasMore)
    }
    @Test fun sharedHistoryReadsOriginalFactsWithStableCrossSourcePagingAndDateSearchFilters(){
        val at=java.time.Instant.parse("2026-10-09T10:00:00Z").toEpochMilli()
        repeat(105){i->store.append(snapshot(key="$i",captured=if(i==104)"2026-10-08T10:00:00Z" else "2026-10-09T10:00:00Z"),"POSTED")}
        val first=store.historyEvents("",null,null,null,null,50)
        val second=store.historyEvents("",null,null,at,"notifications:"+first.last().id.toString().padStart(20,'0'),50)
        val third=store.historyEvents("",null,null,at,"notifications:"+second.last().id.toString().padStart(20,'0'),50)
        assertEquals(105,(first+second+third).map{it.id}.distinct().size)
        assertEquals(1,store.historyEvents("",null,null,at,"git:boundary",101).size)
        assertEquals(101,store.historyEvents("",null,null,at,"semantic:boundary",101).size)
        val bounded=store.historyEvents("hello",at,at,null,null,101)
        assertEquals(101,bounded.size)
        assertTrue(bounded.all { java.time.Instant.parse(it.snapshot.getString("captured")).toEpochMilli()==at })
        assertTrue(store.historyEvents("missing",null,null,null,null,10).isEmpty())
        assertTrue(store.historyEvents("\"'",null,null,null,null,10).isEmpty())
        val rows=com.gernalix.personalhub.notifications.api.NotificationsHistory.query(context,"hello",at,at,null,null,10)
        assertEquals(10,rows.size)
        assertEquals("POSTED",rows.first().kind)
        assertEquals("hello",rows.first().body)
        assertEquals(at,rows.first().occurredAt)
        assertEquals("notifications:"+rows.first().eventId.toString().padStart(20,'0'),rows.first().key)
        assertEquals(105,store.readableDatabase.rawQuery("SELECT count(*) FROM events",null).use{it.moveToFirst();it.getInt(0)})
    }
    @Test fun backupRevisionCapturesEventsAndMappingsAndSnapshotIsComplete() {
        val baseline = store.backupRevision()
        store.append(snapshot(), "POSTED")
        val afterEvent = store.backupRevision()
        assertTrue(afterEvent > baseline)
        store.writableDatabase.execSQL(
            "INSERT INTO people_mappings(profile,person,target_kind,target) VALUES(?,?,?,?)",
            arrayOf("personal", "person-1", "identity", "identity-1"),
        )
        assertTrue(store.backupRevision() > afterEvent)
        val exported = context.cacheDir.resolve("notifications-revision-test.sqlite")
        exported.delete()
        try {
            assertEquals(store.backupRevision(), store.backupSnapshot(exported))
            android.database.sqlite.SQLiteDatabase.openDatabase(
                exported.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { copy ->
                copy.rawQuery("SELECT COUNT(*) FROM events", null).use {
                    assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
                }
                copy.rawQuery("SELECT COUNT(*) FROM people_mappings", null).use {
                    assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
                }
            }
        } finally { exported.delete() }
    }

    @Test fun existingV2ArchiveAddsBackupTrackingWithoutSchemaUpgrade() {
        store.append(snapshot(), "POSTED")
        store.close()
        val file = context.noBackupFilesDir.resolve("notifications.sqlite")
        android.database.sqlite.SQLiteDatabase.openDatabase(
            file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        ).use { db ->
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'backup_dirty_%'", null).use { c ->
                val triggers = buildList { while (c.moveToNext()) add(c.getString(0)) }
                triggers.forEach { db.execSQL("DROP TRIGGER `$it`") }
            }
            db.execSQL("DROP TABLE export_revision")
            db.execSQL("PRAGMA user_version=2")
        }
        store = ArchiveStore(context)
        assertEquals(1, store.query().size)
        assertEquals(0L, store.backupRevision())
        store.append(snapshot(key = "after-upgrade"), "POSTED")
        assertTrue(store.backupRevision() > 0)
    }

    @Test fun restoreRecoversEveryArchiveTableAndPreservesTheReplacedArchive() {
        val conversations = ConversationsStore(store)
        val message = JSONObject().put("text", "original message")
            .put("timestamp", "2026-10-09T10:00:00Z")
            .put("sender", JSONObject().put("name", "Alex").put("key", "sender"))
        val original = snapshot(text = "original message").put("title", "Alex")
            .put("user", 0).put("shortcut", "thread").put("messaging", true)
            .put("posted", "2026-10-09T10:00:00Z")
            .put("messages", org.json.JSONArray().put(message))
        val event = store.append(original, "POSTED")
        store.normalizePending()
        val conversation = conversations.conversations().single()
        conversations.map("personal", "person-1", "conversation", conversation.id, true)

        val exported = context.cacheDir.resolve("notifications-restore-test.sqlite")
        assertEquals("original message", conversations.messages().single().text)
        val before = store.backupSnapshot(exported)
        store.append(snapshot(key = "later", text = "newer message"), "POSTED")
        val latest = store.backupRevision()
        assertTrue(latest > before)
        val rawRevision = ArchiveStore.changes.value
        val conversationRevision = ArchiveStore.conversationChanges.value
        try {
            assertTrue(runCatching { store.restoreSnapshot("bad SQLite".byteInputStream()) }.isFailure)
            assertEquals(2, store.query().size)
            assertEquals(rawRevision, ArchiveStore.changes.value)
            assertEquals(conversationRevision, ArchiveStore.conversationChanges.value)
            exported.inputStream().use(store::restoreSnapshot)
            assertEquals(rawRevision + 1, ArchiveStore.changes.value)
            assertEquals(conversationRevision + 1, ArchiveStore.conversationChanges.value)
            assertTrue(store.backupRevision() > latest)
            assertEquals(listOf(event), store.query("original message").map { it.id })
            assertEquals(listOf("person-1"), conversations.linked("personal", "conversation", conversation.id))

            val recovery = context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore")
            android.database.sqlite.SQLiteDatabase.openDatabase(
                recovery.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            ).use { db ->
                db.rawQuery("SELECT count(*) FROM events", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(2, it.getInt(0))
                }
            }
            android.database.sqlite.SQLiteDatabase.openDatabase(
                exported.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            ).use { db ->
                val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name!='export_revision'", null)
                    .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
                fun rows(database: android.database.sqlite.SQLiteDatabase, table: String) =
                    database.rawQuery("SELECT * FROM \"$table\"", null).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) add(List(cursor.columnCount) { column ->
                                if (cursor.getType(column) == android.database.Cursor.FIELD_TYPE_BLOB)
                                    cursor.getBlob(column).toList() else cursor.getString(column)
                            })
                        }.groupingBy { it }.eachCount()
                    }
                store.read { live ->
                    tables.forEach { table -> assertEquals(table, rows(db, table), rows(live, table)) }
                }
            }
        } finally {
            exported.delete()
            context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore").delete()
        }
    }

    @Test fun coherentLocalExport(){
        store.append(snapshot(),"POSTED")
        val out=java.io.ByteArrayOutputStream();store.export(out)
        assertEquals("SQLite format 3",out.toByteArray().take(15).map{it.toInt().toChar()}.joinToString(""))
        assertFalse(context.noBackupFilesDir.resolve("notifications.sqlite.export").exists())
    }
}
