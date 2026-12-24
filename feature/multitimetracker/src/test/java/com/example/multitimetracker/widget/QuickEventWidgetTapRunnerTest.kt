package com.example.multitimetracker.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.R
import com.example.multitimetracker.core.quickevent.DefaultQuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventEntryDraft
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.example.multitimetracker.model.QuickEventEntry
import com.example.multitimetracker.model.QuickEventFieldDefinition
import com.example.multitimetracker.model.QuickEventFieldValue
import com.example.multitimetracker.model.QuickEventMacro
import com.example.multitimetracker.model.QuickEventMacroAction
import com.example.multitimetracker.model.QuickEventTemplate
import com.example.multitimetracker.persistence.QuickEventRepository
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QuickEventWidgetTapRunnerTest {
    @Test
    fun widgetTemplateTapCreatesExactlyOneEntryThenReturnsRecordedToast() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(11L to QuickEventTemplate(11L, "Coffee", setOf(3L)))
        )

        val result = runner(core).run(QuickEventTarget.Template(11L))

        assertTrue(result is QuickEventWidgetTapResult.Recorded)
        assertEquals("Coffee", (result as QuickEventWidgetTapResult.Recorded).title)
        assertEquals(listOf("Coffee"), core.inserted.map { it.title })
        assertEquals(listOf(11L), core.inserted.map { it.templateId })
        assertEquals(1, core.afterWriteCount)
    }

    @Test
    fun widgetTapFailureDoesNotReturnSuccessToast() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(12L to QuickEventTemplate(12L, "Broken", emptySet())),
            failInsert = true
        )

        val result = runner(core).run(QuickEventTarget.Template(12L))

        assertEquals(QuickEventWidgetTapResult.Failed, result)
        assertEquals(emptyList<QuickEventEntry>(), core.inserted)
        assertEquals(0, core.afterWriteCount)
    }

    @Test
    fun returnedIdWithoutTheRequestedLiveEntryCannotConfirmATap() {
        val faults = listOf<(QuickEventEntry) -> QuickEventEntry?>(
            { null }, { error("readback unavailable") }, { it.copy(id = it.id + 1) },
            { it.copy(deletedAtMs = 1L) }, { it.copy(templateId = 89L) }, { it.copy(macroId = 90L) },
            { it.copy(timestampMs = it.timestampMs - 1) }, { it.copy(title = "Other") }, { it.copy(tagIds = setOf(7L)) },
        )
        for (fault in faults) {
            val core = FakeQuickEventCore(mutableMapOf(88L to QuickEventTemplate(88L, "t", emptySet())), readBack = fault)
            assertEquals(QuickEventWidgetTapResult.Failed, runner(core).run(QuickEventTarget.Template(88L)))
            assertEquals(0, core.afterWriteCount)
        }
    }

    @Test
    @Config(sdk = [35])
    fun legacyWidgetOnlyShowsAddedForACommittedEventThatSurvivesReopening() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // The application gate checks the file in this test's own application context.
        // Never reuse another Robolectric application's Room connection or migration cursor.
        PersonalHubDatabase.resetForTests()
        app.deleteDatabase(PersonalHubDatabase.DB_NAME)
        val legacy = app.getSharedPreferences("quick_event_widget_prefs", 0)
        val widgetId = 205
        val core = DefaultQuickEventCore(app)
        val sql = PersonalHubDatabase.get(app).openHelper.writableDatabase
        DatabaseStartupGate.onApplicationStartupChecked(app, true)
        try {
            val templateId = core.insertTemplate("t", emptySet(), 1, false, emptyList())
            check(legacy.edit().clear().putString("profile_$widgetId", DatabaseProfiles.activeProfileId(app))
                .putString("target_$widgetId", "template:$templateId").commit())
            assertEquals(QuickEventTarget.Template(templateId), QuickEventWidgetPrefs.read(app, widgetId))
            fun tap(): String {
                val previous = ShadowToast.getLatestToast()
                val intent = Intent(app, QuickEventWidgetClickActivity::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                Robolectric.buildActivity(QuickEventWidgetClickActivity::class.java, intent).setup().use { activity ->
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (ShadowToast.getLatestToast() === previous && System.nanoTime() < deadline) {
                        shadowOf(Looper.getMainLooper()).idle()
                        Thread.sleep(10)
                    }
                    assertTrue("A new toast must accompany the tap", ShadowToast.getLatestToast() !== previous)
                    assertTrue("The widget click must finish", activity.get().isFinishing)
                    return ShadowToast.getTextOfLatestToast()
                }
            }
            sql.execSQL("CREATE TEMP TRIGGER ignore_t BEFORE INSERT ON quick_event_entries " +
                "WHEN NEW.title = 't' BEGIN SELECT RAISE(IGNORE); END")
            assertEquals(app.getString(R.string.widget_quick_event_unconfirmed), tap())
            assertTrue(core.readSnapshot().entries.isEmpty())
            sql.execSQL("DROP TRIGGER ignore_t")
            assertEquals("t added", tap())
            PersonalHubDatabase.closeInstance()
            val saved = DefaultQuickEventCore(app).readSnapshot().entries.single()
            assertEquals(templateId, saved.templateId)
            assertEquals("t", saved.title)
        } finally {
            DatabaseStartupGate.onApplicationStartupChecked(app, false)
            legacy.edit().clear().commit()
            PersonalHubDatabase.resetForTests()
            app.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test
    fun aWidgetCannotConfirmAnOuterTransactionWhichCanStillRollBack() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val core = FakeQuickEventCore(mutableMapOf(88L to QuickEventTemplate(88L, "t", emptySet())))
        QuickEventWidgetPrefs.save(app, 101, QuickEventTarget.Template(88L))
        val db = PersonalHubDatabase.get(app).openHelper.writableDatabase
        db.beginTransaction()
        try {
            assertEquals(QuickEventWidgetTapResult.Failed, runner(core).runBound(app, 101))
            assertTrue(core.inserted.isEmpty())
            assertEquals(0, core.afterWriteCount)
        } finally {
            db.endTransaction()
        }
    }

    @Test
    fun twoDistinctWidgetTargetsStayDistinct() {
        val core = FakeQuickEventCore(
            templates = mutableMapOf(
                21L to QuickEventTemplate(21L, "Coffee", setOf(3L)),
                22L to QuickEventTemplate(22L, "Water", setOf(4L))
            )
        )

        val first = runner(core).run(QuickEventTarget.Template(21L))
        val second = runner(core).run(QuickEventTarget.Template(22L))

        assertTrue(first is QuickEventWidgetTapResult.Recorded)
        assertTrue(second is QuickEventWidgetTapResult.Recorded)
        assertEquals(listOf(21L, 22L), core.inserted.map { it.templateId })
        assertEquals(listOf("Coffee", "Water"), core.inserted.map { it.title })
        assertEquals(2, core.afterWriteCount)
    }

    @Test
    fun boundTapUsesItsOwnWidgetSelection() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val selected = QuickEventTarget.Template(29L)
        QuickEventWidgetPrefs.save(app, 101, QuickEventTarget.Template(28L))
        QuickEventWidgetPrefs.save(app, 102, selected)
        val core = FakeQuickEventCore(templates = mutableMapOf(
            28L to QuickEventTemplate(28L, "Water", emptySet()),
            29L to QuickEventTemplate(29L, "Coffee", emptySet()),
        ))

        val result = runner(core).runBound(app, 102)

        assertEquals(QuickEventWidgetTapResult.Recorded("Coffee", listOf(1L)), result)
        assertEquals(listOf(29L), core.inserted.map { it.templateId })
    }

    @Test
    fun aMissingBindingRequestsConfigurationWithoutWriting() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val core = FakeQuickEventCore()

        assertEquals(QuickEventWidgetTapResult.NotConfigured, runner(core).runBound(app, 103))
        assertTrue(core.inserted.isEmpty())
        assertEquals(0, core.afterWriteCount)
    }

    @Test
    fun recreatedActivityCanAwaitTheSamePendingTap() = runBlocking {
        val model = QuickEventWidgetTapModel(ApplicationProvider.getApplicationContext())
        val originalTap = model.start(104)

        assertSame(originalTap, model.start(104))
        assertEquals(QuickEventWidgetTapResult.NotConfigured, originalTap.await())
    }

    private fun runner(core: FakeQuickEventCore): QuickEventWidgetTapRunner =
        QuickEventWidgetTapRunner(
            core = core,
            audit = { _, _, _, _, _ -> },
            afterSuccessfulWrite = { core.afterWriteCount += 1 }
        )
}

private class FakeQuickEventCore(
    val templates: MutableMap<Long, QuickEventTemplate> = mutableMapOf(),
    val failInsert: Boolean = false,
    val readBack: (QuickEventEntry) -> QuickEventEntry? = { it },
) : QuickEventCore {
    val inserted = mutableListOf<QuickEventEntry>()
    var afterWriteCount = 0

    override fun readSnapshot(): QuickEventRepository.Snapshot = QuickEventRepository.Snapshot(emptyList(), emptyList())
    override fun readScreenSnapshot(entryLimit: Int): QuickEventRepository.Snapshot = QuickEventRepository.Snapshot(emptyList(), emptyList())
    override fun readTemplateById(templateId: Long): QuickEventTemplate? = templates[templateId]
    override fun readEntryById(entryId: Long): QuickEventEntry? = inserted.singleOrNull { it.id == entryId }?.let(readBack)
    override fun readMacroById(macroId: Long): QuickEventMacro? = null
    override fun readTemplatesByIds(templateIds: Set<Long>): List<QuickEventTemplate> = templateIds.mapNotNull { templates[it] }
    override fun readFieldDefinitionsForTemplate(templateId: Long): List<QuickEventFieldDefinition> = emptyList()
    override fun readFieldDefinitionsForTemplates(templateIds: Set<Long>): List<QuickEventFieldDefinition> = emptyList()
    override fun readMacroActionsForMacro(macroId: Long): List<QuickEventMacroAction> = emptyList()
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
