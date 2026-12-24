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
        override fun children(parent: String)=nodes.values.filter { parents[it.id]==parent }
        private fun id()="00000000-0000-0000-0000-%012x".format(nodes.size + writes + 1)
        override fun create(parent: String,name: String,note: String): WorkflowyProjectionNode {
            writes++
            val node=WorkflowyProjectionNode(id(),name,note,null)
            nodes[node.id]=node; parents[node.id]=parent
            return node
        }
        override fun update(id: String,name: String,note: String) { writes++; nodes[id]=nodes.getValue(id).copy(name=name,note=note) }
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
        val root=tree.children("None").single()
        assertEquals(setOf("People","Timer","Places","Finance","Sex"),tree.children(root.id).map { it.name }.toSet())
        val original=tree.originNamed("Synthetic transaction")
        val p=tree.originNamed("Synthetic person")
        assertTrue(original.note.contains(p.id.takeLast(12)))
        assertTrue(original.note.contains("Timestamp: 2026-12-23T10:00:00+01:00"))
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
