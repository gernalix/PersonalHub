package com.gernalix.personalhub.workflowysync

import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyRecoveryTest {
    private val date = "2026-12-23"

    @Test fun v1OriginsAndCalendarMirrorKeepIdsWithNoVisibleMetadata() {
        val tree = FakeTree()
        fun marker(key: String) = "PH_SYNC_V1|${syncHash("profile")}|${syncHash(key)}|"
        fun container(parent: String, key: String, name: String, note: String = "") =
            tree.create(parent, name, marker(key) + "container" + note)
        val root = container("None","root","PersonalHub #ph","\nUser note")
        val people = container(root.id,"module/people","People")
        val directory = container(people.id,"group/people/person","Directory")
        val p = tree.create(directory.id,"Synthetic person #ph #people",marker(person.key)+"day=|hash="+syncHash("old")+"|synced")
        val finance = container(root.id,"module/finance","Finance")
        val transactions = container(finance.id,"group/finance/transaction","Transactions")
        val e = tree.create(transactions.id,"10:00:00 · Synthetic transaction",marker(event.key)+"day=$date|hash="+syncHash("old")+"|synced\nKeep this")
        val day = container(date,"calendar/$date","PersonalHub #ph")
        val dayFinance = container(day.id,"calendar/$date/finance","Finance")
        val mirror = tree.mirror(e.id,dayFinance.id)
        val child = tree.create(e.id,"User child","Keep")
        val ids = tree.sync(person, event)
        assertEquals(root.id, tree.roots().single().id)
        assertTrue(tree.nodes.getValue(root.id).note.startsWith("User note\n"))
        assertEquals(p.id, ids[person.key])
        assertEquals(e.id, ids[event.key])
        assertEquals(mirror, tree.timeline(date).single().id)
        assertEquals(child, tree.nodes[child.id])
        assertEquals("Keep this", tree.nodes.getValue(e.id).note)
        assertTrue(tree.originals().none { it.note.contains("PH_SYNC_") })
        tree.noChanges(person, event)
    }

    /** Original V2 wire format, with one generated note, one manual suffix, an
     * unrelated sibling and a multi-page manifest. There is no new remote metadata. */
    private fun seedV2(tree: FakeTree, prefixTime: String = ""): Map<String, String> {
        val prefix = "PH_SYNC_INDEX_V2|${syncHash("profile")}|"
        val anchor = tree.create("None", WorkflowySyncIndex.NAME, "")
        val records = mutableListOf<String>()
        val ids = mutableMapOf<String, String>()
        fun original(parent: String, key: String, name: String, date: String = "", note: String = ""): String {
            val node = tree.create(parent, name, if (note.isBlank()) "" else note + "\nPersonal text")
            val digest = if (note.isBlank()) "" else syncHash("$name\u0000$note\u0000$date")
            records += listOf(syncHash(key), node.id, parent, date, digest, if (note.isBlank()) "C" else "S").joinToString(",")
            ids[key] = node.id
            return node.id
        }
        val root = original("None", "root", "PersonalHub #ph")
        val section = original(root, "module/finance", "Finance")
        val group = original(section, "group/finance/transaction", "Transactions")
        val old = original(group, event.key, prefixTime + "<b>Previous entry</b> #ph #finance", date, "Generated part")
        val calendar = original(date, "calendar/$date", "PersonalHub #ph")
        val nested = original(calendar, "calendar/$date/finance", "Finance")
        ids["location"] = tree.mirror(old, nested)
        ids["manual"] = tree.create(nested, "Manual sibling", "Keep").id
        val pages = records.groupBy { it.first() }.map { (bucket, rows) ->
            val payload = rows.joinToString(";")
            tree.create(anchor.id, "Index $bucket-1", prefix + "page|$bucket|0|${syncHash(payload)}|$payload").id
        }
        tree.update(anchor.id, anchor.name, prefix + "index|$root|${pages.joinToString(",")}")
        ids["anchor"] = anchor.id
        return ids
    }

    @Test fun v2NativeTimeLocalisationIsSafeButEditedAttributesAreProtected() {
        val label = "Wed, Dec 23, 2026 at 09:05"
        val tag = """<time startYear="2026" startMonth="12" startDay="23" startHour="9" startMinute="5">$label</time> """
        for (edited in listOf(false, true)) {
            val tree = FakeTree()
            val id = seedV2(tree, tag).getValue(event.key)
            val original = tree.nodes.getValue(id)
            val localised = original.name.replace(label, "23 Dec 09:05")
            val changed = if (edited) localised.replace("startDay=\"23\"", "startDay=\"24\"") else localised
            tree.update(id, changed, original.note)
            if (edited) {
                assertEquals(MANUAL_CHANGE, runCatching { tree.sync(event) }.exceptionOrNull()?.message)
                assertEquals(changed, tree.nodes.getValue(id).name)
                assertEquals(original.note, tree.nodes.getValue(id).note)
            } else {
                assertEquals(id, tree.sync(event)[event.key])
                assertEquals("Personal text", tree.nodes.getValue(id).note)
                tree.noChanges(event)
            }
        }
    }

    @Test fun v2BootstrapOnlyReadsOldIndexAndStripsTheVerifiedNotePrefix() {
        val tree = FakeTree()
        val old = seedV2(tree)
        val anchor = old.getValue("anchor")
        val pages = tree.children(anchor)
        val ids = tree.sync(person, event)
        val original = ids.getValue(event.key)
        assertEquals(old[event.key], original)
        assertEquals(old["root"], tree.roots().single().id)
        assertEquals(old["location"], tree.timeline(date).single().id)
        assertEquals("Personal text", tree.nodes.getValue(original).note)
        assertEquals("Keep", tree.nodes.getValue(old.getValue("manual")).note)
        assertEquals(old["calendar/$date/finance"], tree.parents[old.getValue("manual")])
        assertEquals(pages, tree.children(anchor))
        assertTrue(tree.journal.rows.values.none { "Personal text" in it || "Synthetic transaction" in it })
        tree.noChanges(person, event)
    }

    @Test fun reinstallAfterV2MovesUsesTheExistingArchiveAndCalendarLocations() {
        val tree = FakeTree()
        val old = seedV2(tree)
        tree.move(old.getValue("manual"), "unrelated", 0)
        val before = tree.sync(person, event)
        val previous = tree.nodes.toMap()
        val writes = tree.writes
        assertEquals(1, tree.originals().count { it.completed && it.name == "Archive" })
        tree.journal = MemoryJournal()
        assertEquals(before, tree.sync(person, event))
        assertEquals(previous, tree.nodes)
        assertEquals(writes, tree.writes)
        assertEquals(old["location"], tree.timeline(date).single().id)
        tree.noChanges(person, event)
    }

    @Test fun completedV2TransferReopensOnlyItsDeclaredPageWithoutReactivatingOldWriters() {
        for (case in listOf("valid", "absent", "open", "unbound", "foreign", "changed", "extra", "renamed")) {
            val tree = FakeTree()
            val old = seedV2(tree)
            tree.move(old.getValue("manual"), "unrelated", 0)
            val before = tree.sync(person, event)
            val anchor = old.getValue("anchor")
            val pages = tree.children(anchor)
            val tail = pages.last()
            val parent = pages[pages.lastIndex - 1].id
            if (case != "open") tree.complete(anchor)
            tree.move(tail.id, if (case == "absent") "unrelated" else parent, 0)
            when (case) {
                "unbound" -> tree.update(old.getValue("root"), "PersonalHub", homeLink("other"))
                "foreign" -> tree.update(tail.id, tail.name, tail.note.replace(syncHash("profile"), syncHash("other")))
                "changed" -> tree.update(tail.id, tail.name, tail.note + "changed")
                "extra" -> tree.create(parent, "My own note", "")
                "renamed" -> tree.update(tail.id, "My own page", tail.note)
            }
            val writes = tree.writes
            val snapshot = tree.nodes.toMap()
            tree.journal = MemoryJournal()
            if (case == "valid") {
                assertEquals(before, tree.sync(person, event))
                assertEquals(old["location"], tree.timeline(date).single().id)
                tree.noChanges(person, event)
            } else {
                assertEquals(case, INVALID_INDEX, runCatching { tree.sync(person, event) }.exceptionOrNull()?.message)
                assertTrue(case, tree.journal.rows.isEmpty())
            }
            assertEquals(case, snapshot, tree.nodes)
            assertEquals(case, writes, tree.writes)
            assertEquals(case, pages.dropLast(1), tree.children(anchor))
        }
    }

    @Test fun databaseLossImmediatelyAfterCreatingAnOriginalKeepsItsId() {
        val tree = FakeTree()
        tree.sync()
        tree.failAt = tree.writes + 1
        assertTrue(runCatching { tree.sync(person) }.isFailure)
        val original = tree.originals().single { it.note == appLink("profile", person.ref) }
        tree.journal = MemoryJournal()
        assertEquals(original.id, tree.sync(person).getValue(person.key))
        assertTrue(tree.nodes.getValue(original.id).note.isEmpty())
        assertEquals(1, tree.children(original.id).count { it.name == appLink("profile", person.ref) })
        tree.noChanges(person)
    }

    @Test fun removedOrCorruptIndexPageStopsBeforeNewOrigins() {
        val tree = FakeTree()
        val old = seedV2(tree)
        val page = tree.children(old.getValue("anchor")).first()
        tree.update(page.id, page.name, page.note + "corruption")
        val writes = tree.writes
        assertEquals(INVALID_INDEX, runCatching { tree.sync(person, event) }.exceptionOrNull()?.message)
        assertEquals(writes, tree.writes)
        val local = FakeTree()
        local.sync(person)
        local.journal.rows.remove("b")
        val before = local.writes
        assertEquals(INVALID_INDEX, runCatching { local.sync(person) }.exceptionOrNull()?.message)
        assertEquals(before, local.writes)
    }

    @Test fun unrecognizedEditsInOldTreeStayUntouched() {
        val tree = FakeTree()
        val old = seedV2(tree)
        val original = old.getValue(event.key)
        tree.update(original, "My new heading", "My handwritten text")
        assertEquals(MANUAL_CHANGE, runCatching { tree.sync(person,event) }.exceptionOrNull()?.message)
        assertEquals("My new heading", tree.title(original))
        assertEquals("My handwritten text", tree.nodes.getValue(original).note)
    }

    @Test fun everyLostPostResponseIncludingIdenticalTitlesIsRecoverable() {
        val twin = person.copy(id = "twin")
        val rows = arrayOf(person, twin, event, initiative)
        val reference = FakeTree().also { it.sync(*rows) }
        for (number in 1..reference.writes) {
            val tree = FakeTree().apply { failAt = number }
            assertTrue("expected interruption $number", runCatching { tree.sync(*rows) }.isFailure)
            val ids = tree.sync(*rows)
            assertNotEquals(ids[person.key], ids[twin.key])
            assertEquals("write $number", reference.nodes.size, tree.nodes.size)
            assertEquals(1, tree.roots().size)
            assertEquals(4, tree.mirrors().size)
            tree.noChanges(*rows)
        }
    }

    @Test fun offlineBeforePostAndInterruptedMirrorMoveOrRemovalCanResume() {
        val tree = FakeTree().apply { beforePost = true }
        assertTrue(runCatching { tree.sync(person, event) }.isFailure)
        val ids = tree.sync(person, event)
        val first = tree.timeline(date).single()
        val moved = event.copy(timestamp = event.timestamp!! + 86_400_000)
        tree.failAction = "move"
        assertTrue(runCatching { tree.sync(person, moved) }.isFailure)
        assertEquals(ids, tree.sync(person, moved))
        assertEquals(first.id, tree.timeline("2026-12-24").single().id)
        assertTrue(tree.timeline(date).isEmpty())
        tree.failAction = "delete"
        assertTrue(runCatching { tree.sync(person) }.isFailure)
        tree.sync(person)
        assertTrue(tree.mirrors().isEmpty())
        tree.noChanges(person)
    }

    @Test fun lostUpdateThenNewEditAndLostArchiveAcknowledgement() {
        val tree = FakeTree()
        val ids = tree.sync(person, event)
        tree.failAction = "update"
        assertTrue(runCatching { tree.sync(person, event.copy(title = "Revised")) }.isFailure)
        val later = event.copy(title = "Updated", timestamp = event.timestamp!! + 86_400_000)
        assertEquals(ids, tree.sync(person, later))
        assertTrue(tree.title(ids.getValue(event.key)).contains("Updated"))
        tree.failAction = "complete"
        assertTrue(runCatching { tree.sync(person) }.isFailure)
        tree.sync(person)
        tree.noChanges(person)
    }

    @Test fun cleanReinstallAndRestoreOfEarlierDatabaseRebuildFromFunctionalLinks() {
        val tree = FakeTree()
        tree.sync(person)
        val earlier = tree.journal.rows.toMap()
        val before = tree.sync(person, event, initiative)
        val all = tree.nodes.keys.toSet()
        val writes = tree.writes
        tree.journal = MemoryJournal().apply { rows.putAll(earlier) }
        assertEquals(before, tree.sync(person, event, initiative, inspect = true))
        assertEquals(all, tree.nodes.keys)
        tree.journal = MemoryJournal()
        assertEquals(before, tree.sync(person, event, initiative))
        assertEquals(all, tree.nodes.keys)
        assertEquals(writes, tree.writes)
        tree.noChanges(person, event, initiative)
        tree.sync(person, initiative)
        assertTrue(tree.mirrors().none { it.mirrorOrigin == before[event.key] })
    }

    @Test fun profilesUseIndependentJournalsEvenForIdenticalIdsAndTitles() {
        val tree = FakeTree()
        val first = tree.sync(person, event)
        val firstJournal = tree.journal
        val writes = tree.writes
        assertTrue(runCatching { tree.sync(person, profile = "second") }.isFailure)
        assertEquals(writes, tree.writes)
        tree.journal = MemoryJournal()
        val second = tree.sync(person, event, profile = "second")
        assertTrue(first.values.intersect(second.values.toSet()).isEmpty())
        assertEquals(2, tree.roots().size)
        assertEquals(2, tree.children(date).size)
        tree.journal = firstJournal
        tree.noChanges(person, event)
    }

    @Test fun functionalRoutesCheckProfileActionAndAllowedTypes() {
        for ((module, kinds) in collections) for (kind in kinds.keys) {
            val ref = HubEntityRef(module.host, kind, "synthetic a/b")
            val uri = scopedUri("first", ref)
            val target = HubDeepLinkContract.EntityTarget(ref)
            assertEquals(ref, recoverRef(appLink("first", ref), "first"))
            assertNull(recoverRef(appLink("first", ref), "second"))
            assertTrue(workflowyEntryAllowed(uri, target, "first"))
            assertFalse(workflowyEntryAllowed(uri, target, "second"))
            assertFalse(workflowyEntryAllowed(uri, target.copy(action = "edit"), "first"))
            assertFalse(workflowyEntryAllowed(uri.buildUpon().appendQueryParameter("profile", syncHash("first")).build(), target, "first"))
        }
        for (ref in listOf(HubEntityRef("hub","workflowy","not-a-day"), HubEntityRef("other","person","a"))) {
            assertFalse(workflowyEntryAllowed(scopedUri("first",ref), HubDeepLinkContract.EntityTarget(ref), "first"))
        }
    }

    @Test fun indexedViewsRequireAnExactScopedEventInTheActiveProjection() {
        val visit = SyncEntry(SyncModule.PLACES, "visit", "v", "CHECK_IN", initiative.timestamp)
        for (entry in listOf(initiative, visit)) {
            val lookup = requireNotNull(IndexedEvent.forEntry(entry))
            val twin = entry.copy(id = "twin")
            val target = HubDeepLinkContract.EntityTarget(lookup.ref)
            val uri = scopedUri("first", target.ref)
            assertTrue(workflowyEntryAllowed(uri, target, "first"))
            assertFalse(workflowyEntryAllowed(uri, target, "second"))
            assertFalse(workflowyEntryAllowed(uri, target.copy(action = "edit"), "first"))
            assertFalse(workflowyEntryAllowed(uri.buildUpon().appendQueryParameter("profile", syncHash("first")).build(), target, "first"))
            assertEquals(lookup, IndexedEvent.parse(requireNotNull(recoverRef(appLink("first", lookup.ref), "first"))))
            assertNull(recoverRef(appLink("first", lookup.ref), "second"))
            assertEquals(entry, lookup.resolve(listOf(twin, person, entry)))
            assertNull(lookup.resolve(listOf(twin, person)))
            assertNull(lookup.resolve(listOf(entry, entry)))
            assertNull(lookup.copy(kind = "other").resolve(listOf(entry)))
        }
        assertNull(IndexedEvent.forEntry(person))
        for (path in listOf("person-" + syncHash(person.key), "initiative-invalid", "visit-" + "0".repeat(65))) {
            val ref = HubEntityRef("hub", "workflowy", path)
            assertFalse(workflowyEntryAllowed(scopedUri("first", ref), HubDeepLinkContract.EntityTarget(ref), "first"))
        }
    }

    @Test fun indexedLinksUpgradeInPlaceEvenWhenTheUpdateResponseIsLost() {
        val tree = FakeTree()
        val visit = SyncEntry(SyncModule.PLACES, "visit", "v", "CHECK_IN", initiative.timestamp, related = listOf(place.key))
        val rows = arrayOf(person, place, initiative, visit)
        val ids = tree.sync(*rows)
        val links = listOf(initiative, visit).associateWith { entry ->
            val link = tree.children(ids.getValue(entry.key)).single { it.name == appLink("profile", entry.ref) }
            val indexed = requireNotNull(IndexedEvent.forEntry(entry))
            tree.update(link.id, appLink("profile", indexed.ref), "")
            link.id
        }
        val all = tree.nodes.keys.toSet()
        val before = tree.writes
        tree.journal = MemoryJournal()
        tree.failAction = "update"
        assertTrue(runCatching { tree.sync(*rows) }.isFailure)
        assertEquals(ids, tree.sync(*rows))
        assertEquals(before + links.size, tree.writes)
        assertEquals(all, tree.nodes.keys)
        links.forEach { (entry, id) -> assertEquals(appLink("profile", entry.ref), tree.title(id)) }
        tree.noChanges(*rows)
    }

    @Test fun competingIndexedLinksDoNotReassignAnExistingEvent() {
        val tree = FakeTree()
        val id = tree.sync(person, initiative).getValue(initiative.key)
        val other = requireNotNull(IndexedEvent.forEntry(initiative.copy(id = "different")))
        tree.create(id, appLink("profile", other.ref), "")
        val before = tree.nodes.toMap()
        tree.journal = MemoryJournal()
        assertEquals(MANUAL_CHANGE, runCatching { tree.sync(person, initiative) }.exceptionOrNull()?.message)
        assertEquals(before, tree.nodes)
    }
}
