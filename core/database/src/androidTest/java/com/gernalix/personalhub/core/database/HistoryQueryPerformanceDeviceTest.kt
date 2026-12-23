package com.gernalix.personalhub.core.database

import android.os.Build
import android.os.SystemClock
import android.os.Trace
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONObject
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Same deterministic, synthetic 120k-event fixture before/after; no physical or user database. */
@RunWith(AndroidJUnit4::class)
class HistoryQueryPerformanceDeviceTest {
    @Test fun largeArchiveFirstPageAndModulePage() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.core.database.test")
        assumeTrue("Request history_perf=true for the explicit large-archive measurement",
            InstrumentationRegistry.getArguments().getString("history_perf") == "true")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    MutationEventStore.install(db)
                    GitHistoryStore.install(db)
                    db.execSQL("CREATE TABLE hub_activity_log(id TEXT PRIMARY KEY,group_id TEXT,module_id TEXT,occurred_at INTEGER,is_system INTEGER,entity_kind TEXT,entity_id TEXT)")
                    db.execSQL("CREATE INDEX index_hub_activity_log_group_id_occurred_at ON hub_activity_log(group_id,occurred_at)")
                    db.execSQL("CREATE TABLE hub_git_applied_patches(id TEXT PRIMARY KEY,applied_at INTEGER,metadata_json TEXT)")
                    db.execSQL("CREATE TABLE hub_entities(local_table TEXT,local_key TEXT,entity_kind TEXT,canonical_id TEXT,PRIMARY KEY(local_table,local_key))")
                    db.execSQL("CREATE TABLE since_when_counters(id INTEGER,canonical_id TEXT,mode TEXT)")
                    db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<100000) INSERT INTO mutation_events(event_id,occurred_at,transaction_id,sequence,module,event_type,entity_type,actor_type,context_json,schema_version) SELECT 's-'||i,i,'t-'||i,1,CASE WHEN i%2=0 THEN 'people' ELSE 'timer' END,'fixture','record','user','{}',1 FROM n")
                    db.execSQL("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<20000) INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,operation,row_key,changed_columns,history_path,commit_sha) SELECT 'g-'||i,100000+i,'user','fixture','legacy-'||i,'contacts','UPDATE',hex(quote(CAST(i%300 AS TEXT))),'name','fixture','sha' FROM n")
                    db.execSQL("WITH RECURSIVE n(i) AS (VALUES(0) UNION ALL SELECT i+1 FROM n WHERE i<299) INSERT INTO hub_entities SELECT 'contacts',CAST(i AS TEXT),'people/person','person-'||i FROM n")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade")
            }).build())
        try {
            val db = helper.writableDatabase
            val result = JSONObject().put("events", 120000).put("canonical_entities", 300)
            for ((name, filter) in listOf("global" to HistoryQueryCapsule.Filter(),
                "people" to HistoryQueryCapsule.Filter(modules = setOf("people")),
                "timer" to HistoryQueryCapsule.Filter(modules = setOf("timer")),
                "empty_soldi" to HistoryQueryCapsule.Filter(modules = setOf("soldi")))) {
                val samples = mutableListOf<Double>()
                repeat(6) { index ->
                    Trace.beginSection("PH.History.$name")
                    val start = SystemClock.elapsedRealtimeNanos()
                    val page = try { HistoryQueryCapsule.page(db, filter) } finally { Trace.endSection() }
                    val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
                    if (name == "empty_soldi") {
                        assertTrue(page.groups.isEmpty()); assertNull(page.next)
                    } else {
                        assertEquals(50, page.groups.size)
                        assertEquals(if (name == "timer") "t-99999" else "legacy-20000", page.groups.first().groupId)
                        assertNotNull(page.next)
                    }
                    val hydrateStart = SystemClock.elapsedRealtimeNanos()
                    page.groups.filter { it.source == "git" }.forEach { assertEquals(1, GitHistoryStore.byGroup(db, it.groupId).size) }
                    if (index > 0) {
                        samples += elapsed
                        result.put("${name}_hydrate_${index}_ms", (SystemClock.elapsedRealtimeNanos() - hydrateStart) / 1_000_000.0)
                    }
                }
                result.put("${name}_median_ms", samples.sorted()[samples.size / 2])
                result.put("${name}_max_ms", samples.max())
                InstrumentationRegistry.getArguments().getString("history_max_median_ms")?.toDouble()?.let { budget ->
                    assertTrue("$name first-page median exceeded ${budget}ms", samples.sorted()[samples.size / 2] <= budget)
                }
            }
            File(context.cacheDir, "history-perf.json").writeText(result.toString())
        } finally { helper.close() }
    }
}
