package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.core.hubcontext.WorkflowyLinkPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyTreeSyncTest {
    private val firstDay = "2026-12-23"
    private val nextDay = "2026-12-24"

    @Test fun incrementalUpgradeReusesAnExactContactPairOutsideTheOldIndex() {
        val tree = FakeTree()
        val other = person.copy(id = "other", title = "Other")
        val ids = tree.sync(person, other)
        val source = ids.getValue(person.key)
        val target = ids.getValue(other.key)
        val details = tree.create(source, "Contact details", "").id
        val url = WorkflowyLinkPolicy.deepLink(target)
        val link = tree.create(details, "Contact · <a href=\"$url\">Other</a>", "").id
        val section = tree.create(target, "People", "").id
        val back = tree.mirror(source, section)
        val manual = tree.mirror(source, "unrelated")
        val note = tree.create(details, "My note", "").id
        val existing = tree.nodes.keys.toSet()
        val linked = person.copy(related = listOf(other.key))
        assertEquals(ids, tree.sync(linked, other))
        assertEquals(existing, tree.nodes.keys)
        assertEquals(back, tree.children(section).single().id)
        tree.noChanges(linked, other)
        val renamed = other.copy(title = "Renamed")
        assertEquals(ids, tree.sync(linked, renamed))
        assertTrue(tree.title(link).contains(">Renamed</a>"))
        tree.sync(person, renamed)
        assertEquals(listOf(note), tree.children(details).map { it.id })
        assertEquals(listOf(manual), tree.mirrors().map { it.id })
        tree.noChanges(person, renamed)
    }

    @Test fun matchingSectionTitlesWithoutThePairDoNotClaimUserContent() {
        val tree = FakeTree()
        val other = person.copy(id = "other", title = "Other")
        val ids = tree.sync(person, other)
        val section = tree.create(ids.getValue(other.key), "People", "").id
        val manual = tree.mirror(ids.getValue(person.key), section)
        val linked = person.copy(related = listOf(other.key))
        tree.sync(linked, other)
        tree.sync(person, other)
        assertEquals(manual, tree.children(section).single().id)
        assertEquals(listOf(manual), tree.mirrors().map { it.id })
        assertEquals("People", tree.title(section))
    }

    @Test fun initialTreeAndCalendarMirrorAreIdempotent() {
        val tree = FakeTree()
        val progress = mutableListOf<Pair<Int, Int>>()
        val ids = WorkflowyTreeSync(tree, "profile", zone).reconcile(listOf(person, event)) { done, total ->
            progress.add(done to total)
        }
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)
        val root = tree.roots().single()
        assertEquals(setOf("People","Timer","Places","Finance","Sex"), tree.children(root.id).map { it.name }.toSet())
        assertEquals(homeLink("profile"), root.note)
        val original = ids.getValue(event.key)
        val owner = ids.getValue(person.key)
        assertTrue(tree.title(owner).contains("#friend"))
        assertTrue(tree.title(original).startsWith("<b>10:00</b> · Synthetic transaction"))
        assertTrue(tree.children(original).any { it.name.contains(WorkflowyLinkPolicy.deepLink(owner)) })
        assertTrue(tree.children(original).any { it.name.startsWith("<time ") && it.name.contains("View day") })
        assertTrue(tree.children(original).any { it.name == appLink("profile", event.ref) })
        assertTrue(tree.originals().none { it.name.contains("#ph") || "PH_SYNC_" in it.note })
        assertEquals(2, tree.mirrors().size)
        assertTrue(tree.mirrors().all { it.mirrorOrigin == original })
        assertEquals(original, tree.timeline(firstDay).single().mirrorOrigin)
        val transactions = tree.children(owner).single { it.name == "Transactions" }
        assertEquals(original, tree.children(transactions.id).single().mirrorOrigin)
        tree.noChanges(person, event)
        tree.reads.clear()
        tree.sync(person, event)
        assertFalse(tree.reads.contains(original))
        assertFalse(tree.reads.contains(transactions.id))
    }

    @Test fun indexedAndNativeDaysAreReusedAndLinked() {
        for (indexed in listOf(false, true)) {
            val tree = FakeTree()
            val day = tree.nativeDay(firstDay)
            val root = tree.create(day, "My notes", "Keep")
            val ids = WorkflowyTreeSync(tree, "profile", zone) { if (indexed) day else it }.reconcile(listOf(person, event))
            assertEquals(root.id, tree.children(day).first().id)
            assertEquals(day, tree.parents[tree.calendar(firstDay)])
            assertTrue(tree.children(firstDay).isEmpty())
            assertTrue(tree.children(ids.getValue(event.key)).any { it.name.contains(WorkflowyLinkPolicy.deepLink(day)) })
            tree.noChanges(person, event)
        }
    }

    @Test fun renameHomonymsAndChangingBothTargetsKeepStableOriginalsAndRetireOldLocations() {
        val tree = FakeTree()
        val other = person.copy(id = "other")
        val bill = event.copy(related = listOf(person.key, place.key))
        val ids = tree.sync(person, other, place, bill, initiative)
        val owner = ids.getValue(person.key)
        val target = ids.getValue(place.key)
        val link = WorkflowyLinkPolicy.deepLink(owner)
        val original = ids.getValue(initiative.key)
        val title = tree.title(original)
        assertEquals("<b>02:51</b> · I contacted <a href=\"$link\">Synthetic person</a>", title)
        assertTrue(tree.children(ids.getValue(other.key)).none { it.name == "Initiatives" })
        val renamed = person.copy(title = "Other & name")
        val cafe = place.copy(title = "Another cafe")
        val newIds = tree.sync(renamed, other, cafe, bill, initiative)
        assertEquals(ids, newIds)
        assertTrue(tree.title(original).contains("$link\">Other &amp; name"))
        val lines = tree.children(ids.getValue(bill.key))
        assertTrue(lines.any { it.name.contains("Another cafe") && it.name.contains(target.takeLast(12)) && it.name.contains("Other &amp; name") })
        val changed = bill.copy(related = listOf(other.key))
        tree.sync(renamed, other, cafe, changed, initiative)
        assertTrue(tree.children(owner).none { it.name == "Transactions" })
        assertTrue(tree.children(target).none { it.name == "Transactions" })
        val section = tree.children(ids.getValue(other.key)).single { it.name == "Transactions" }
        assertEquals(ids.getValue(bill.key), tree.children(section.id).single().mirrorOrigin)
        assertEquals(2, tree.mirrors().count { it.mirrorOrigin == ids.getValue(bill.key) })
        tree.noChanges(renamed, other, cafe, changed, initiative)
    }

    @Test fun removingJustOneLinkRetiresOnlyThatMirrorEvenAfterALostDeleteResponse() {
        for (loseResponse in listOf(false, true)) {
            val tree = FakeTree()
            val bill = event.copy(related = listOf(person.key, place.key))
            val ids = tree.sync(person, place, bill)
            val original = ids.getValue(bill.key)
            val calendar = tree.timeline(firstDay).single().id
            fun section(owner: String) = tree.children(ids.getValue(owner)).single { it.name == "Transactions" }.id
            val obsolete = section(person.key)
            val retired = tree.children(obsolete).single().id
            val retained = tree.children(section(place.key)).single().id
            val manual = tree.mirror(original, "unrelated")
            val sameTitle = tree.title(original)
            val changed = bill.copy(related = listOf(place.key))
            if (loseResponse) {
                tree.failAction = "delete"
                assertTrue(runCatching { tree.sync(person, place, changed) }.isFailure)
            }
            assertEquals(ids, tree.sync(person, place, changed))
            assertEquals(sameTitle, tree.title(original))
            assertEquals(calendar, tree.timeline(firstDay).single().id)
            assertEquals(retained, tree.children(section(place.key)).single().id)
            assertFalse(tree.nodes.containsKey(retired))
            assertTrue(tree.children(ids.getValue(person.key)).none { it.id == obsolete })
            assertEquals("unrelated", tree.parents[manual])
            assertEquals(setOf(calendar, retained, manual), tree.mirrors().map { it.id }.toSet())
            tree.noChanges(person, place, changed)
        }
    }

    @Test fun crossModuleCalendarUsesInstantsAndMovesTheSameLocationsAfterRetroactiveEdits() {
        val tree = FakeTree()
        val visit = SyncEntry(SyncModule.PLACES, "visit", "v", "CHECK_IN", event.timestamp!! - 1, related = listOf(place.key))
        val same = initiative.copy(timestamp = event.timestamp)
        val ids = tree.sync(person, place, same, event, visit)
        val original = ids.getValue(visit.key)
        val first = tree.timeline(firstDay)
        assertEquals(listOf(original, ids[event.key], ids[same.key]), first.map { it.mirrorOrigin })
        val revised = visit.copy(timestamp = event.timestamp + 100)
        tree.sync(person, place, same, event, revised)
        assertEquals(first.map { it.id }.drop(1) + first.first().id, tree.timeline(firstDay).map { it.id })
        val moved = revised.copy(timestamp = Instant.parse("2026-12-24T11:00:00Z").toEpochMilli())
        tree.sync(person, place, same, event, moved)
        assertEquals(first.first().id, tree.timeline(nextDay).single().id)
        assertEquals(original, tree.timeline(nextDay).single().mirrorOrigin)
        assertTrue(tree.timeline(firstDay).none { it.mirrorOrigin == original })
        tree.noChanges(person, place, same, event, moved)
    }

    @Test fun endDatesExactClocksAndOpenSessionsDoNotInventEndOrCreateIntermediateDays() {
        val tree = FakeTree()
        val started = Instant.parse("2026-12-23T22:59:07Z").toEpochMilli()
        val finished = Instant.parse("2026-12-24T01:15:12Z").toEpochMilli()
        val session = SyncEntry(SyncModule.TIMER,"session","s","Reading",started,endTimestamp = finished)
        val open = SyncEntry(SyncModule.TIMER,"session","open","Writing",started, expectedEnd = finished)
        val ids = tree.sync(session, open)
        val completed = ids.getValue(session.key)
        assertEquals("<b>23 Dec 23:59 → 24 Dec 02:15</b> · Reading · 2h 16m", tree.title(completed))
        val dates = tree.children(completed).filter { it.name.startsWith("<time ") }
        assertEquals(2, dates.size)
        assertTrue(dates.first().name.contains("23:59:07") && dates.last().name.contains("02:15:12"))
        val active = ids.getValue(open.key)
        assertTrue(tree.title(active).contains("In progress"))
        assertFalse(tree.title(active).contains("02:15"))
        assertTrue(tree.children(active).any { it.name.contains("Expected end · 24 Dec 02:15") })
        assertEquals(1, tree.mirrors().count { it.mirrorOrigin == active })
        assertEquals(setOf(firstDay, nextDay), session.days(zone))
        assertEquals(2, tree.mirrors().count { it.mirrorOrigin == completed })
        val long = session.copy(endTimestamp = finished + 86400000 * 5L)
        assertEquals(setOf(firstDay, "2026-12-29"), long.days(zone))
        tree.sync(long, open)
        assertEquals(2, tree.mirrors().count { it.mirrorOrigin == completed })
        tree.noChanges(long, open)
    }

    @Test fun removedRecordKeepsIdentityWithoutObsoleteMirrorsOrOldDetailsAndCanReturn() {
        val tree = FakeTree()
        val ids = tree.sync(person, event)
        val id = ids.getValue(event.key)
        tree.sync(person)
        assertTrue(tree.mirrors().isEmpty())
        assertEquals(REMOVED, tree.title(id))
        assertTrue(tree.children(id).isEmpty())
        assertTrue(tree.originals().none { "Test account" in it.name })
        assertTrue(tree.nodes.getValue(tree.parents.getValue(id)).completed)
        tree.noChanges(person)
        assertEquals(ids, tree.sync(person, event))
        assertEquals(2, tree.mirrors().size)
        tree.noChanges(person, event)
    }

    @Test fun manualChildNoteMirrorAndUnrelatedSiblingSurviveChanges() {
        val tree = FakeTree()
        val ids = tree.sync(person, event)
        val id = ids.getValue(event.key)
        val child = tree.create(id, "User child", "Keep")
        val section = tree.children(ids.getValue(person.key)).single { it.name == "Transactions" }
        val added = tree.create(section.id, "Personal notes", "Keep too")
        val manual = tree.mirror(id, "unrelated")
        tree.update(id, tree.title(id), "Personal note")
        tree.sync(person, event.copy(related = emptyList()))
        assertEquals("Personal note", tree.nodes.getValue(id).note)
        assertEquals(child, tree.nodes[child.id])
        assertEquals(added, tree.nodes[added.id])
        assertEquals(ids[person.key], tree.parents[section.id])
        tree.sync(person)
        assertEquals("unrelated", tree.parents[manual])
        assertEquals(id, tree.parents[child.id])
        assertEquals("Personal note", tree.nodes.getValue(id).note)
        val p = ids.getValue(person.key)
        tree.update(p, "Personal change", "")
        assertEquals(MANUAL_CHANGE, runCatching { tree.sync(person) }.exceptionOrNull()?.message)
        assertEquals("Personal change", tree.title(p))
    }
}
