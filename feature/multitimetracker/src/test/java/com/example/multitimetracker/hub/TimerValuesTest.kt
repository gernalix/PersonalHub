package com.example.multitimetracker.hub

import com.example.multitimetracker.model.*
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import org.junit.Assert.*
import org.junit.Test

class TimerValuesTest {
    @Test fun numericFieldsShareOnlyTheirOriginalDefinition() {
        val fields = eventValues("31","Sketches","3.0","NUMBER")
        val peers = eventValues("31","Sketches","3","NUMBER")
        val different = eventValues("95","Sketches","3","NUMBER")
        assertEquals(fields.last().key, peers.last().key)
        assertEquals("3.0",fields.last().label)
        assertNotEquals(fields.first().key, different.first().key)
        assertNotEquals(fields.last().key, different.last().key)
        assertEquals(fields[1].key, different[1].key)
        assertEquals(2,eventValues("1","Ready","","BOOLEAN").size)
        assertNotEquals(eventValues("1","Ready","false","BOOLEAN").last().key,
            eventValues("1","Ready","true","BOOLEAN").last().key)
    }

    @Test fun aLinkBelongsToTheActiveStepAndNeverToOtherSessionsWithTheSameTitle() {
        val active = HubEntityRef("timer", "session","live")
        val closed = active.copy(canonicalId="past")
        val step = TaskChainStep("Photo walk","https://studio.example.org/brief?key=private",setOf(10L))
        val chains = listOf(TaskChain(1,"First",listOf(step,step)),TaskChain(2,"Second",listOf(step)),
            TaskChain(3,"Archived",listOf(step),isDeleted=true))
        val index = HubValueBuilder().apply {
            for (row in listOf(active,closed)) record(HubValueRecord(row,step.name),listOf(HubValue("timer.activity",step.name)))
            addChains(chains, ActiveChainRun(1,0,9), mapOf(9L to active, 7L to closed), { "Link" }, mapOf(10L to "outdoors"))
        }.build()
        val link = requireNotNull(index.field(active,"link.resource"))
        assertEquals("studio.example.org/brief",link.label)
        assertEquals("studio.example.org",index.field(active,"link.domain")?.label)
        assertNull(index.field(closed,"link.resource"))
        assertEquals(setOf(active,chainRef(1),chainRef(2)),index.matches(link.key).map { it.ref }.toSet())
        assertEquals(4,index.matches(requireNotNull(index.field(active,"timer.activity")).key).size)
        assertTrue(index.repeated(index.field(chainRef(2),"tag")))
    }
}
