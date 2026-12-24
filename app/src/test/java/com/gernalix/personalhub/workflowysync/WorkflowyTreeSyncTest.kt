package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyProjectionNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyTreeSyncTest {
    private val zone=ZoneId.of("Europe/Copenhagen")
    private val person=SyncEntry(SyncModule.PEOPLE,"person","p","Synthetic person",tags=listOf("friend"))
    private val event=SyncEntry(SyncModule.FINANCE,"transaction","tx","Synthetic transaction",Instant.parse("2026-12-23T09:00:00Z").toEpochMilli(),listOf("Amount: 12 DKK"),related=listOf(person.key))
    private class FakeTree : ProjectionTree {
        val nodes=linkedMapOf<String,WorkflowyProjectionNode>()
        val parents=linkedMapOf<String,String>()
        var writes=0
        var failAfterMirror=false
        var failAfterContentUpdate=false
        var failAfterIndexCreate=false
        override fun children(parent: String)=nodes.values.filter { parents[it.id]==parent }.map { n ->
            n.mirrorOrigin?.let { origin -> nodes.getValue(origin).let { n.copy(name=it.name,note=it.note) } } ?: n
        }
        private fun id()="00000000-0000-0000-0000-%012x".format(nodes.size + writes + 1)
        override fun create(parent: String,name: String,note: String): WorkflowyProjectionNode {
            writes++
            val node=WorkflowyProjectionNode(id(),name,note,null)
            nodes[node.id]=node; parents[node.id]=parent
            if (failAfterIndexCreate && note.contains("|page|")) { failAfterIndexCreate=false; error("simulated lost index page response") }
            return node
        }
        override fun update(id: String,name: String,note: String) {
            writes++; nodes[id]=nodes.getValue(id).copy(name=name,note=note)
            if (failAfterContentUpdate && name.contains("Synthetic transaction")) { failAfterContentUpdate=false; error("simulated lost content update response") }
        }
        override fun mirror(origin: String,parent: String) {
            writes++; val node=nodes.getValue(origin).copy(id=id(),mirrorOrigin=origin)
            nodes[node.id]=node; parents[node.id]=parent
            if (failAfterMirror) { failAfterMirror=false; error("simulated lost response") }
        }
        override fun removeMirror(id: String) { check(nodes.getValue(id).mirrorOrigin!=null); writes++; nodes.remove(id); parents.remove(id) }
        fun origins()=nodes.values.filter { it.mirrorOrigin==null }
        fun mirrors()=nodes.values.filter { it.mirrorOrigin!=null }
        fun originNamed(text: String)=origins().single { it.name.contains(text) }
        fun calendarDay(mirror: WorkflowyProjectionNode): String {
            val module=parents.getValue(mirror.id); val root=parents.getValue(module); return parents.getValue(root)
        }
    }
    @Test fun initialTreeAndCalendarMirrorAreIdempotent() {
        val tree=FakeTree()
        fun sync()=WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        sync()
        val root=tree.children("None").single { it.name=="PersonalHub #ph" }
        assertEquals(setOf("People","Timer","Places","Finance","Sex"),tree.children(root.id).map { it.name }.toSet())
        val original=tree.originNamed("Synthetic transaction")
        val p=tree.originNamed("Synthetic person")
        assertTrue(original.note.contains(p.id.takeLast(12)))
        assertTrue(original.name.contains("<time startYear=\"2026\" startMonth=\"12\" startDay=\"23\" startHour=\"10\" startMinute=\"0\">"))
        assertTrue(original.note.contains("<a href="))
        assertFalse(original.note.contains("PH_SYNC_V1|"))
        assertFalse(original.note.contains("PH_SYNC_INDEX_V2|"))
        assertTrue(root.note.isEmpty())
        assertTrue(tree.children(root.id).all { it.note.isEmpty() })
        assertTrue(p.name.contains("#friend"))
        assertEquals(original.id,tree.mirrors().single().mirrorOrigin)
        assertEquals("2026-12-23",tree.calendarDay(tree.mirrors().single()))
        val writes=tree.writes
        sync(); assertEquals(writes,tree.writes)
    }
    @Test fun existingCalendarDayNodeIsUsedRatherThanCreatingParallelDay() {
        val tree=FakeTree()
        val day=tree.create("existing-calendar","Existing day","")
        WorkflowyTreeSync(tree,"profile",zone) { day.id }.reconcile(listOf(person,event))
        assertEquals(day.id,tree.calendarDay(tree.mirrors().single()))
        assertTrue(tree.children("2026-12-23").isEmpty())
    }
    @Test fun retryAfterLostMirrorResponseDoesNotDuplicate() {
        val tree=FakeTree().apply { failAfterMirror=true }
        assertTrue(runCatching { WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event)) }.isFailure)
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        assertEquals(1,tree.mirrors().size)
        assertEquals(1,tree.origins().count { it.name.contains("Synthetic transaction") })
    }
    @Test fun v1OriginsAndCalendarMirrorKeepIdsWithNoVisibleMetadata() {
        val tree=FakeTree()
        fun marker(key: String) = "PH_SYNC_V1|${syncHash("profile")}|${syncHash(key)}|"
        fun container(parent: String,key: String,name: String,note: String="") =
            tree.create(parent,name,marker(key)+"container"+note)
        val root=container("None","root","PersonalHub #ph","\nUser note")
        val people=container(root.id,"module/people","People")
        val directory=container(people.id,"group/people/person","Directory")
        val p=tree.create(directory.id,"Synthetic person #ph #people",marker(person.key)+"day=|hash="+syncHash("old")+"|synced")
        val finance=container(root.id,"module/finance","Finance")
        val transactions=container(finance.id,"group/finance/transaction","Transactions")
        val e=tree.create(transactions.id,"10:00:00 · Synthetic transaction",marker(event.key)+"day=2026-12-23|hash="+syncHash("old")+"|synced\nAmount: 12 DKK")
        val day=container("2026-12-23","calendar/2026-12-23","PersonalHub #ph")
        val dayFinance=container(day.id,"calendar/2026-12-23/finance","Finance")
        tree.mirror(e.id,dayFinance.id)
        val mirror=tree.mirrors().single().id
        val child=tree.create(e.id,"User child","Keep")
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        assertEquals(root.id,tree.children("None").single { it.name=="PersonalHub #ph" }.id)
        assertEquals("User note",tree.nodes.getValue(root.id).note)
        assertEquals(p.id,tree.originNamed("Synthetic person").id)
        assertEquals(e.id,tree.originNamed("Synthetic transaction").id)
        assertEquals(mirror,tree.mirrors().single().id)
        assertEquals("Keep",tree.nodes.getValue(child.id).note)
        for (id in listOf(root.id,people.id,directory.id,p.id,finance.id,transactions.id,e.id,day.id,dayFinance.id)) {
            assertFalse(tree.nodes.getValue(id).note.contains("PH_SYNC_V1|"))
            assertFalse(tree.nodes.getValue(id).note.contains("PH_SYNC_INDEX_V2|"))
        }
        val count=tree.nodes.size
        val writes=tree.writes
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        assertEquals(count,tree.nodes.size)
        assertEquals(writes,tree.writes)
    }

    @Test fun separateProfilesRetainSeparateRootsAfterV2Migration() {
        val tree=FakeTree()
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        val first=tree.children("None").single { it.name=="PersonalHub #ph" }.id
        WorkflowyTreeSync(tree,"second",zone).reconcile(listOf(person.copy(title="Second synthetic person")))
        val roots=tree.children("None").filter { it.name=="PersonalHub #ph" }
        assertEquals(2,roots.size)
        assertTrue(roots.any { it.id==first })
        val writes=tree.writes
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        WorkflowyTreeSync(tree,"second",zone).reconcile(listOf(person.copy(title="Second synthetic person")))
        assertEquals(writes,tree.writes)
    }

    @Test fun lostIndexCreateResponseRecoversWithoutDuplicateOrigin() {
        val tree=FakeTree().apply { failAfterIndexCreate=true }
        assertTrue(runCatching { WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event)) }.isFailure)
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        assertEquals(1,tree.origins().count { it.name.contains("Synthetic transaction") })
        assertEquals(1,tree.mirrors().size)
        assertEquals(1,tree.children("None").count { it.name=="PersonalHub #ph" })
    }

    @Test fun lostContentResponseAndDateChangeRemoveAllOldMirrors() {
        val tree=FakeTree().apply { failAfterContentUpdate=true }
        assertTrue(runCatching { WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event)) }.isFailure)
        val origin=tree.originNamed("Synthetic transaction").id
        val moved=event.copy(timestamp=Instant.parse("2026-12-24T11:00:00Z").toEpochMilli())
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,moved))
        assertEquals(origin,tree.originNamed("Synthetic transaction").id)
        assertEquals("2026-12-24",tree.calendarDay(tree.mirrors().single()))
    }

    @Test fun removedOrCorruptIndexPageStopsBeforeNewOrigins() {
        val tree=FakeTree()
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        val page=tree.origins().first { it.note.contains("PH_SYNC_INDEX_V2|") && it.note.contains("|page|") }
        tree.nodes.remove(page.id)
        val writes=tree.writes
        assertTrue(runCatching { WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event)) }.isFailure)
        assertEquals(writes,tree.writes)
    }

    @Test fun finishedSessionHasTwoNativeTimesAndOpenSessionDoesNotInventEnd() {
        val tree=FakeTree()
        val started=Instant.parse("2026-12-23T22:59:07Z").toEpochMilli()
        val finished=Instant.parse("2026-12-24T01:15:12Z").toEpochMilli()
        val session=SyncEntry(SyncModule.TIMER,"session","session","Synthetic session",started,endTimestamp=finished)
        val open=SyncEntry(SyncModule.TIMER,"session","open","Unfinished session",started)
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(session,open))
        val completed=tree.originNamed("Synthetic session")
        assertEquals(2,Regex("<time ").findAll(completed.name).count())
        assertTrue(completed.name.contains("startDay=\"23\" startHour=\"23\" startMinute=\"59\""))
        assertTrue(completed.name.contains("startDay=\"24\" startHour=\"2\" startMinute=\"15\""))
        assertTrue(completed.note.contains("Exact end:</b> 02:15:12"))
        assertEquals(1,Regex("<time ").findAll(tree.originNamed("Unfinished session").name).count())
        assertEquals(setOf("2026-12-23","2026-12-24"),tree.mirrors().filter { it.mirrorOrigin==completed.id }.map { tree.calendarDay(it) }.toSet())
        assertEquals(1,tree.mirrors().count { it.mirrorOrigin==tree.originNamed("Unfinished session").id })
    }

    @Test fun changeDateMoveMirrorAndPreserveOriginOnRemoval() {
        val tree=FakeTree()
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,event))
        val id=tree.originNamed("Synthetic transaction").id
        val moved=event.copy(timestamp=Instant.parse("2026-12-24T11:00:00Z").toEpochMilli(),title="Updated transaction")
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person,moved))
        assertEquals(id,tree.originNamed("Updated transaction").id)
        assertEquals("2026-12-24",tree.calendarDay(tree.mirrors().single()))
        WorkflowyTreeSync(tree,"profile",zone).reconcile(listOf(person))
        assertTrue(tree.mirrors().isEmpty())
        assertTrue(tree.nodes.getValue(id).name.startsWith("Removed from PH"))
        assertFalse(tree.nodes.getValue(id).note.contains("12 DKK"))
    }
}
