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
        val entry=SyncEntry(SyncModule.PEOPLE,"person","p","Person",details=listOf(SyncField("one","a, b")))
        val split = entry.copy(details = listOf(SyncField("one","a"),SyncField("two","b")))
        assertNotEquals(projectionFingerprint(listOf(entry),date,zone),projectionFingerprint(listOf(split),date,zone))
        assertNotEquals(projectionFingerprint(listOf(entry),date,zone),projectionFingerprint(listOf(entry.copy(endTimestamp=1234L)),date,zone))
    }
    private fun withDatabase(block: (SupportSQLiteDatabase) -> Unit) {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val helper=FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    listOf(
                        "contacts(id,public_id,created_at,updated_at,archived_at,deleted_at)",
                        "contact_fields(id,contact_id,field_type,value,custom_definition_id,position,source)",
                        "contact_custom_field_definitions(id,title,kind,owner_contact_id)",
                        "contact_tags(contact_id,tag_id)", "tags(id,name)",
                        "contact_initiatives(id,contact_id,timestamp_utc,initiative_type)",
                        "places(uuid,nickname,address,lat,lon,radius_m,notes,created_at,updated_at,archived)",
                        "place_events(event_uuid,place_id,event_type,timestamp,source,notes,session_uuid)",
                        "place_tags(id,name)", "place_tag_cross_ref(place_uuid,tag_id)",
                        "hub_tags(id,name,archived)", "hub_entity_bindings(id,module_id,entity_kind,canonical_id)", "hub_tag_assignments(target_binding_id,tag_id)",
                        "sessions(id,canonical_id,title,start_ms,end_ms,expected_end_ms,deleted_at_ms)",
                        "snapshot(id,json)", "session_tags(session_id,tag_id)", "quick_event_entry_tags(entry_id,tag_id)",
                        "quick_event_entries(id,canonical_id,title,timestamp_ms,deleted_at_ms)",
                        "quick_event_entry_field_values(id,entry_id,label,value,display_order)",
                        "finance_transactions(id,uuid,amount,currency,occurredAt,notes,placeId,personId,accountId,titleId,chainId,person_canonical_id)",
                        "finance_accounts(id,name)", "finance_titles(id,name)", "finance_chains(id,name)",
                        "finance_line_items(id,transactionId,name,quantity,unitPrice,uuid)", "finance_transaction_tags(transactionId,tagId)", "finance_tags(id,name)",
                        "sex_encounters(id,inizio,fine,partner_id,luogo_id,notes,video,audio,timer_session_id,workflowy,voto,dove_sborra," +
                            "anale,orale,masturbazione,gruppo,cruising,sostanze,eiaculazione,droghe_offerte,overdose,mia_iniz,gli_piacque," +
                            "lui_succhia,io_scopo,io_succhio,lui_scopa,bb,record,lube,libido,dom,dolore,chiacchiere,kink,viene_sega,unapproved)",
                    ).forEach { db.execSQL("CREATE TABLE $it") }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.use { block(it.writableDatabase) }
    }

    @Test fun onlyMatchingCustomLinksCreateRelationships() = withDatabase { db ->
        val date = LocalDate.parse("2026-12-23")
        db.execSQL("INSERT INTO contacts VALUES (1,'a',1,1,NULL,NULL),(2,'b',1,1,NULL,NULL),(3,'c',1,1,NULL,NULL)")
        db.execSQL("INSERT INTO contact_fields VALUES (1,1,'name','Source',NULL,0,'manual')," +
            "(2,2,'name','Twin',NULL,0,'manual'),(3,3,'name','Twin',NULL,0,'manual')")
        db.execSQL("INSERT INTO contact_custom_field_definitions VALUES " +
            "('custom:local','Family','LINK',1),('custom:all','Friends','LINK',NULL)," +
            "('custom:text','Other','GENERIC',1),('custom:other','Other','LINK',2)," +
            "('custom:hidden','Private key','LINK',1)")
        var id = 3
        fun field(definition: String, target: String, type: String = definition) {
            id++
            db.execSQL("INSERT INTO contact_fields VALUES (?,1,?,?,?,?,'manual')",
                arrayOf<Any>(id, type, "supercontacts://contact/$target", definition, id))
        }
        fun rows() = WorkflowyProjection.read(db, date, zone)
        val initial = rows()
        for (invalid in listOf("custom:text", "custom:other", "custom:hidden", "custom:missing")) {
            field(invalid, "c")
        }
        field("custom:local", "c", "custom:all")
        field("custom:text", "c", "link")
        for (invalid in listOf("a", "missing", "c?edit", "c#note", "c/subpath")) field("custom:local", invalid)
        assertEquals(initial, rows())
        field("custom:local", "b")
        val local = rows()
        assertEquals(listOf("people/person/b"), local.single { it.id == "a" }.related)
        field("custom:all", "b")
        val linked = rows()
        assertEquals(local, linked)
        val source = linked.single { it.id == "a" }
        assertEquals(listOf("people/person/b"), source.related)
        assertTrue(source.details.isEmpty())
        assertNotEquals(projectionFingerprint(initial, date, zone), projectionFingerprint(linked, date, zone))
        db.execSQL("UPDATE contact_custom_field_definitions SET kind='GENERIC' WHERE id='custom:local'")
        assertEquals(linked, rows())
        db.execSQL("UPDATE contact_fields SET value='supercontacts://contact/c' WHERE field_type='custom:all'")
        assertEquals(listOf("people/person/c"), rows().single { it.id == "a" }.related)
        db.execSQL("UPDATE contacts SET deleted_at=1 WHERE id=3")
        assertTrue(rows().single { it.id == "a" }.related.isEmpty())
    }

    @Test fun directoriesUnboundedButEventsHaveFixedLocalCutoff() {
        withDatabase { db ->
            val zone=ZoneId.of("Europe/Copenhagen")
            val cutoff=LocalDate.parse("2026-12-23").atStartOfDay(zone).toInstant().toEpochMilli()
            db.execSQL("INSERT INTO contacts VALUES (1,'p',1,1,NULL,NULL)")
            db.execSQL("INSERT INTO contact_fields VALUES (1,1,'name','Synthetic',NULL,0,'manual')")
            db.execSQL("INSERT INTO contact_fields VALUES (2,1,'password','never export',NULL,1,'manual')")
            db.execSQL("INSERT INTO contact_fields VALUES (3,1,'address','saved',NULL,2,'luoghi')")
            db.execSQL("INSERT INTO contact_fields VALUES (4,1,'age','1990-01-03',NULL,3,'birth_date')")
            db.execSQL("INSERT INTO contact_fields VALUES (5,1,'link','https://workflowy.com/#/000000000001',NULL,4,'manual')")
            db.execSQL("INSERT INTO contact_fields VALUES (6,1,'address','archived',NULL,5,'luoghi')")
            db.execSQL("INSERT INTO places VALUES ('saved','Saved',NULL,NULL,NULL,50,NULL,1,1,0),('archived','Historical',NULL,NULL,NULL,50,NULL,1,1,1)")
            db.execSQL("INSERT INTO sessions VALUES (1,'old','Old',?,NULL,NULL,NULL),(2,'new','New',?,?,NULL,NULL)",arrayOf(cutoff-1,cutoff,cutoff+60_000))
            db.execSQL("INSERT INTO snapshot VALUES(1,?)",arrayOf("{\"tags\":[{\"id\":7,\"name\":\"Study\"}]}"))
            db.execSQL("INSERT INTO session_tags VALUES(2,7)")
            db.execSQL("INSERT INTO contact_initiatives VALUES(1,1,?,'SELF')",arrayOf(cutoff))
            db.execSQL("INSERT INTO place_events VALUES('visit','saved','CHECK_IN',?,'manual',NULL,'stay')",arrayOf(cutoff))
            db.execSQL("INSERT INTO place_events VALUES('exit','saved','CHECK_OUT',?,'manual',NULL,'stay')",arrayOf(cutoff+90_000))
            db.execSQL("INSERT INTO place_events VALUES('history','archived','CHECK_IN',?,'manual',NULL,NULL)",arrayOf(cutoff))
            db.execSQL("INSERT INTO finance_transactions VALUES(1,'tx','-12','DKK',?,'','saved',1,NULL,NULL,NULL,NULL)",arrayOf(cutoff))
            db.execSQL("INSERT INTO finance_line_items VALUES(1,1,'Fruit',2,'6','item')")
            db.execSQL("INSERT INTO sex_encounters(id,inizio,fine,partner_id,luogo_id,notes,video,audio,unapproved,timer_session_id) " +
                "VALUES('encounter',?,?,'p','saved','Synthetic note','file','file','never export','new')",arrayOf(cutoff,cutoff+120_000))
            val entries=WorkflowyProjection.read(db,LocalDate.parse("2026-12-23"),zone)
            assertEquals(setOf("p","saved","new","1","visit","exit","tx","encounter"),entries.map { it.id }.toSet())
            assertEquals(SyncModule.entries.toSet(),entries.map { it.module }.toSet())
            assertTrue(entries.first { it.id=="new" }.day(zone)=="2026-12-23")
            assertEquals(listOf("Study"),entries.first { it.id=="new" }.tags)
            assertEquals(cutoff+60_000,entries.first { it.id=="new" }.endTimestamp)
            assertEquals(cutoff+120_000,entries.first { it.id=="encounter" }.endTimestamp)
            assertTrue(entries.first { it.id=="p" }.timestamp==null)
            assertFalse(entries.toString().contains("never export"))
            assertFalse(entries.first { it.id=="encounter" }.details.any { it.text.contains("file") })
            val contact = entries.single { it.id == "p" }
            assertEquals(listOf("places/place/saved"), contact.related)
            assertEquals(listOf("Birthday · 3 Jan 1990", "Linked note"), contact.details.map { it.text })
            assertEquals("https://workflowy.com/#/000000000001", contact.details.last().url)
            val bill = entries.single { it.id == "tx" }
            assertTrue(bill.title.startsWith("−12,00 DKK"))
            assertEquals("2 × Fruit · 12,00 DKK", bill.details.single().text)
            assertEquals(listOf("people/person/p","places/place/saved"), bill.related)
            assertEquals(bill.related + "timer/session/new", entries.single { it.id == "encounter" }.related)
            assertEquals("Stay · 1m", entries.single { it.id == "exit" }.details.single().text)
            db.execSQL("INSERT INTO place_events VALUES('another','saved','CHECK_IN',?,'manual',NULL,'stay')",arrayOf(cutoff+30_000))
            assertTrue(WorkflowyProjection.read(db, LocalDate.parse("2026-12-23"),zone).single { it.id == "exit" }.details.isEmpty())

            db.execSQL("INSERT INTO contacts VALUES (2,'second',1,1,NULL,NULL),(3,'third',1,1,NULL,NULL)")
            db.execSQL("INSERT INTO contact_fields VALUES (7,2,'name','Twin',NULL,0,'manual'),(8,3,'name','Twin',NULL,0,'manual')")
            val destinations = listOf("second", "second", "p", "missing", "third?mode=edit", "third#note", "third/subpath")
            for ((i, target) in destinations.withIndex()) {
                db.execSQL("INSERT INTO contact_fields VALUES (?,1,'u',?,NULL,?,'manual')",
                    arrayOf<Any>(9 + i, "supercontacts://contact/$target", 6 + i))
            }
            db.execSQL("INSERT INTO contact_fields VALUES (19,1,'link','sample://opaque/private',NULL,9,'manual')")
            db.execSQL("INSERT INTO contact_custom_field_definitions VALUES (1,'Private key','LINK',1)")
            db.execSQL("INSERT INTO contact_fields VALUES (20,1,'link','supercontacts://contact/third',1,10,'manual')")
            fun contacts() = WorkflowyProjection.read(db, LocalDate.parse("2026-12-23"), zone).filter { it.kind == "person" }
            val projected = contacts()
            val source = projected.single { it.id == "p" }
            assertEquals(listOf("places/place/saved", "people/person/second"), source.related)
            assertEquals(contact.details, source.details)
            val tree = FakeTree()
            val ids = tree.sync(*projected.toTypedArray())
            val owner = ids.getValue(source.key)
            val target = ids.getValue("people/person/second")
            val group = tree.children(owner).single { it.name == "Contact details" }.id
            val link = tree.children(group).single { it.name.startsWith("Contact · ") }
            assertTrue(link.name.contains(target.takeLast(12) + "\">Twin</a>"))
            val reverse = tree.children(target).single { it.name == "People" }
            assertEquals(owner, tree.children(reverse.id).single().mirrorOrigin)
            db.execSQL("UPDATE contact_fields SET value='Renamed' WHERE id=7")
            tree.sync(*contacts().toTypedArray())
            assertTrue(tree.title(link.id).contains(">Renamed</a>"))
            db.execSQL("UPDATE contacts SET deleted_at=1 WHERE id=2")
            tree.sync(*contacts().toTypedArray())
            assertTrue(tree.children(group).none { it.id == link.id })
            assertTrue(tree.mirrors().none { it.mirrorOrigin == owner })
            tree.noChanges(*contacts().toTypedArray())
        }
    }
}
