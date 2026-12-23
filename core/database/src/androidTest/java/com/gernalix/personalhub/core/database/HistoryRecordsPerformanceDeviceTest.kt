package com.gernalix.personalhub.core.database

import android.os.Build
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.history.HistorySearchIndex
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Isolated real Room schema, bulk synthetic records, no user DB or capture-journal amplification. */
class HistoryRecordsPerformanceDeviceTest {
    @Test fun recordsScaleAndKeysetPagination() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit history_records_perf=true required", args.getString("history_records_perf") == "true")
        val owner = Room.inMemoryDatabaseBuilder(context, PersonalHubDatabase::class.java).build()
        try {
            val db = owner.openHelper.writableDatabase
            MutationEventStore.install(db); GitHistoryStore.install(db); GitDataTracking.ensureAppliedPatchStore(db)
            HistorySearchIndex.install(db)
            db.beginTransaction()
            try {
                db.execSQL("INSERT INTO substances(id,name,canonical_name,type,stock_current,stock_unit,dose_per_intake,dose_unit,daily_frequency,start_epoch_day,end_epoch_day,forever,archived,prn,dose_times_csv,days_mask) VALUES(1,'Needle','needle','farmaco',1,'mg',1,'mg',1,1,NULL,1,0,0,'',127)")
                db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<120000) INSERT INTO intake_events(id,substance_id,timestamp_ms,timestamp_utc,dose,dose_unit,tap_group_id,quantity,applied_stock_delta,prescription_id,canonical_id) SELECT i,1,1000000+i/10,1000000+i/10,1,'mg',NULL,1,0,NULL,'intake-'||printf('%06d',i) FROM n")
                db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<80000) INSERT INTO sessions(id,title,start_ms,end_ms,expected_end_ms,created_at_ms,updated_at_ms,deleted_at_ms,canonical_id) SELECT i,CASE WHEN i=1 THEN 'Ancient unique' ELSE 'Timer fixture' END,10000+i/10,20000+i/10,NULL,1,1,NULL,'session-'||printf('%06d',i) FROM n")
                db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<10) INSERT INTO contacts(id,public_id,created_at,updated_at,deleted_at,archived_at) SELECT i,'person-'||printf('%06d',i),i,i,NULL,NULL FROM n")
                db.execSQL("INSERT INTO hub_entities(canonical_id,entity_kind,owning_module,local_table,local_key,lifecycle,created_at,updated_at) SELECT canonical_id,'substances/intake','substances','intake_events',CAST(id AS TEXT),'ACTIVE',1,1 FROM intake_events")
                db.execSQL("INSERT INTO hub_entities(canonical_id,entity_kind,owning_module,local_table,local_key,lifecycle,created_at,updated_at) SELECT canonical_id,'timer/session','timer','sessions',CAST(id AS TEXT),'ACTIVE',1,1 FROM sessions")
                db.execSQL("INSERT INTO hub_entities(canonical_id,entity_kind,owning_module,local_table,local_key,lifecycle,created_at,updated_at) SELECT public_id,'people/person','people','contacts',CAST(id AS TEXT),'ACTIVE',1,1 FROM contacts")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val filters = listOf(
                Triple("global", HistoryQueryCapsule.Filter(), "intake-120000"),
                Triple("substances", HistoryQueryCapsule.Filter(modules = setOf("substances")), "intake-120000"),
                Triple("matching_owner", HistoryQueryCapsule.Filter(query = "Needle"), "intake-120000"),
                Triple("timer", HistoryQueryCapsule.Filter(modules = setOf("timer")), "session-080000"),
                Triple("wide_timer", HistoryQueryCapsule.Filter(modules = setOf("timer"), query = "Timer"), "session-080000"),
                Triple("rare_old_timer", HistoryQueryCapsule.Filter(modules = setOf("timer"), query = "Ancient unique"), "session-000001"),
                Triple("old_entity", HistoryQueryCapsule.Filter(entityKind = "substances/intake", entityId = "intake-000001"), "intake-000001"),
                Triple("small_people", HistoryQueryCapsule.Filter(modules = setOf("people")), "person-000010"),
                Triple("empty_money", HistoryQueryCapsule.Filter(modules = setOf("soldi")), null),
            )
            val result = JSONObject().put("intakes",120000).put("sessions",80000).put("contacts",10)
            for ((name, filter, first) in filters) {
                val times = mutableListOf<Double>()
                repeat(4) { pass ->
                    val start = SystemClock.elapsedRealtimeNanos()
                    val page = HistoryQueryCapsule.records(db, filter)
                    val ms = (SystemClock.elapsedRealtimeNanos()-start)/1_000_000.0
                    assertEquals(first, page.groups.firstOrNull()?.key)
                    assertTrue(page.groups.size <= 50)
                    if (pass > 0) times += ms
                }
                result.put("${name}_median_ms",times.sorted()[1]).put("${name}_max_ms",times.max())
            }
            val first = HistoryQueryCapsule.records(db, HistoryQueryCapsule.Filter())
            val second = HistoryQueryCapsule.records(db, HistoryQueryCapsule.Filter(), requireNotNull(first.next))
            assertEquals("intake-119950", second.groups.first().key)
            assertEquals(100,(first.groups+second.groups).map { it.key }.toSet().size)
            File(context.cacheDir,"history-records-perf.json").writeText(result.toString())
            args.getString("history_records_max_median_ms")?.toDouble()?.let { budget ->
                filters.forEach { (name, _, _) -> assertTrue("$name exceeded ${budget}ms: ${result.getDouble("${name}_median_ms")}", result.getDouble("${name}_median_ms") <= budget) }
            }
        } finally { owner.close() }
    }
}
