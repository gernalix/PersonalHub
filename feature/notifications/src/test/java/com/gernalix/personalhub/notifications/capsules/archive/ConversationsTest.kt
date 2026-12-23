package com.gernalix.personalhub.notifications.capsules.archive
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
class ConversationsTest {
    private val context:Context=ApplicationProvider.getApplicationContext()
    private lateinit var archive:ArchiveStore
    private lateinit var store:ConversationsStore
    @Before fun setup(){context.noBackupFilesDir.resolve("notifications.sqlite").delete();archive=ArchiveStore(context);store=ConversationsStore(archive)}
    @After fun finish(){archive.close()}
    private fun sender(name:String="Alex",key:String?="sender")=JSONObject().put("name",name).put("key",key)
    private fun message(text:String="hello",time:String?="2026-10-09T10:00:00Z",sender:JSONObject?=sender())=JSONObject().put("text",text).put("timestamp",time).put("sender",sender)
    private fun snapshot(vararg messages:JSONObject,app:String="app.a",thread:String?="thread",key:String="key",group:Boolean=false)=JSONObject()
        .put("package",app).put("key",key).put("user",0).put("captured","2026-10-09T11:00:00Z")
        .put("posted","2026-10-09T11:00:00Z").put("title","Alex").put("shortcut",thread)
        .put("messaging",true).put("isGroup",group).put("messages",JSONArray(messages.toList()))
    private fun append(s:JSONObject,kind:String="POSTED"):Long {val id=archive.append(s,kind);archive.normalizePending();return id}
    @Test fun classificationSelectsMessagesAcrossChannelsWithoutConfusingIdentities() {
        append(snapshot(message("alpha"), key="a",thread="one",group=true))
        append(snapshot(message("beta"), key="b",thread="two",group=true,app="app.b"))
        append(snapshot(message("single"),key="c",thread="three"))
        val group = store.conversations().first { it.group }.properties(context).first()
        val single = store.conversations().first { !it.group }.properties(context).first()
        val reliability = store.messages().first().properties(context).first { it.field == ArchiveProperty.RELIABILITY }
        val confidence = store.messages().first().properties(context).first { it.field == ArchiveProperty.CONFIDENCE }
        assertEquals(setOf(group,reliability,confidence),archive.repeated(setOf(group,single,reliability,confidence)))
        assertEquals(setOf("alpha","beta"),store.relatedPage(group,null).rows.map { it.text }.toSet())
        assertEquals(3,store.relatedPage(confidence,null).rows.size)
    }

    @Test fun relatedFieldsKeepIdentityAcrossPagesAndRespectProfiles() {
        val notes = (1..104).map { message("row $it") }.toTypedArray()
        append(snapshot(*notes, group = true))
        append(snapshot(message("same label", sender = sender("Alex", "other"))))
        append(snapshot(message("another app"), app = "app.b"))
        val row = store.messages().first { it.text.startsWith("row ") }
        val link = ArchiveLink(row.sender, sender = row.identity)
        val thread = ArchiveLink(row.title, thread = row.conversation)
        val single = ArchiveLink("Alex", sender = store.messages().first { it.text == "same label" }.identity)
        assertEquals(setOf(link, thread), archive.repeated(setOf(link, thread, single)))
        val first = store.relatedPage(link, null)
        val second = store.relatedPage(link, first.next)
        assertEquals(104, (first.rows + second.rows).map { it.id }.distinct().size)
        assertNull(second.next)
        store.map("one","person","identity",row.identity,true)
        store.map("one","person","conversation",row.conversation,true)
        store.map("one","person","conversation",store.conversations().first { it.app=="app.b" }.id,true)
        val person = com.gernalix.personalhub.contracts.database.HubEntityRef("people","person","person")
        fun count(profile: String): Int {
            val builder = com.gernalix.personalhub.core.hubcontext.HubValueBuilder()
            archive.linkedMessages(profile, setOf(person), builder)
            return builder.build().matches(com.gernalix.personalhub.core.hubcontext.HubValueKey.Entity(person)).size
        }
        assertEquals(106, count("one"))
        assertEquals(0, count("two"))
    }

    @Test fun namedChannelsUseTheOriginalPackageUserAndChannelId() {
        fun channel(key: String, app: String = "app.a", user: Int = 0) = snapshot(message(key),app = app)
            .put("channel", key).put("channelName","Messages").put("user",user)
        val first = append(channel("x_01"))
        val link = requireNotNull(archive.event(first)?.channelLink())
        append(channel("x_02"))
        append(channel("x_01", user=4))
        append(channel("x_01", app="app.b"))
        assertTrue(archive.repeated(setOf(link)).isEmpty())
        append(channel("x_01"))
        assertEquals(2,archive.relatedEvents(link,null).rows.size)
        assertTrue(link in archive.repeated(setOf(link)))
        assertNull(archive.event(append(snapshot(message()).put("channel","technical_123")))?.channelLink())
    }

    @Test fun cumulativeDuplicatesAndDistinctIdenticalTexts(){
        val a=message();val b=message(time="2026-10-09T10:01:00Z")
        append(snapshot(a));append(snapshot(a,b));append(snapshot(a,b))
        assertEquals(2,store.messages().size)
        assertEquals(3,store.sources(store.messages().last().id).size)
        // Two identical tuples in the SAME snapshot have observable multiplicity.
        append(snapshot(a,a,b));assertEquals(3,store.messages().size)
        append(snapshot(a,a,b));assertEquals(3,store.messages().size)
        assertEquals(5,archive.query().size)
    }
    @Test fun groupsHomonymsAndCrossAppRemainSeparate(){
        append(snapshot(message(sender=sender("Alex","one")),message(sender=sender("Alex","two")),group=true))
        append(snapshot(message(sender=sender("Alex","one")),app="app.b"))
        append(snapshot(message(sender=sender("Alex",null)),message(time="2026-10-09T10:01:00Z",sender=sender("Alex",null)),thread="other"))
        assertEquals(3,store.conversations().size)
        assertEquals(5,store.messages().map { it.identity }.distinct().size)
        assertEquals(1,store.conversations().count { it.group })
    }
    @Test fun revisionsPartialAndOutOfOrder(){
        append(snapshot(message("truncated…")))
        append(snapshot(message("complete"),message("older","2026-10-08T10:00:00Z")))
        val rows=store.messages();assertEquals(3,rows.size)
        assertEquals("older",rows.last().text)
        assertTrue(rows.first {it.text=="truncated…"}.partial)
        assertNotNull(rows.first {it.text=="complete"}.revisionOf)
        assertEquals("truncated…",archive.query().last().snapshot.getJSONArray("messages").getJSONObject(0).getString("text"))
    }
    @Test fun reversiblePeopleMappingsAcrossAppsAndProfiles(){
        append(snapshot(message()));append(snapshot(message(),app="app.b"))
        val conversations=store.conversations()
        conversations.forEach { store.map("personal","person-one","conversation",it.id,true) }
        assertEquals(2,store.messages(person="person-one",profile="personal").size)
        assertEquals(0,store.messages(person="person-one",profile="work").size)
        val identity=store.messages().first().identity
        store.map("personal","person-two","identity",identity,true)
        assertEquals(1,store.messages(person="person-two",profile="personal").size)
        store.map("personal","person-one","conversation",conversations.first().id,false)
        assertEquals(1,store.messages(person="person-one",profile="personal").size)
        store.map("personal","person-two","identity",identity,false)
        assertEquals(0,store.messages(person="person-two",profile="personal").size)
        assertEquals(2,store.messages().size);assertEquals(2,store.conversations().size)
    }
    @Test fun idempotentAfterRestartAndBoundedBacklog(){
        repeat(105){archive.append(snapshot(message(time="2026-10-09T10:00:00Z")),"POSTED")}
        assertEquals(100,archive.normalizePending());assertEquals(5,archive.normalizePending());assertEquals(0,archive.normalizePending())
        val rows=store.messages();val sourceCount=store.sources(rows.single().id).size
        assertEquals(100,sourceCount) // provenance UI query is bounded; all 105 remain in the source table
        assertEquals(105,archive.readableDatabase.rawQuery("SELECT COUNT(*) FROM message_sources",null).use { it.moveToFirst();it.getInt(0) })
        archive.close();archive=ArchiveStore(context);store=ConversationsStore(archive)
        assertEquals(0,archive.normalizePending());assertEquals(rows,store.messages());assertEquals(sourceCount,store.sources(rows.single().id).size)
    }
    @Test fun normalizationPublishesOnlyVisibleConversationAndMappingChanges() = runBlocking {
        val initial = ArchiveStore.conversationChanges.value
        repeat(102) { index ->
            archive.append(snapshot(key = "summary-$index").put("summary", true), "POSTED")
        }
        val incoming = snapshot(message("Fixture message"))
        archive.append(incoming, "POSTED")
        assertEquals(initial, ArchiveStore.conversationChanges.value)

        archive.drainPendingNormalization()
        val afterMessage = ArchiveStore.conversationChanges.value
        assertEquals(initial + 1, afterMessage)
        val row = store.messages().single()
        assertEquals("Fixture message", row.text)
        assertEquals(0, archive.normalizePending())

        val rawBeforeDuplicate = ArchiveStore.changes.value
        archive.recordCapture(incoming, "POSTED", null, emptyList())
        assertEquals(rawBeforeDuplicate + 1, ArchiveStore.changes.value)
        assertEquals(2, store.sources(row.id).size)
        assertEquals(afterMessage, ArchiveStore.conversationChanges.value)
        archive.recordCapture(snapshot(key = "summary-live").put("summary", true), "POSTED", null, emptyList())
        assertEquals(afterMessage, ArchiveStore.conversationChanges.value)

        val rawBeforeMapping = ArchiveStore.changes.value
        store.map("personal", "person-1", "conversation", row.conversation, true)
        store.map("personal", "person-1", "conversation", row.conversation, true)
        assertEquals(listOf(row), store.messages(person = "person-1", profile = "personal"))
        assertEquals(afterMessage + 1, ArchiveStore.conversationChanges.value)
        store.map("personal", "person-1", "conversation", row.conversation, false)
        assertTrue(store.messages(person = "person-1", profile = "personal").isEmpty())
        assertEquals(afterMessage + 2, ArchiveStore.conversationChanges.value)
        assertEquals(rawBeforeMapping, ArchiveStore.changes.value)

        archive.recordCapture(snapshot(message("New fixture message")), "POSTED", null, emptyList())
        assertTrue(store.messages().any { it.text == "New fixture message" })
        assertEquals(afterMessage + 3, ArchiveStore.conversationChanges.value)
    }

    @Test fun failedNormalizationBatchDoesNotPublishAndCanBeRetried() {
        archive.append(snapshot(message("First fixture")), "POSTED")
        archive.append(snapshot(message("Second fixture"), key = "second"), "POSTED")
        val before = ArchiveStore.conversationChanges.value
        archive.writableDatabase.execSQL(
            """
            CREATE TEMP TRIGGER fail_normalization_cursor BEFORE UPDATE ON normalization_state
            BEGIN SELECT RAISE(ABORT, 'Fixture normalization failed'); END
            """.trimIndent(),
        )
        assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) { archive.normalizePending() }
        assertEquals(2, archive.query().size)
        assertTrue(store.conversations().isEmpty())
        assertTrue(store.messages().isEmpty())
        assertEquals(before, ArchiveStore.conversationChanges.value)

        archive.writableDatabase.execSQL("DROP TRIGGER fail_normalization_cursor")
        assertEquals(2, archive.normalizePending())
        assertEquals(setOf("First fixture", "Second fixture"), store.messages().map { it.text }.toSet())
        assertEquals(before + 1, ArchiveStore.conversationChanges.value)
    }
    @Test fun outgoingSummaryMissingAndRemovedNeverInventMessages(){
        val self=sender("Me","self")
        append(snapshot(message(sender=null),message(sender=self)).put("self",self))
        append(snapshot(message()).put("summary",true))
        assertEquals(0,store.messages().size)
        append(snapshot(message()),"REMOVED");assertEquals(0,store.messages().size)
        append(snapshot(message()));append(snapshot(message()),"REMOVED")
        assertEquals(1,store.messages().size)
    }
    @Test fun missingTimesAndWeakThreadsAreExplicitlyUncertain(){
        val s=snapshot(message(time=null,sender=sender("Alex",null)),thread=null)
        append(s);append(s)
        assertEquals(1,store.messages().size);assertEquals("LOW",store.messages().single().confidence)
        assertTrue(store.conversations().single().uncertain)
        append(s,"REMOVED");append(s)
        assertEquals(2,store.conversations().size);assertEquals(2,store.messages().size)
    }
    @Test fun gapObservationSplitsWeakKeysButRetainsProvenThread(){
        val weak=snapshot(message(),thread=null);append(weak);append(weak,"OBSERVED")
        assertEquals(2,store.conversations().size)
        val strong=snapshot(message(),thread="stable",key="strong");append(strong);append(strong,"OBSERVED")
        assertEquals(3,store.conversations().size);assertEquals(3,store.messages().size)
    }
    @Test fun historicOverlapAndSlidingWindow(){
        val a=message("a");val b=message("b","2026-10-09T10:01:00Z");val c=message("c","2026-10-09T10:02:00Z")
        append(snapshot(a,b));append(snapshot(b,c).put("historicMessages",JSONArray().put(a).put(b)))
        assertEquals(3,store.messages().size)
        assertEquals(3,store.sources(store.messages().first{it.text=="b"}.id).size)
    }
    @Test fun searchAppPersonAndDateFilters(){
        append(snapshot(message("one")));append(snapshot(message("two"),app="app.b"))
        val row=store.messages().first{it.text=="one"};store.map("personal","p","identity",row.identity,true)
        assertEquals(1,store.messages(person="p",profile="personal",search="one",app="app.a",from="2026-10-09T00:00:00Z",until="2026-10-10T00:00:00Z").size)
        assertEquals(0,store.messages(person="p",profile="personal",app="app.b").size)
        assertEquals(0,store.messages(until="2026-10-09T00:00:00Z").size)
    }
    @Test fun conversationSearchMatchesAllTypedPrefixesWithinTheAppFilter() {
        append(snapshot(message("Hello world")))
        append(snapshot(message("Hello there"), thread = "second"))
        append(snapshot(message("Hello worldwide"), app = "app.b"))
        assertEquals(listOf("Hello world"), store.messages(search = "hel wor", app = "app.a").map { it.text })
        assertTrue(store.messages(search = "\"' ...", app = "app.a").isEmpty())
    }
    @Test fun fallbackOnlyForBoundedMessageNotificationsWithThread(){
        val s=snapshot(thread=null).put("messaging",false).put("category","msg").put("text","fallback")
        append(s);assertEquals(0,store.messages().size)
        append(s.put("shortcut","known"));assertEquals("LOW",store.messages().single().confidence)
        assertEquals("",store.messages().single().sender)
    }
    @Test fun paginatedMessagesAndThreadsKeepEveryRowInTimeOrder(){
        fun addRows(indices: IntRange) = indices.forEach { i ->
            append(snapshot(message("item $i", "2026-10-09T10:00:00Z"), thread = "thread-$i", key = "key-$i"))
        }
        fun messagePage(before: MessageRow? = null) = store.messagePage("", "", "", "", "", "", "", before)
        addRows(0 until 100)
        assertNull(messagePage().next)
        assertNull(store.conversationPage(null, "").next)
        addRows(100 until 105)

        val first = messagePage()
        val second = messagePage(checkNotNull(first.next))
        assertEquals(100, first.rows.size)
        assertEquals(5, second.rows.size)
        assertEquals(105, (first.rows + second.rows).map { it.id }.distinct().size)
        assertNull(second.next)
        val filtered = store.messagePage("", "", "", "", "…?!", "", "", first.next)
        assertTrue(filtered.rows.isEmpty())
        assertNull(filtered.next)

        val threads = store.conversationPage(null, "")
        val next = store.conversationPage(checkNotNull(threads.next), "")
        assertEquals(100, threads.rows.size)
        assertEquals(5, next.rows.size)
        assertEquals(105, (threads.rows + next.rows).map { it.id }.distinct().size)
        assertNull(next.next)
        assertEquals(threads.rows.first(), store.conversation(threads.rows.first().id))
    }
    @Test fun migrationFromPhaseOnePreservesRawAndSearch(){
        archive.close();val file=context.noBackupFilesDir.resolve("notifications.sqlite");file.delete()
        // Frozen v1 schema fixture: migration must add only the normalized projection.
        val old=object:SQLiteOpenHelper(context,file.path,null,1){
            override fun onCreate(db:SQLiteDatabase){
                db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,package TEXT NOT NULL,nkey TEXT NOT NULL,captured TEXT NOT NULL,payload TEXT NOT NULL,reason INTEGER)")
                db.execSQL("CREATE TABLE active(nkey TEXT PRIMARY KEY)")
                db.execSQL("CREATE VIRTUAL TABLE event_search USING fts4(content)")
                db.execSQL("CREATE TRIGGER immutable_update BEFORE UPDATE ON events BEGIN SELECT RAISE(ABORT,'immutable event'); END")
                db.execSQL("CREATE TRIGGER immutable_delete BEFORE DELETE ON events BEGIN SELECT RAISE(ABORT,'immutable event'); END")
            }
            override fun onUpgrade(db:SQLiteDatabase,o:Int,n:Int){error("not expected")}
        }
        val raw=snapshot(message()).toString()
        old.writableDatabase.execSQL("INSERT INTO events VALUES(1,'POSTED','app.a','key','2026-10-09T11:00:00Z',?,NULL)",arrayOf(raw))
        old.writableDatabase.execSQL("INSERT INTO event_search(docid,content) VALUES(1,'hello')");old.close()
        archive=ArchiveStore(context);store=ConversationsStore(archive)
        assertEquals(1,archive.normalizePending());assertEquals(raw,archive.event(1)!!.snapshot.toString())
        assertEquals(1,archive.query("hello").size);assertEquals(1,store.messages().size)
        assertEquals(2,archive.readableDatabase.version)
    }
}
