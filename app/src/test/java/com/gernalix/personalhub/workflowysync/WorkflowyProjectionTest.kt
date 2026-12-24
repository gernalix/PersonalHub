package com.gernalix.personalhub.workflowysync

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyProjectionTest {
    @Test fun fingerprintDistinguishesFieldBoundaries() {
        val zone=ZoneId.of("Europe/Copenhagen")
        val date=LocalDate.parse("2026-12-23")
        val entry=SyncEntry(SyncModule.PEOPLE,"person","p","Person",details=listOf("a, b"))
        assertNotEquals(projectionFingerprint(listOf(entry),date,zone),projectionFingerprint(listOf(entry.copy(details=listOf("a","b"))),date,zone))
        assertNotEquals(projectionFingerprint(listOf(entry),date,zone),projectionFingerprint(listOf(entry.copy(endTimestamp=1234L)),date,zone))
    }
    @Test fun directoriesUnboundedButEventsHaveFixedLocalCutoff() {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val helper=FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    listOf(
                        "contacts(id,public_id,created_at,updated_at,archived_at,deleted_at)",
                        "contact_fields(id,contact_id,field_type,value,custom_definition_id,position)",
                        "contact_custom_field_definitions(id,title)",
                        "contact_tags(contact_id,tag_id)", "tags(id,name)",
                        "contact_initiatives(id,contact_id,timestamp_utc,initiative_type)",
                        "places(uuid,nickname,address,lat,lon,radius_m,notes,created_at,updated_at,archived)",
                        "place_events(event_uuid,place_id,event_type,timestamp,source,notes)",
                        "place_tags(id,name)", "place_tag_cross_ref(place_uuid,tag_id)",
                        "hub_tags(id,name,archived)", "hub_entity_bindings(id,module_id,entity_kind,canonical_id)", "hub_tag_assignments(target_binding_id,tag_id)",
                        "sessions(id,canonical_id,title,start_ms,end_ms,expected_end_ms,deleted_at_ms)",
                        "snapshot(id,json)", "session_tags(session_id,tag_id)", "quick_event_entry_tags(entry_id,tag_id)",
                        "quick_event_entries(id,canonical_id,title,timestamp_ms,deleted_at_ms)",
                        "quick_event_entry_field_values(id,entry_id,label,value,display_order)",
                        "finance_transactions(id,uuid,amount,currency,occurredAt,notes,placeId,personId,accountId,titleId,chainId)",
                        "finance_accounts(id,name)", "finance_titles(id,name)", "finance_chains(id,name)",
                        "finance_line_items(id,transactionId,name,quantity,unitPrice)", "finance_transaction_tags(transactionId,tagId)", "finance_tags(id,name)",
                        "sex_encounters(id,inizio,fine,partner_id,luogo_id,notes,video,audio)",
                    ).forEach { db.execSQL("CREATE TABLE $it") }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.use {
            val db=helper.writableDatabase
            val zone=ZoneId.of("Europe/Copenhagen")
            val cutoff=LocalDate.parse("2026-12-23").atStartOfDay(zone).toInstant().toEpochMilli()
            db.execSQL("INSERT INTO contacts VALUES (1,'p',1,1,NULL,NULL)")
            db.execSQL("INSERT INTO contact_fields VALUES (1,1,'name','Synthetic',NULL,0)")
            db.execSQL("INSERT INTO contact_fields VALUES (2,1,'password','never export',NULL,1)")
            db.execSQL("INSERT INTO places VALUES ('saved','Saved',NULL,NULL,NULL,50,NULL,1,1,0),('archived','Historical',NULL,NULL,NULL,50,NULL,1,1,1)")
            db.execSQL("INSERT INTO sessions VALUES (1,'old','Old',?,NULL,NULL,NULL),(2,'new','New',?,?,NULL,NULL)",arrayOf(cutoff-1,cutoff,cutoff+60_000))
            db.execSQL("INSERT INTO snapshot VALUES(1,?)",arrayOf("{\"tags\":[{\"id\":7,\"name\":\"Study\"}]}"))
            db.execSQL("INSERT INTO session_tags VALUES(2,7)")
            db.execSQL("INSERT INTO contact_initiatives VALUES(1,1,?,'Initiative')",arrayOf(cutoff))
            db.execSQL("INSERT INTO place_events VALUES('visit','saved','CHECK_IN',?,'manual',NULL)",arrayOf(cutoff))
            db.execSQL("INSERT INTO finance_transactions VALUES(1,'tx','12','DKK',?,'','saved',1,NULL,NULL,NULL)",arrayOf(cutoff))
            db.execSQL("INSERT INTO sex_encounters VALUES('encounter',?,?,'p','saved','Synthetic note','file','file')",arrayOf(cutoff,cutoff+120_000))
            val entries=WorkflowyProjection.read(db,LocalDate.parse("2026-12-23"),zone)
            assertEquals(setOf("p","saved","new","1","visit","tx","encounter"),entries.map { it.id }.toSet())
            assertEquals(SyncModule.entries.toSet(),entries.map { it.module }.toSet())
            assertTrue(entries.first { it.id=="new" }.day(zone)=="2026-12-23")
            assertEquals(listOf("Study"),entries.first { it.id=="new" }.tags)
            assertEquals(cutoff+60_000,entries.first { it.id=="new" }.endTimestamp)
            assertEquals(cutoff+120_000,entries.first { it.id=="encounter" }.endTimestamp)
            assertTrue(entries.first { it.id=="p" }.timestamp==null)
            assertFalse(entries.toString().contains("never export"))
            assertFalse(entries.first { it.id=="encounter" }.details.any { it.contains("file") })
        }
    }
}
