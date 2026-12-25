package com.gernalix.personalhub.workflowysync

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyPresentationTest {
    @Test fun daylightSavingUsesInstantsAndRetainsBothClocks() {
        for ((date, duration) in listOf("2027-03-28" to "1h", "2027-10-31" to "3h")) {
            fun at(time: String) = LocalDateTime.parse("${date}T$time").atZone(zone).toInstant().toEpochMilli()
            val entry = SyncEntry(SyncModule.TIMER,"session","s","Reading",at("01:30"),endTimestamp = at("03:30"))
            val rendered = WorkflowyPresentation(zone, "p", emptyMap(), emptyMap()).title(entry, null, null)
            assertEquals("<b>01:30–03:30</b> · Reading · $duration", rendered)
        }
        assertNull(elapsed(100L, 99L))
        assertEquals("35s", elapsed(100L, 35_100L))
        assertEquals("1h 45m", elapsed(0L, 6_300_000L))
        assertEquals("+1.234,50 DKK", money("1234.5".toBigDecimal(), "dkk"))
        assertEquals("−120 JPY", money("-120".toBigDecimal(), "JPY"))
    }

    @Test fun personPlaceVisitEncounterAndSessionLinksResolveInBothDirections() {
        val tree = FakeTree()
        val p = person.copy(related = listOf(place.key))
        val session = SyncEntry(SyncModule.TIMER, "session", "a", "Walk", event.timestamp)
        val visit = SyncEntry(SyncModule.PLACES, "visit", "v", "CHECK_OUT", event.timestamp, related = listOf(place.key))
        val encounter = SyncEntry(SyncModule.SEX, "encounter", "e", "Encounter", event.timestamp,
            listOf(SyncField("link", "Linked note", url = "https://workflowy.com/#/0000000000ff")),
            related = listOf(p.key, place.key, session.key), endTimestamp = event.timestamp!! + 100_000)
        val other = initiative.copy(title = "OTHER")
        val ids = tree.sync(p, place, session, visit, encounter, other)
        for (row in listOf(p, visit, encounter, other)) for (key in row.related) {
            val origin = ids.getValue(row.key)
            val target = ids.getValue(key)
            val names = tree.children(origin).flatMap { child ->
                listOf(child.name) + tree.children(child.id).map { it.name }
            } + tree.title(origin)
            assertTrue(names.any { it.contains("https://workflowy.com/#/${target.takeLast(12)}") })
            assertTrue(tree.children(target).any { section -> tree.children(section.id).any { it.mirrorOrigin == origin } })
        }
        assertTrue(tree.title(ids.getValue(visit.key)).contains("Check-out · <a"))
        assertTrue(tree.title(ids.getValue(other.key)).contains("</a> contacted me"))
        val id = ids.getValue(encounter.key)
        assertTrue(tree.title(id).contains("10:00–10:01"))
        assertTrue(tree.children(id).any { it.name.contains("0000000000ff\">Linked note</a>") })
        tree.noChanges(p, place, session, visit, encounter, other)
    }

    @Test fun noMachineTokensAndNoRawMarkupInGeneratedText() {
        val token = "12345678-9876-1234-9876-000000000000"
        val id = "b".repeat(64)
        val fields = listOf("Address · $token","Hash · $id","PH_SYNC_INDEX_V2|code","{\"key\":false}","content://contacts/1",
            "At · 2026-12-24T11:50:11Z", "Text <b> & \"quote\"")
        val row = person.copy(details = fields.mapIndexed { i, text -> SyncField(i.toString(), text) },
            tags = listOf("weekly run", "ph", id, token, "weekly run"))
        val result = WorkflowyPresentation(zone, "profile", emptyMap(), emptyMap()).render(row, emptyMap())
        assertEquals("Synthetic person #weekly_run", result.title)
        assertEquals(listOf("At · 24 Dec 2026 12:50", "Text &lt;b&gt; &amp; &quot;quote&quot;", appLink("profile",row.ref)),
            result.parts.map { it.title })
        assertNull(WorkflowyLabels.webHost("javascript:alert(1)"))
        assertNull(WorkflowyLabels.webHost("https://private:pass@example.org"))
        assertEquals("example.org", WorkflowyLabels.webHost("https://example.org/item"))
        assertEquals("24 Dec 2026 11:50", WorkflowyLabels.text("2026-12-24T11:50:11Z", ZoneOffset.UTC))
    }

    @Test fun proseKeepsWorkingLinksWithoutExposingPathsQueriesOrStorageKeys() {
        val url = "https://example.org/thread?id=1234&document=abcdef"
        val fields = listOf("rowid: 42", "contact_id · 9876", "Notes · Read $url before lunch", "Notes · $url",
            "Notes · https://private:password@example.org/", "Notes · https://workflowy.com/#/000000000001")
        val row = person.copy(details = fields.mapIndexed { i, text -> SyncField(i.toString(), text) })
        val link = "<a href=\"https://example.org/thread?id=1234&amp;document=abcdef\">example.org</a>"
        val output = WorkflowyPresentation(zone, "owner", emptyMap(), emptyMap()).render(row, emptyMap())
        assertEquals(listOf("Notes · Read $link before lunch", "Notes · $link",
            "Notes · <a href=\"https://workflowy.com/#/000000000001\">Linked note</a>",
            appLink("owner", row.ref)), output.parts.map { it.title })
        assertEquals("Project 12", WorkflowyLabels.text("Project 12 id=F5-485", zone))
    }

    @Test fun aLocalizedNativeDateDoesNotTriggerAWrite() {
        val tree = FakeTree()
        val ids = tree.sync(person, event)
        val date = tree.children(ids.getValue(event.key)).single { it.name.startsWith("<time ") }
        val relabelled = date.name.replace(Regex(">([^<]+)</time>"), ">Tomorrow</time>")
        assertNotEquals(date.name, relabelled)
        tree.update(date.id, relabelled, "A manual note")
        tree.noChanges(person, event)
        assertEquals("A manual note", tree.nodes.getValue(date.id).note)
        assertEquals(1, event.copy(timestamp = Instant.parse("2026-12-23T23:59:59Z").toEpochMilli()).days(zone).size)
    }

    @Test fun editorLinksOnlyMatchTheirExactBareDomainAndQueryValues() {
        val tree = FakeTree()
        val tx = event.copy(title = "−15,00 EUR · shop.example", details = listOf(
            SyncField("url", "example.org", url = "https://example.org/help?a=1&b=2")))
        val ids = tree.sync(tx)
        val id = ids.getValue(tx.key)
        val domain = """<a href="http://shop.example">shop.example</a>"""
        val changed = tree.title(id).replace("shop.example", domain)
        val field = tree.children(id).single { "a=1&amp;b=2" in it.name }
        val raw = field.name.replace("&amp;", "&")
        tree.update(id, changed, "")
        tree.update(field.id, raw, "")
        tree.noChanges(tx)
        assertEquals(changed, tree.title(id))
        assertEquals(raw, tree.title(field.id))
        assertNotEquals(titleHash(raw), titleHash(raw.replace("b=2", "b=3")))
        assertNotEquals(titleHash("A & B"), titleHash("A &amp; B"))
        for (different in listOf("other.example", "shop.example/path", "shop.example?redirect=1")) {
            val manual = changed.replace("http://shop.example", "http://$different")
            tree.update(id, manual, "")
            assertEquals(MANUAL_CHANGE, runCatching { tree.sync(tx, inspect = true) }.exceptionOrNull()?.message)
            assertEquals(manual, tree.title(id))
        }
    }

    @Test fun unknownSchemesNeverExposeOpaquePathsOrTurnIntoWebLinks() {
        val url = "https://example.org/thread?open=sample://target"
        val row = person.copy(details = listOf(SyncField("one", "Link · sample://opaque/id"),
            SyncField("two", "Read sample://nested/https://example.org/secret here"),
            SyncField("three", "Website · $url")))
        val body = WorkflowyPresentation(zone, "owner", emptyMap(), emptyMap()).render(row, emptyMap())
        assertEquals(listOf("Read here", "Website · <a href=\"$url\">example.org</a>", appLink("owner", row.ref)),
            body.parts.map { it.title })
    }

    @Test fun contactLoopsUseLinksWithoutCreatingRecursiveMirrors() {
        val tree = FakeTree()
        val a = person.copy(id = "a", related = listOf("people/person/b"))
        val b = person.copy(id = "b", related = listOf("people/person/c"))
        val c = person.copy(id = "c", related = listOf("people/person/a"))
        val ids = tree.sync(a, b, c)
        assertTrue(tree.mirrors().isEmpty())
        val back = tree.children(ids.getValue(b.key)).single { it.name == "People" }
        assertTrue(tree.children(back.id).single().name.contains(ids.getValue(a.key).takeLast(12)))
        tree.noChanges(a, b, c)
        val mutual = b.copy(related = listOf(a.key))
        tree.sync(a, mutual)
        assertTrue(tree.mirrors().isEmpty())
        assertTrue(tree.children(ids.getValue(a.key)).none { it.name == "People" })
        tree.noChanges(a, mutual)
    }
}
