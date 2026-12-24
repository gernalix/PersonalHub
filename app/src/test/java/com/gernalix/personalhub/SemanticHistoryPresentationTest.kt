package com.gernalix.personalhub

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SemanticHistoryPresentationTest {
    @Test fun customFieldHistoryNamesTheFieldAndPersonWithoutTechnicalIdentity() {
        val value = event("custom", 1, "people", "people.field.updated", "field",
            """{"value":"old"}""", """{"value":"new"}""",
            """{"name":"Alice","field_title":"Signal"}""")
        val row = semanticHistoryRows(listOf(value)).single()
        assertEquals("Updated Signal for “Alice”", row.text.title)
        assertTrue(row.text.searchText.contains("old"))
        assertTrue(row.text.searchText.contains("new"))
        val definition = event("definition", 1, "people", "people.custom_field_definition.created", "custom_field_definition",
            null, """{"title":"Signal","owner_contact_id":null}""", """{"name":"Signal"}""")
        assertEquals("Created custom field “Signal”", semanticHistoryRows(listOf(definition)).single().text.title)
    }

    @Test fun undoSessionCaptionsDistinguishCancellingAStartFromResumingAStoppedSession() {
        for ((command, named, unnamed) in listOf(
            Triple("start", "Cancelled session start “Study”", "Cancelled session start"),
            Triple("start_chain", "Cancelled session start “Study”", "Cancelled session start"),
            Triple("start_random", "Cancelled session start “Study”", "Cancelled session start"),
            Triple("stop", "Resumed session “Study”", "Resumed session"),
            Triple("edit_metadata", "Undid session edit “Study”", "Undid session edit"),
            Triple("delete", "Restored deleted session “Study”", "Restored deleted session"),
        )) {
            for ((name, expected) in listOf("Study" to named, "" to unnamed)) {
                val owner = event("undo", 2, "timer", "timer.session.restored", "session",
                    """{"session":{"id":123}}""", """{"session":null}""",
                    """{"name":"$name","undone_command":"$command","runtime_state":"pending"}""")
                    .copy(actorSource = "hub_undo")
                val primitive = event("undo", 1, "timer", "timer.session.updated", "session",
                    """{"deleted_at_ms":null}""", """{"deleted_at_ms":123}""", """{"name":"$name"}""")
                    .copy(actorSource = "hub_undo")
                val row = semanticHistoryRows(listOf(primitive, owner)).single()
                assertEquals(owner, row.primaryEvent)
                assertEquals(expected, row.text.title)
                assertFalse(row.text.searchText.contains("123"))
                assertFalse(row.text.searchText.contains("runtime_state"))
            }
        }
    }

    @Test fun chainDefinitionCaptionsStayReadableWithoutExposingSnapshotData() {
        for ((action, title) in listOf("definition_created" to "Created", "edited" to "Updated", "definition_deleted" to "Deleted", "definition_restored" to "Restored", "definition_undone" to "Undid chain change")) {
            val item = event("definition", 1, "timer", "timer.chain.$action", "chain", """{"chains":[]}""", """{"chains":[]}""", """{"name":"Study"}""")
            val text = semanticHistoryRows(listOf(item)).single().text
            val expected = if (action == "definition_undone") "$title “Study”" else "$title chain “Study”"
            assertEquals(expected, text.title)
            assertFalse(text.searchText.contains("chains"))
        }
    }

    @Test fun aCompletionCommittedDuringAScanOffersUndoOnlyInItsOwnRange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "timer-feedback-${java.util.UUID.randomUUID()}.db"
        val database = PersonalHubDatabase.openTemporary(context, name)
        try {
            val db = database.openHelper.writableDatabase
            fun highWatermark() = db.query("SELECT COALESCE(MAX(rowid),0) FROM mutation_events").use {
                check(it.moveToFirst())
                it.getLong(0)
            }
            val start = highWatermark()
            val draft = MutationEventDraft(
                transactionId = "timer-feedback", module = "timer", eventType = "timer.session.edited",
                actorSource = "timer_session_transition", entityType = "session", entityId = "1",
                beforeJson = """{"title":"Alpha"}""", afterJson = """{"title":"Beta"}""",
            )
            val owner = MutationEventStore.append(db, draft)
            val receipt = draft.copy(
                actorType = "system", actorSource = "timer_session_transition_runtime",
                eventType = "timer.runtime.attempted", beforeJson = """{"state":"pending"}""",
                afterJson = """{"state":"attempted"}""", contextJson = """{"owner_event_id":"${owner.eventId}"}""",
            )
            MutationEventStore.append(db, receipt)
            val first = highWatermark()
            // The writer finishes after the first scan takes its row limit but before
            // the scan loads each transaction. The completion belongs to scan two.
            MutationEventStore.append(db, receipt.copy(
                eventType = "timer.transition.completed", afterJson = """{"state":"completed"}""",
            ))
            val second = highWatermark()
            assertTrue(HubActivityFeedback.semanticFeedbackForRange(database, start, first).isEmpty())
            assertEquals(listOf(owner.eventId), HubActivityFeedback.semanticFeedbackForRange(database, first, second).map { it.eventId })
            assertTrue(HubActivityFeedback.semanticFeedbackForRange(database, second, second).isEmpty())
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun sessionToastWaitsForItsOwnCompletionInsteadOfRepeatingForEachRuntimeReceipt() {
        val owner = event("tx", 1, "timer", "timer.session.started", "session", """{"session":null}""",
            """{"session":{"id":1}}""", """{"name":"Study"}""").copy(actorSource = "timer_session_transition")
        val attempt = event("tx", 2, "timer", "timer.runtime.attempted", "session", """{"state":"pending"}""",
            """{"state":"attempted"}""", """{"owner_event_id":"${owner.eventId}"}""", actor = "system")
            .copy(actorSource = "timer_session_transition_runtime")
        assertTrue(semanticFeedbackEvents(listOf(owner)).isEmpty())
        assertTrue(semanticFeedbackEvents(listOf(owner, attempt)).isEmpty())
        val completion = attempt.copy(eventId = "completion", sequence = 3, eventType = "timer.transition.completed", afterJson = """{"state":"completed"}""")
        assertEquals(listOf(owner), semanticFeedbackEvents(listOf(owner, attempt, completion)))
        assertTrue(semanticFeedbackEvents(listOf(owner, completion.copy(contextJson = """{"owner_event_id":"another-action"}"""))).isEmpty())
        assertTrue(semanticFeedbackEvents(listOf(owner, completion.copy(actorType = "user"))).isEmpty())
        assertTrue(semanticFeedbackEvents(listOf(owner, completion.copy(contextJson = "malformed"))).isEmpty())
        assertTrue(semanticFeedbackEvents(listOf(owner, completion.copy(afterJson = """{"state":"attempted"}"""))).isEmpty())
        assertTrue(semanticFeedbackEvents(listOf(owner, completion, owner.copy(eventId = "duplicate-owner"))).isEmpty())
        val ordinary = owner.copy(actorSource = "personalhub", eventType = "timer.session.updated")
        assertEquals(listOf(ordinary), semanticFeedbackEvents(listOf(ordinary)))
        assertTrue(semanticFeedbackEvents(listOf(ordinary.copy(actorSource = "hub_undo"))).isEmpty())
    }

    @Test fun alreadyElapsedCreationDescribesCompletionRatherThanAnOngoingStart() {
        val owner = event("elapsed", 3, "timer", "timer.session.started", "session", null,
            """{"session":{"title":"Elapsed"}}""", """{"name":"Elapsed","start_expiry":{"deadline_ms":98765,"notification_type":"NONE"}}""")
        val row = semanticHistoryRows(listOf(owner)).single()
        assertEquals("Completed timed session “Elapsed”", row.text.title)
        assertFalse(row.text.searchText.contains("98765"))
    }

    @Test fun metadataIntentionOutranksPrimitiveRenameAndDescribesKnownExpiryWithoutRawPayload() {
        for (expired in listOf(false, true)) {
            val owner = event("meta", 3, "timer", "timer.session.edited", "session",
                """{"session":{"title":"Before"}}""", """{"session":{"title":"After"}}""",
                """{"name":"After","native_completion":${if (expired) "{\"session_id\":98765,\"state\":\"pending\"}" else "null"}}""")
            val primitive = event("meta", 1, "timer", "timer.session.updated", "session",
                """{"title":"Before"}""", """{"title":"After"}""", """{"name":"After"}""", actor = "system")
            val row = semanticHistoryRows(listOf(primitive, owner)).single()
            assertEquals(owner, row.primaryEvent)
            assertEquals(if (expired) "Completed timed session “After”" else "Updated session “After”", row.text.title)
            assertFalse(row.text.searchText.contains("98765"))
            assertFalse(row.text.searchText.contains("native_completion"))
        }
    }

    @Test fun sessionIntentOutranksItsPrimitiveRowsIncludingTheNextChainStep() {
        for ((action, verb) in listOf("started" to "Started", "stopped" to "Stopped")) {
            val row = semanticHistoryRows(listOf(
                event("transition", 1, "timer", "timer.session.updated", "session",
                    """{"end_ms":null}""", """{"end_ms":123456789}""", """{"name":"Study"}""", actor = "system"),
                event("transition", 2, "timer", "timer.session.created", "session", null,
                    """{"title":"Next step"}""", """{"name":"Next step"}""", actor = "system"),
                event("transition", 3, "timer", "timer.session.$action", "session",
                    """{"session":null}""", """{"session":{"title":"Study","canonical_id":"private-id"}}""",
                    """{"name":"Study","runtime_state":"pending","external_effects":"pending","planned_effects":[{"message":"private-payload"}]}"""),
            )).single()
            assertEquals("timer.session.$action", row.primaryEvent.eventType)
            assertEquals("$verb session “Study”", row.text.title)
            assertTrue(row.text.detail.orEmpty().contains("Created session “Next step”"))
            for (technical in listOf("private-id", "private-payload", "runtime_state", "pending", "123456789")) {
                assertFalse(row.text.searchText.contains(technical))
            }
        }
    }

    @Test fun unnamedAndIgnoredShortTransitionsDescribeWhatActuallyHappened() {
        fun title(action: String, name: String, ignored: Boolean = false) = semanticHistoryRows(listOf(
            event("transition", 1, "timer", "timer.session.$action", "session",
                """{"session":null}""", """{"session":{"id":987654}}""",
                """{"name":"$name","ignored_short":$ignored}"""),
        )).single().text.title
        assertEquals("Started session", title("started", ""))
        assertEquals("Stopped session", title("stopped", ""))
        assertEquals("Discarded short session", title("stopped", "", true))
        assertEquals("Discarded short session “Study”", title("stopped", "Study", true))
    }

    @Test fun runtimeReceiptsStayInAuditWithoutAddingASecondHumanAction() {
        val owner = event("transition", 1, "timer", "timer.session.stopped", "session",
            """{"session":{"end_ms":null}}""", """{"session":{"end_ms":123}}""", """{"name":"Study"}""")
        val receipts = listOf("timer.runtime.attempted", "timer.runtime.completed", "timer.effect.attempted",
            "timer.effect.dispatched", "timer.transition.completed").mapIndexed { i, type ->
            event("transition", i + 2, "timer", type, "session", """{"state":"pending"}""",
                """{"state":"completed"}""", """{"effect_index":98765}""", actor = "system")
                .copy(actorSource = "timer_session_transition_runtime")
        }
        assertTrue(semanticHistoryRows(receipts).isEmpty())
        val row = semanticHistoryRows(listOf(owner) + receipts).single()
        assertEquals(owner, row.primaryEvent)
        assertEquals("Stopped session “Study”", row.text.title)
        assertEquals(null, row.text.detail)
        assertFalse(row.text.searchText.contains("98765"))
        assertEquals(6, row.events.size)
    }

    @Test fun chainStopAndRestorationShowTheHumanNameWithoutOutcomeMetadata() {
        for ((action, verb) in listOf("stopped" to "Stopped", "restored" to "Restored")) {
            val row = semanticHistoryRows(listOf(event("chain", 1, "timer", "timer.chain.$action", "chain",
                """{"activeChainRun":{"chainId":98765,"stepIndex":0,"currentSessionId":54321}}""",
                """{"activeChainRun":null}""",
                """{"name":"Morning routine","owner_version":1,"after_revision":{"epoch":"technical-marker","revision":9}}"""))).single()
            assertEquals("$verb chain “Morning routine”", row.text.title)
            assertFalse(row.text.searchText.contains("technical-marker"))
            assertFalse(row.text.searchText.contains("98765"))
            assertFalse(row.text.searchText.contains("activeChainRun"))
        }
    }

    @Test fun removingOneNamePartIsNotADeletedPerson() {
        for ((key, label) in listOf("first_name" to "first name", "last_name" to "last name")) {
            val row = semanticHistoryRows(listOf(event("change-name", 1, "people", "people.field.deleted", "field",
                """{"field_type":"$key","value":"Rossi"}""", null, """{"name":"Alex"}"""))).single()
            assertEquals("Removed $label from “Alex”", row.text.title)
        }
    }

    @Test fun intakeSummariesShowTheActualDoseIncludingHistoricalMultipliers() {
        fun title(payload: String) = semanticHistoryRows(listOf(event("intake", 1, "substances",
            "substances.intake.created", "intake", null, payload, """{"name":"Medicine"}"""))).single().text.title
        assertEquals("Recorded 5 mg of “Medicine”", title("""{"dose":2,"dose_unit":"mg","quantity":2.5}"""))
        assertEquals("Recorded 25.125 mg of “Medicine”", title("""{"dose":25.125,"dose_unit":"mg","quantity":1}"""))
        assertEquals("Recorded 0.15 ml of “Medicine”", title("""{"dose":0.15,"dose_unit":"ml"}"""))
        assertEquals("Recorded intake of “Medicine”", title("""{"dose":2,"dose_unit":"mg","quantity":null}"""))
    }

    @Test fun intakeEditAndDeleteRemainThePrimaryActionAboveDerivedPrescriptionAndStockWrites() {
        for ((action, verb) in listOf("updated" to "Updated", "deleted" to "Deleted")) {
            val row = semanticHistoryRows(listOf(
                event("intake-$action", 1, "substances", "substances.intake.$action", "intake",
                    """{"quantity":1}""", if (action == "deleted") null else """{"quantity":2}""", """{"name":"Medicine"}"""),
                event("intake-$action", 2, "substances", "substances.prescription.updated", "prescription",
                    """{"remaining_doses":2}""", """{"remaining_doses":3}""", """{"name":"Medicine"}"""),
                event("intake-$action", 3, "substances", "substances.substance.updated", "substance",
                    """{"stock_current":0}""", """{"stock_current":0.5}""", """{"name":"Medicine"}"""),
            )).single()
            assertEquals("intake", row.primaryEvent.entityType)
            assertEquals("$verb intake of “Medicine”", row.text.title)
        }
    }

    @Test fun prescriptionIsNamedSeparatelyFromItsSubstanceAndKeepsTechnicalReferencesHidden() {
        val row = semanticHistoryRows(listOf(
            event("prescription", 1, "substances", "substances.substance.created", "substance", null,
                """{"name":"Medicine"}""", """{"name":"Medicine"}"""),
            event("prescription", 2, "substances", "substances.prescription.updated", "prescription",
                """{"remaining_doses":17,"doctor_contact_id":99}""",
                """{"remaining_doses":16,"doctor_contact_id":100}""", """{"name":"Medicine"}"""),
        )).single()
        assertEquals("prescription", row.primaryEvent.entityType)
        assertEquals("Updated prescription for “Medicine”", row.text.title)
        assertTrue(row.text.detail.orEmpty().contains("Remaining doses: 17 → 16"))
        assertFalse(row.text.searchText.contains("doctor_contact_id"))
        assertFalse(row.text.searchText.contains("99"))
        assertFalse(row.text.searchText.contains("100"))
    }
    @Test
    fun oneActionWithDerivedWritesProducesOneHumanRowAndSearchesBeforeAfter() {
        val rows = semanticHistoryRows(listOf(
            event("tx", 1, "tags", "tags.tag.updated", "tag", """{"name":"Old"}""", """{"name":"New"}""", """{"name":"New"}"""),
            event("tx", 2, "hub", "hub.resource.created", "resource", null,
                """{"title":"Workflowy · Study","value":"https://workflowy.com/#/abc123"}""", """{"name":"Workflowy · Study"}"""),
            event("tx", 4, "places", "workflowy.link.assigned", "link", null,
                """{"name":"Workflowy · Study"}""", """{"name":"Workflowy · Study"}"""),
            event("tx", 3, "tags", "tags.tag.updated", "tag", """{"usage_count":1}""", """{"usage_count":2}""", """{"name":"New"}""", actor = "system"),
        ))
        assertEquals(1, rows.size)
        assertEquals("Linked “Study” to Workflowy", rows.single().text.title)
        assertEquals("places", rows.single().module)
        assertTrue(rows.single().text.searchText.contains("Old"))
        assertTrue(rows.single().text.searchText.contains("New"))
        assertFalse(rows.single().text.searchText.contains("usage_count"))
        assertFalse(rows.single().text.searchText.contains("abc123"))
    }

    @Test
    fun humanTitlesUseNameSnapshotAndNeverShowOpaqueIdentifiers() {
        val rows = semanticHistoryRows(listOf(
            event("timer", 1, "timer", "timer.session.created", "session", null,
                """{"title":"Study","start_ms":1790550000000}""", """{"name":"Study"}"""),
            event("intake", 1, "substances", "substances.intake.created", "intake", null,
                """{"dose":54,"dose_unit":"mg","timestamp_utc":"2026-09-27T20:00:00Z"}""", """{"name":"Test"}"""),
            event("people", 1, "people", "people.field.created", "field", null,
                """{"field_type":"name","value":"Mario Rossi"}""", """{"name":"Mario Rossi"}"""),
            event("deleted-person", 1, "people", "people.person.deleted", "person",
                """{"name":"Mario Rossi"}""", null, """{"name":"Mario Rossi"}"""),
        ))
        assertEquals(setOf("Created session “Study”", "Recorded 54 mg of “Test”", "Created person “Mario Rossi”", "Deleted person “Mario Rossi”"),
            rows.map { it.text.title }.toSet())
        rows.forEach { row ->
            assertFalse(row.text.searchText.contains("1790550000000"))
            assertFalse(row.text.searchText.contains("timestamp_utc"))
        }
    }

    @Test
    fun timerTagLinkIsVisibleInSameActionAndUsesHistoricalTagName() {
        val row = semanticHistoryRows(listOf(
            event("session-action", 1, "timer", "timer.session.created", "session", null,
                """{"title":"Walk"}""", """{"name":"Walk"}"""),
            event("session-action", 2, "timer", "timer.session.tag_added", "session", null,
                """{"tag":{"id":21,"name":"Exercise"}}""", """{"name":"Walk"}"""),
        )).single()
        assertEquals("Created session “Walk”", row.text.title)
        assertTrue(row.text.detail.orEmpty().contains("Added tag “Exercise” to session “Walk”"))
        assertTrue(row.text.searchText.contains("Exercise"))
    }

    @Test
    fun unnamedTechnicalFactDoesNotRenderAsNull() {
        val rows = semanticHistoryRows(listOf(event(
            "unnamed", 1, "people", "people.person.created", "person", null,
            """{"name":null}""", """{"name":null}""",
        )))
        assertEquals("Created person", rows.single().text.title)
        assertFalse(rows.single().text.searchText.contains("null"))
    }

    private fun event(
        transaction: String, sequence: Int, module: String, type: String, entity: String,
        before: String?, after: String?, context: String, actor: String = "user",
    ) = MutationEvent(
        eventId = "$transaction-$sequence", occurredAt = 1_790_550_000_000 + sequence,
        transactionId = transaction, sequence = sequence, module = module, eventType = type,
        entityType = entity, entityId = "00000000-0000-4000-8000-000000000000",
        actorType = actor, actorSource = "personalhub", beforeJson = before, afterJson = after,
        contextJson = context, schemaVersion = 1,
    )
}
