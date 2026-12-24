package com.example.multitimetracker.core.quickevent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.model.QuickEventEntry
import com.example.multitimetracker.model.QuickEventFieldDefinition
import com.example.multitimetracker.model.QuickEventFieldValue
import com.example.multitimetracker.model.QuickEventMacro
import com.example.multitimetracker.model.QuickEventMacroAction
import com.example.multitimetracker.model.QuickEventTemplate
import com.example.multitimetracker.persistence.QuickEventRepository
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QuickEventExecutorTest {
    @Test
    fun templateExecutionCreatesOneCanonicalEntry() {
        val core = FakeQuickEventCore(templates = mutableMapOf(1L to QuickEventTemplate(1L, "Coffee", setOf(7L))))

        val result = executor(core).execute(QuickEventTarget.Template(1L), timestampMs = 1000L)

        assertTrue(result is QuickEventExecutionResult.Executed)
        assertEquals("Coffee", (result as QuickEventExecutionResult.Executed).title)
        assertEquals(listOf("Coffee"), core.inserted.map { it.title })
        assertEquals(listOf(1L), core.inserted.map { it.templateId })
        assertEquals(1, core.afterWriteCount)
    }

    @Test
    fun macroExecutionCreatesOrderedEntries() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(
                1L to QuickEventTemplate(1L, "First", setOf(1L)),
                2L to QuickEventTemplate(2L, "Second", setOf(2L))
            ),
            macros = mutableMapOf(5L to QuickEventMacro(5L, "Morning", setOf(9L))),
            macroActions = mutableMapOf(
                5L to listOf(
                    QuickEventMacroAction(5L, 2L, 2),
                    QuickEventMacroAction(5L, 1L, 1)
                )
            )
        )

        val result = executor(core).execute(QuickEventTarget.Macro(5L), timestampMs = 1000L)

        assertTrue(result is QuickEventExecutionResult.Executed)
        assertEquals("Morning", (result as QuickEventExecutionResult.Executed).title)
        assertEquals(listOf("First", "Second"), core.inserted.map { it.title })
        assertEquals(listOf(5L, 5L), core.inserted.map { it.macroId })
        assertEquals(setOf(1L, 9L), core.inserted.first().tagIds)
    }

    @Test
    fun macroCannotReportPartialDuplicateOrMissingEntriesAsAdded() {
        for (ids in listOf(emptyList(), listOf(1L), listOf(1L, 1L), listOf(-1L, 2L), listOf(1L, 3L), listOf(2L, 1L))) {
            val core = FakeQuickEventCore(
                templates = mutableMapOf(1L to QuickEventTemplate(1L, "First", emptySet()),
                    2L to QuickEventTemplate(2L, "Second", emptySet())),
                macros = mutableMapOf(5L to QuickEventMacro(5L, "t", emptySet())),
                macroActions = mutableMapOf(5L to listOf(QuickEventMacroAction(5L, 1L, 0), QuickEventMacroAction(5L, 2L, 1))),
                returnedIds = ids,
            )
            assertThrows(IllegalStateException::class.java) {
                executor(core).execute(QuickEventTarget.Macro(5L), timestampMs = 1000L)
            }
            assertTrue(core.auditActions.isEmpty())
            assertEquals(0, core.afterWriteCount)
        }
    }

    @Test
    fun requiredInputReturnsNeedsInputWithoutWrite() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(1L to QuickEventTemplate(1L, "Medication", emptySet())),
            fields = mutableMapOf(1L to listOf(QuickEventFieldDefinition(1L, 1L, "Dose", required = true)))
        )

        val result = executor(core).execute(QuickEventTarget.Template(1L), timestampMs = 1000L)

        assertTrue(result is QuickEventExecutionResult.NeedsInput)
        assertEquals(emptyList<QuickEventEntry>(), core.inserted)
        assertEquals(0, core.afterWriteCount)
    }

    @Test
    fun archivedTargetCannotWrite() {
        val core = FakeQuickEventCore(templates = mutableMapOf(1L to QuickEventTemplate(1L, "Old", emptySet(), isArchived = true)))

        val result = executor(core).execute(QuickEventTarget.Template(1L), timestampMs = 1000L)

        assertTrue(result is QuickEventExecutionResult.Unavailable)
        assertEquals(emptyList<QuickEventEntry>(), core.inserted)
    }

    @Test
    fun persistenceFailureProducesNoSuccessCallback() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(1L to QuickEventTemplate(1L, "Broken", emptySet())),
            failInsert = true
        )

        runCatching { executor(core).execute(QuickEventTarget.Template(1L), timestampMs = 1000L) }

        assertEquals(0, core.afterWriteCount)
    }

    @Test
    @OptIn(CapsuleWriteApi::class)
    fun invalidSecondEntryRollsBackTheFirstInTheDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PersonalHubDatabase.closeInstance()
        try {
            val repository = QuickEventRepository(context)
            val original = repository.readEntries()
            val valid = QuickEventEntryDraft(null, "First", emptySet(), emptyList())
            assertThrows(IllegalArgumentException::class.java) {
                repository.writeQuickEventEntries(null, 1000L, listOf(valid, valid.copy(title = " ")))
            }
            assertEquals(original, repository.readEntries())
        } finally {
            PersonalHubDatabase.closeInstance()
        }
    }

    @Test
    @OptIn(CapsuleWriteApi::class)
    fun hidingTheFirstEntryDuringTheSecondInsertRollsBackBoth() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PersonalHubDatabase.resetForTests()
        val repository = QuickEventRepository(context)
        val original = repository.readEntries()
        val sql = PersonalHubDatabase.get(context).openHelper.writableDatabase
        try {
            // Both inserts return a row ID. A later write hides the first using the app's
            // soft-delete column, so the final in-transaction visibility check must reject both.
            sql.execSQL("CREATE TEMP TRIGGER hide_first AFTER INSERT ON quick_event_entries " +
                "WHEN NEW.title = 'Second' BEGIN UPDATE quick_event_entries SET deleted_at_ms = NEW.created_at_ms " +
                "WHERE title = 'First' AND timestamp_ms = NEW.timestamp_ms; END")
            val first = QuickEventEntryDraft(null, "First", emptySet(), emptyList())
            val error = assertThrows(IllegalStateException::class.java) {
                repository.writeQuickEventEntries(null, 1000L, listOf(first, first.copy(title = "Second")))
            }
            assertEquals("Quick event disappeared before commit", error.message)
            assertEquals(original, repository.readEntries())
        } finally {
            PersonalHubDatabase.closeInstance()
        }
    }

    @Test
    fun postCommitCallbackFailureKeepsTheSuccessfulResult() {
        val core = FakeQuickEventCore(templates = mutableMapOf(1L to QuickEventTemplate(1L, "Coffee", emptySet())))
        val result = QuickEventExecutor(
            core, { _, _, _, _, _ -> }, afterSuccessfulWrite = { error("Post-commit callback failed") },
        ).execute(QuickEventTarget.Template(1L), timestampMs = 1000L)

        assertEquals(listOf(1L), (result as QuickEventExecutionResult.Executed).entryIds)
        assertEquals(1, core.inserted.size)
    }

    private fun executor(core: FakeQuickEventCore): QuickEventExecutor =
        QuickEventExecutor(
            core = core,
            audit = { action, _, _, _, _ -> core.auditActions += action },
            afterSuccessfulWrite = { core.afterWriteCount += 1 },
            nowMs = { 1000L }
        )
}

private class FakeQuickEventCore(
    val templates: MutableMap<Long, QuickEventTemplate> = mutableMapOf(),
    val macros: MutableMap<Long, QuickEventMacro> = mutableMapOf(),
    val fields: MutableMap<Long, List<QuickEventFieldDefinition>> = mutableMapOf(),
    val macroActions: MutableMap<Long, List<QuickEventMacroAction>> = mutableMapOf(),
    val failInsert: Boolean = false,
    val returnedIds: List<Long>? = null,
) : QuickEventCore {
    val inserted = mutableListOf<QuickEventEntry>()
    val auditActions = mutableListOf<String>()
    var afterWriteCount = 0

    override fun readSnapshot(): QuickEventRepository.Snapshot = QuickEventRepository.Snapshot(emptyList(), emptyList())
    override fun readScreenSnapshot(entryLimit: Int): QuickEventRepository.Snapshot = QuickEventRepository.Snapshot(emptyList(), emptyList())
    override fun readTemplateById(templateId: Long): QuickEventTemplate? = templates[templateId]
    override fun readEntryById(entryId: Long): QuickEventEntry? = inserted.singleOrNull { it.id == entryId }
    override fun readMacroById(macroId: Long): QuickEventMacro? = macros[macroId]
    override fun readTemplatesByIds(templateIds: Set<Long>): List<QuickEventTemplate> = templateIds.mapNotNull { templates[it] }
    override fun readFieldDefinitionsForTemplate(templateId: Long): List<QuickEventFieldDefinition> = fields[templateId].orEmpty()
    override fun readFieldDefinitionsForTemplates(templateIds: Set<Long>): List<QuickEventFieldDefinition> = templateIds.flatMap { fields[it].orEmpty() }
    override fun readMacroActionsForMacro(macroId: Long): List<QuickEventMacroAction> = macroActions[macroId].orEmpty()
    override fun insertTemplate(title: String, tagIds: Set<Long>, sortOrder: Int, isArchived: Boolean, fields: List<QuickEventFieldDefinition>): Long = error("unused")
    override fun updateTemplate(templateId: Long, title: String, tagIds: Set<Long>, sortOrder: Int, isArchived: Boolean, fields: List<QuickEventFieldDefinition>) = error("unused")
    override fun softDeleteTemplate(templateId: Long) = error("unused")
    override fun insertEntry(templateId: Long?, macroId: Long?, title: String, timestampMs: Long, tagIds: Set<Long>, fieldValues: List<QuickEventFieldValue>): Long {
        if (failInsert) error("forced failure")
        inserted += QuickEventEntry(inserted.size + 1L, templateId, macroId, title.trim(), timestampMs, tagIds)
        return inserted.size.toLong()
    }
    override fun writeQuickEventEntries(macroId: Long?, timestampMs: Long, entries: List<QuickEventEntryDraft>): List<Long> =
        entries.map { insertEntry(it.templateId, macroId, it.title, timestampMs, it.tagIds, it.fieldValues) }
            .let { returnedIds ?: it }
    override fun createStandaloneEntry(title: String, timestampMs: Long, tagIds: Set<Long>, fieldValues: List<QuickEventFieldValue>): Long = error("unused")
    override fun createStandaloneEntryWithReusableTemplate(title: String, timestampMs: Long, tagIds: Set<Long>, fieldValues: List<QuickEventFieldValue>): QuickEventRepository.StandaloneEntryCreateResult = error("unused")
    override fun updateEntry(entryId: Long, title: String, timestampMs: Long, tagIds: Set<Long>, fieldValues: List<QuickEventFieldValue>) = error("unused")
    override fun softDeleteEntry(entryId: Long) = error("unused")
    override fun restoreEntry(entryId: Long) = error("unused")
    override fun insertMacro(title: String, tagIds: Set<Long>, sortOrder: Int, isArchived: Boolean, actions: List<QuickEventMacroAction>): Long = error("unused")
    override fun updateMacro(macroId: Long, title: String, tagIds: Set<Long>, sortOrder: Int, isArchived: Boolean, actions: List<QuickEventMacroAction>) = error("unused")
    override fun softDeleteMacro(macroId: Long) = error("unused")
    override fun replaceAll(
        templates: List<QuickEventTemplate>,
        entries: List<QuickEventEntry>,
        fieldDefinitions: List<QuickEventFieldDefinition>,
        fieldValues: List<QuickEventFieldValue>,
        macros: List<QuickEventMacro>,
        macroActions: List<QuickEventMacroAction>
    ) = error("unused")
}
