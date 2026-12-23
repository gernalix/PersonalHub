package com.gernalix.personalhub.core.database

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.history.HistoryAttribute
import androidx.test.core.app.ApplicationProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HistoryQueryCapsuleTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun historyScalarValuesPreserveSideTypeScopeAndGroupsAcrossPages() = withDatabase { db ->
        fun update(tx: String, kind: String, prev: Any, next: Any, time: Long, actor: String="user") {
            MutationEventStore.append(db, MutationEventDraft(transactionId=tx,module="people",
                eventType="people.contact.updated",entityType=kind,entityId=tx,actorType=actor,occurredAt=time,
                beforeJson=org.json.JSONObject().put("company",prev).toString(),
                afterJson=org.json.JSONObject().put("company",next).toString()))
        }
        repeat(54) { i ->
            update("person-$i","person","Old","Studio",100L+i)
            update("person-$i","person","Other","Studio",200L+i)
        }
        update("reverse","person","Studio","Old",400L,"automation")
        update("other","address","Old","Studio",500L)
        update("bool","person",false,true,600L)
        update("num","person",0,1,700L)
        fun criterion(property: HistoryAttribute.Kind, value: String, type: String = "text") =
            HistoryQueryCapsule.Filter(modules=setOf("people"),
                attribute=HistoryAttribute(property,value,"semantic","person","company",type))
        val filter = criterion(HistoryAttribute.Kind.AFTER,"Studio")
        val page = HistoryQueryCapsule.page(db,filter)
        val next = HistoryQueryCapsule.page(db,filter,requireNotNull(page.next))
        assertEquals(50,page.groups.size)
        assertEquals(4,next.groups.size)
        assertEquals(54,(page.groups + next.groups).map { it.key }.toSet().size)
        assertEquals("reverse",HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.BEFORE,"Studio")).groups.single().groupId)
        assertEquals("reverse",HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.ACTOR,"automation")).groups.single().groupId)
        assertEquals("bool",HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.AFTER,"1","true")).groups.single().groupId)
        assertEquals("num",HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.AFTER,"1","integer")).groups.single().groupId)
        assertEquals(57,HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.FIELD,"company"),limit=100).groups.size)
        assertTrue(HistoryQueryCapsule.page(db,filter.copy(attribute=filter.attribute!!.copy(column="not.a.field"))).groups.isEmpty())
        assertTrue(HistoryQueryCapsule.page(db,criterion(HistoryAttribute.Kind.AFTER,"Stu")).groups.isEmpty())
    }

    @Test fun typedOperationIsAppliedBeforeTheCursorAndCountsGroupsOnce() = withDatabase { db ->
        repeat(64) { ix ->
            event(db, "people", "person-$ix", ix.toLong(), "older")
            event(db, "people", "person-$ix", 100 + ix.toLong(), "newer")
        }
        repeat(63) { event(db, "timer", "other-$it", 1000L + it, "recent") }
        val filter = HistoryQueryCapsule.Filter(operation = HistoryQueryCapsule.Operation("semantic", "people.record.created"))
        val page = HistoryQueryCapsule.page(db, filter)
        val rest = HistoryQueryCapsule.page(db, filter, requireNotNull(page.next))
        assertEquals(50, page.groups.size)
        assertEquals(14, rest.groups.size)
        assertEquals(64, (page.groups + rest.groups).map { it.groupId }.toSet().size)
        assertTrue(HistoryQueryCapsule.page(db, filter.copy(operation = HistoryQueryCapsule.Operation("activity", "people.record.created"))).groups.isEmpty())
        assertTrue(HistoryQueryCapsule.page(db, filter.copy(operation = HistoryQueryCapsule.Operation("notifications", "POSTED"))).groups.isEmpty())
    }

    @Test fun recordIdentityLookupCanSeekTheCanonicalIndexInsteadOfScanningTimeOrder() = withDatabase { db ->
        val plan = mutableListOf<String>()
        val traced = object : SupportSQLiteDatabase by db {
            override fun query(sql: String, bindArgs: Array<out Any?>): android.database.Cursor {
                if (sql.startsWith("WITH records")) db.query("EXPLAIN QUERY PLAN $sql", bindArgs).use { c -> while(c.moveToNext()) plan += c.getString(3) }
                return db.query(sql, bindArgs)
            }
        }
        HistoryQueryCapsule.records(traced, HistoryQueryCapsule.Filter(entityKind = "substances/intake", entityId = "old-id"))
        assertTrue(plan.any { "index_intake_events_canonical_id" in it && "canonical_id=?" in it })
        assertFalse(plan.any { "index_hub_history_records_intake_events" in it })
    }

    @Test fun recordPagesKeepAllEqualTimeRowsAcrossDifferentSourcesExactlyOnce() = withDatabase { db ->
        db.execSQL("INSERT INTO substances(id,name,canonical_name,type,stock_current,stock_unit,dose_per_intake,dose_unit,daily_frequency,start_epoch_day,end_epoch_day,forever,archived,prn,dose_times_csv,days_mask) VALUES(1,'Tie fixture','tie fixture','farmaco',1,'mg',1,'mg',1,1,NULL,1,0,0,'',127)")
        db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<53) INSERT INTO intake_events(id,substance_id,timestamp_ms,timestamp_utc,dose,dose_unit,quantity,applied_stock_delta,canonical_id) SELECT i,1,1000,1000,1,'mg',1,0,'tie-intake-'||printf('%03d',i) FROM n")
        db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<53) INSERT INTO sessions(id,title,start_ms,end_ms,expected_end_ms,created_at_ms,updated_at_ms,deleted_at_ms,canonical_id) SELECT i,'Tie timer',1000,2000,NULL,1,1,NULL,'tie-session-'||printf('%03d',i) FROM n")
        val found = mutableListOf<String>()
        var cursor: HistoryQueryCapsule.Cursor? = null
        do {
            val page = HistoryQueryCapsule.records(db, HistoryQueryCapsule.Filter(fromMs = 1000,toMs = 1000), cursor)
            assertTrue(page.groups.size <= 50)
            found += page.groups.map { it.key }; cursor = page.next
        } while (cursor != null)
        val expected = (1..53).flatMap { listOf("tie-intake-%03d".format(it), "tie-session-%03d".format(it)) }.sortedDescending()
        assertEquals(expected, found)
    }

    @Test fun recordsPruneOtherModulesBeforeCanonicalLookupsAndUseTheOrderedOwnerIndex() = withDatabase { db ->
        var query = ""
        val plan = mutableListOf<String>()
        val traced = object : SupportSQLiteDatabase by db {
            override fun query(sql: String, bindArgs: Array<out Any?>): android.database.Cursor {
                if (sql.startsWith("WITH records")) {
                    query = sql
                    db.query("EXPLAIN QUERY PLAN $sql", bindArgs).use { c -> while(c.moveToNext()) plan += c.getString(3) }
                }
                return db.query(sql, bindArgs)
            }
        }
        HistoryQueryCapsule.records(traced, HistoryQueryCapsule.Filter(modules = setOf("people")))
        assertTrue(plan.any { "index_hub_history_records_contacts" in it })
        assertFalse(plan.any { it == "SCAN e" })
        assertFalse(query.contains("intake_events")); assertFalse(query.contains("finance_transactions"))
    }

    @Test fun prescriptionDayBoundsAndCursorKeepMillisecondSemanticsAcrossEpochZero() = withDatabase { db ->
        db.execSQL("INSERT INTO substances(id,name,canonical_name,type,stock_current,stock_unit,dose_per_intake,dose_unit,daily_frequency,start_epoch_day,end_epoch_day,forever,archived,prn,dose_times_csv,days_mask) VALUES(1,'Day fixture','day fixture','farmaco',1,'mg',1,'mg',1,-1,NULL,1,0,0,'',127)")
        listOf(-1L,0L,1L).forEach { day ->
            db.execSQL("INSERT INTO prescriptions(substance_id,prescription_epoch_day,quantity_prescribed,refill_every_months,alert_refill,package_dose_count,remaining_doses,dose_mg) VALUES(1,?,30,1,0,30,17,2)", arrayOf(day))
        }
        val filter = HistoryQueryCapsule.Filter(entityKind = "substances/prescription")
        fun times(f: HistoryQueryCapsule.Filter, before: HistoryQueryCapsule.Cursor? = null) = HistoryQueryCapsule.records(db,f,before).groups.map { it.occurredAt }
        assertEquals(listOf(0L), times(filter.copy(fromMs = -1,toMs = 0)))
        assertEquals(listOf(-86_400_000L), times(filter.copy(toMs = -1)))
        assertEquals(listOf(86_400_000L), times(filter.copy(fromMs = 1)))
        assertEquals(listOf(0L,-86_400_000L), times(filter, HistoryQueryCapsule.Cursor(1,"")))
        assertEquals(listOf(-86_400_000L), times(filter, HistoryQueryCapsule.Cursor(0,"")))
        assertEquals(listOf(0L,-86_400_000L), times(filter, HistoryQueryCapsule.Cursor(0,"\uffff")))
    }

    @Test fun eventPermalinkSelectsItsWholeTransactionEvenWhenTheTargetIsNotTheNewestMember() = withDatabase { db ->
        event(db, "people", "linked", 1, "First")
        val id = MutationEventStore.byTransaction(db, "linked").single().eventId
        event(db, "people", "linked", 2, "Second")
        event(db, "substances", "unrelated", 3, "Other")
        val page = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(eventId = id))
        assertEquals(listOf("linked"), page.groups.map { it.groupId })
        assertEquals("people", page.groups.single().module)
    }

    @Test fun firstPageUsesTimeAndTransactionIndexesWithoutArchiveAggregation() = withDatabase { db ->
        val plan = mutableListOf<String>()
        val traced = object : SupportSQLiteDatabase by db {
            override fun query(query: String, bindArgs: Array<out Any?>): android.database.Cursor {
                if (query.startsWith("WITH candidates")) db.query("EXPLAIN QUERY PLAN $query", bindArgs).use { c ->
                    while (c.moveToNext()) plan += c.getString(3)
                }
                return db.query(query, bindArgs)
            }
        }
        HistoryQueryCapsule.page(traced, HistoryQueryCapsule.Filter())
        assertTrue(plan.any { "r0 USING INDEX index_mutation_events_occurred_at" in it })
        assertTrue(plan.any { "r1 USING INDEX index_hub_git_history_time" in it })
        assertTrue(plan.any { "n0 USING INDEX index_mutation_events_group_time" in it })
        assertFalse(plan.any { "GROUP BY" in it || it == "SCAN n0" })
    }

    @Test fun filtersReachRareModulesAndOldMatchesBeforePagination() = withDatabase { db ->
        db.beginTransaction()
        try {
            repeat(1100) { event(db, "timer", "busy-$it", 10_000L + it, "Recent session") }
            event(db, "people", "person", 2L, "Old person")
            event(db, "money", "transaction", 3L, "Old transaction")
            event(db, "substances", "intake", 1L, "ketoconazolo")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val people = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("people")))
        assertEquals(listOf("person"), people.groups.map { it.groupId })
        val money = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("soldi")))
        assertEquals(listOf("transaction"), money.groups.map { it.groupId })
        val searched = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(query = "ketoconazolo"))
        assertEquals(listOf("intake"), searched.groups.map { it.groupId })
        assertNull(searched.next)
    }

    @Test fun newestMatchingMemberDefinesTheGroupWithoutRepeatingItOnLaterPages() = withDatabase { db ->
        event(db, "people", "mixed", 1000L, "Newest unrelated")
        event(db, "people", "mixed", 1L, "Rare match")
        event(db, "timer", "mixed", 999L, "Other module")
        repeat(110) { event(db, "people", "filler-$it", 10L + it, "Filler") }
        val filter = HistoryQueryCapsule.Filter(modules = setOf("people"))
        val first = HistoryQueryCapsule.page(db, filter)
        assertEquals("mixed", first.groups.first().groupId)
        assertEquals(1000L, first.groups.first().occurredAt)
        val seen = first.groups.mapTo(mutableListOf()) { it.groupId }
        var cursor = first.next
        while (cursor != null) {
            val page = HistoryQueryCapsule.page(db, filter, cursor)
            seen += page.groups.map { it.groupId }; cursor = page.next
        }
        assertEquals(111, seen.size)
        assertEquals(seen.size, seen.toSet().size)
        val searched = HistoryQueryCapsule.page(db, filter.copy(query = "rare"))
        assertEquals("mixed", searched.groups.single().groupId)
        assertEquals(1L, searched.groups.single().occurredAt)
        assertEquals(1L, HistoryQueryCapsule.page(db, filter.copy(toMs = 2L)).groups.single().occurredAt)
    }

    @Test fun legacyGroupMembersAndGrouplessRowsRemainDistinctWithStablePatchKeys() = withDatabase { db ->
        for ((id, group, time) in listOf(Triple("a", "group", 5L), Triple("b", "group", 10L), Triple("c", null, 9L))) {
            db.execSQL("INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,operation,row_key,changed_columns,history_path,commit_sha) VALUES(?,?,'user','test',?,'contacts','UPDATE','31','name','fixture','sha')", arrayOf<Any?>(id,time,group))
        }
        val page = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("people")))
        assertEquals(listOf("group", "c"), page.groups.map { it.groupId })
        assertEquals(listOf(10L, 9L), page.groups.map { it.occurredAt })
        db.execSQL("INSERT INTO hub_git_applied_patches(id,applied_at,metadata_json) VALUES('patch-fixture',11,'{}')")
        assertEquals("patch:patch-fixture", HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter()).groups.first().key)
    }

    @Test fun all715GroupsAreReachableWithTiesAndCompleteTransactions() = withDatabase { db ->
        db.beginTransaction()
        try {
            repeat(715) { event(db, "substances", "intake-${it.toString().padStart(4,'0')}", 100L, "Intake") }
            repeat(3) { event(db, "substances", "compound", 101L, "Related $it") }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val found = mutableListOf<String>()
        var cursor: HistoryQueryCapsule.Cursor? = null
        do {
            val page = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("substances")), cursor)
            assertTrue(page.groups.size <= 50)
            found.addAll(page.groups.map { it.groupId })
            cursor = page.next
        } while (cursor != null)
        assertEquals(716, found.size)
        assertEquals(found.size, found.toSet().size)
        assertEquals(3, MutationEventStore.byTransaction(db, "compound").size)
    }

    @Test fun dedupUsesProvenTransactionAndKeepsUnrelatedLegacyAfterSemanticStart() = withDatabase { db ->
        event(db, "people", "same-action", 1L, "Name")
        for ((id, group) in listOf("equivalent" to "same-action", "distinct" to "another-action")) {
            db.execSQL("INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,operation,row_key,changed_columns,history_path,commit_sha) VALUES(?,2,'user','test',?,'contacts','INSERT','31','name','verified/path','sha')", arrayOf(id,group))
        }
        val page = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("people")))
        assertEquals(setOf("same-action","another-action"),page.groups.map { it.groupId }.toSet())
        assertEquals(2,page.groups.size)
    }

    @Test fun gitEntityFiltersStillResolveBothLegacyKeyEncodings() = withDatabase { db ->
        db.execSQL("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'person-a',1,1),(2,'person-b',1,1)")
        db.execSQL("DELETE FROM mutation_events")
        db.execSQL("DELETE FROM hub_activity_log")
        gitEvent(db, "quoted", "contacts", "1", quoted = true)
        gitEvent(db, "raw", "contacts", "2", quoted = false)
        val filter = HistoryQueryCapsule.Filter(entityKind = "people/person")
        assertEquals(setOf("quoted", "raw"), HistoryQueryCapsule.page(db, filter).groups.map { it.groupId }.toSet())
        assertEquals(listOf("quoted"), HistoryQueryCapsule.page(db, filter.copy(entityId = "person-a")).groups.map { it.groupId })
        assertEquals(listOf("raw"), HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(entityId = "person-b")).groups.map { it.groupId })
        assertTrue(HistoryQueryCapsule.page(db, filter.copy(entityId = "missing")).groups.isEmpty())
        assertEquals(setOf("quoted", "raw"), HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter()).groups.map { it.groupId }.toSet())
    }

    @Test fun gitCountersKeepModuleClassificationIncludingDeletedCounters() = withDatabase { db ->
        db.execSQL("""INSERT INTO since_when_counters(id,title,description,initial_timestamp,end_timestamp,
            color_argb,display_units_json,legacy_tag_ids_json,source_entity_type,source_entity_id,
            source_timestamp_field,created_at,canonical_id,legacy_source_entity_id,mode)
            VALUES(1,'Countdown','',1,NULL,0,'[]','[]',NULL,NULL,NULL,1,'counter-a',NULL,'COUNTDOWN'),
            (2,'Since When','',1,NULL,0,'[]','[]',NULL,NULL,NULL,1,'counter-b',NULL,'SINCE_WHEN')""")
        db.execSQL("DELETE FROM mutation_events")
        db.execSQL("DELETE FROM hub_activity_log")
        gitEvent(db, "countdown-history", "since_when_counters", "1", quoted = true)
        gitEvent(db, "since-when-history", "since_when_counters", "2", quoted = false)
        fun gitModules() = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter()).groups
            .filter { it.source == "git" }.associate { it.groupId to it.module }
        val expected = mapOf("countdown-history" to "countdown", "since-when-history" to "since_when")
        assertEquals(expected, gitModules())
        db.execSQL("DELETE FROM since_when_counters WHERE id=1")
        // The deletion event retains the mode when the current counter row no longer exists.
        assertEquals(expected, gitModules())
        val page = HistoryQueryCapsule.page(db, HistoryQueryCapsule.Filter(modules = setOf("countdown")))
        assertTrue(page.groups.any { it.groupId == "countdown-history" })
        assertTrue(page.groups.none { it.groupId == "since-when-history" })
    }

    @Test fun currentIntakesRemainIndependentOfMutationHistoryAndAll719AreReachable() = withDatabase { db ->
        db.execSQL("INSERT INTO substances(id,name,canonical_name,type,stock_current,stock_unit,dose_per_intake,dose_unit,daily_frequency,start_epoch_day,end_epoch_day,forever,archived,prn,dose_times_csv,days_mask) VALUES(1,'ketoconazolo','ketoconazolo','farmaco',1,'mg',1,'mg',1,1,NULL,1,0,0,'',127)")
        val latest = java.time.Instant.parse("2026-10-07T14:57:28.450Z").toEpochMilli()
        db.beginTransaction()
        try {
            repeat(719) { i -> db.execSQL("INSERT INTO intake_events(id,substance_id,timestamp_ms,timestamp_utc,dose,dose_unit,tap_group_id,quantity,applied_stock_delta,prescription_id) VALUES(?,1,?,?,1,'mg',NULL,1,1,NULL)",arrayOf<Any>(i+1,latest-i*1000,latest-i*1000)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val filter=HistoryQueryCapsule.Filter(modules=setOf("substances"),query="ketoconazolo")
        val first=HistoryQueryCapsule.records(db,filter)
        assertEquals(latest,first.groups.first().occurredAt)
        assertEquals("substances/intake",first.groups.first().entityKind)
        assertNotNull(first.groups.first().groupId)
        val found=mutableSetOf<String>()
        var cursor: HistoryQueryCapsule.Cursor?=null
        do {
            val page=HistoryQueryCapsule.records(db,filter,cursor)
            assertTrue(page.groups.size<=50)
            page.groups.forEach { assertTrue(found.add(it.groupId)) }
            cursor=page.next
        } while(cursor!=null)
        assertEquals(719,found.size)
        assertEquals(1,HistoryQueryCapsule.records(db,filter.copy(fromMs=latest,toMs=latest)).groups.size)
    }

    @Test fun externalSearchIndexTracksUpdatesDeletesAndLiteralQueries() = withDatabase { db ->
        event(db,"people","search",1,"Caffè fixture")
        assertEquals(1,HistoryQueryCapsule.page(db,HistoryQueryCapsule.Filter(query="caffe fixture")).groups.size)
        assertEquals(1,HistoryQueryCapsule.page(db,HistoryQueryCapsule.Filter(query="caf fix")).groups.size)
        val filter=HistoryQueryCapsule.Filter(query="caffe")
        assertEquals(1,HistoryQueryCapsule.page(db,filter).groups.size)
        db.execSQL("UPDATE mutation_events SET after_json='{\"name\":\"Updated\"}' WHERE transaction_id='search'")
        assertTrue(HistoryQueryCapsule.page(db,filter).groups.isEmpty())
        assertEquals(1,HistoryQueryCapsule.page(db,filter.copy(query="updated")).groups.size)
        db.execSQL("DELETE FROM mutation_events WHERE transaction_id='search'")
        assertTrue(HistoryQueryCapsule.page(db,filter.copy(query="updated")).groups.isEmpty())
        assertTrue(HistoryQueryCapsule.page(db,filter.copy(query="% OR *")).groups.isEmpty())
    }

    @Test fun untitledFinanceRecordsAreVisibleSearchableAndCanonical() = withDatabase { db ->
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('account','Fixture','DKK','0',1,1)")
        db.execSQL("INSERT INTO finance_transactions(id,uuid,accountId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt) VALUES(1,'canonical-transaction','account','3','DKK',0,'Rare payment',1,1,1)")
        val page=HistoryQueryCapsule.records(db,HistoryQueryCapsule.Filter(modules=setOf("soldi"),query="payment"))
        assertEquals(1,page.groups.size)
        assertEquals("canonical-transaction",page.groups.single().groupId)
        assertEquals("Rare payment",page.groups.single().label)
    }

    @Test fun productFinanceRecordsUseProductNamesAndTrackRenamesAndDeletes() = withDatabase { db ->
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('account','Fixture','DKK','0',1,1)")
        db.execSQL("INSERT INTO finance_products(id,name,uuid) VALUES(1,'Caffè fixture','product-fixture')")
        db.execSQL("INSERT INTO finance_transactions(id,uuid,accountId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt) VALUES(1,'product-transaction','account','-3','DKK',0,'',1,1,1)")
        db.execSQL("INSERT INTO finance_line_items(id,transactionId,name,quantity,unitPrice,productId,uuid) VALUES(1,1,'Caffè fixture','1','3',1,'line-fixture')")
        val filter = HistoryQueryCapsule.Filter(modules = setOf("soldi"), query = "caffe fix")
        val record = HistoryQueryCapsule.records(db, filter).groups.single()
        assertEquals("product-transaction", record.groupId)
        assertEquals("-3 DKK", record.label)
        db.execSQL("UPDATE finance_line_items SET name='Renamed product' WHERE id=1")
        assertTrue(HistoryQueryCapsule.records(db, filter).groups.isEmpty())
        assertEquals("product-transaction", HistoryQueryCapsule.records(db, filter.copy(query = "renamed")).groups.single().groupId)
        db.execSQL("DELETE FROM finance_transactions WHERE id=1")
        db.execSQL("DELETE FROM finance_products WHERE id=1")
        assertTrue(HistoryQueryCapsule.records(db, filter.copy(query = "renamed")).groups.isEmpty())
    }

    private fun event(db: SupportSQLiteDatabase, module: String, group: String, time: Long, name: String) {
        MutationEventStore.append(db, MutationEventDraft(transactionId=group,module=module,
            eventType="$module.record.created",entityType="record",entityId=group,
            occurredAt=time,afterJson=org.json.JSONObject().put("name",name).toString()))
    }

    private fun gitEvent(db: SupportSQLiteDatabase, id: String, table: String, key: String, quoted: Boolean) {
        val encodedKey = if (quoted) "hex(quote(?))" else "hex(?)"
        db.execSQL("INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,operation,row_key,changed_columns,history_path,commit_sha) VALUES(?,2,'user','test',?,?,'UPDATE',$encodedKey,'name','verified/path','sha')", arrayOf(id, id, table, key))
    }

    private fun withDatabase(block: (SupportSQLiteDatabase) -> Unit) {
        val name = "history-query-${UUID.randomUUID()}.db"
        val database = PersonalHubDatabase.openTemporary(context,name)
        try {
            val db = database.openHelper.writableDatabase
            com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore.install(db)
            block(db)
        }
        finally { database.close(); context.deleteDatabase(name) }
    }
}
