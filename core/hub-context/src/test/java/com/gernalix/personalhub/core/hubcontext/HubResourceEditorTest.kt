package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubCreateRequest
import com.gernalix.personalhub.contracts.database.HubResource
import com.gernalix.personalhub.contracts.database.HubResourceKinds
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubResourceEditorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: PersonalHubDatabase
    private lateinit var editor: HubResourceEditor

    @Before fun setup() {
        database = PersonalHubDatabase.openTemporary(context, "resource-editor-test.db")
        editor = HubResourceEditor(context, database)
        WorkflowyIntegrationSettings.setEnabled(context, false)
    }

    @After fun cleanup() {
        database.close()
        context.deleteDatabase("resource-editor-test.db")
        WorkflowyIntegrationSettings.setEnabled(context, false)
    }

    private suspend fun fixture(kind: String = HubResourceKinds.NOTE,
        value: String = "  First line\nSecond line  ", persisted: Boolean = false): HubResource {
        val row = HubResource("resource/opaque?identity#kept", kind, "", value, persisted, 1, 2)
        database.hubResourceDao().insert(row)
        return row
    }

    private fun events(): Int = database.openHelper.readableDatabase.query(
        "SELECT count(*) FROM mutation_events WHERE entity_type='resource'",
    ).use { it.moveToFirst(); it.getInt(0) }

    @Test fun notePreservesExactTextAndUnchangedRawTitleAndDoesNotWriteOnNoop() = runBlocking {
        val row = fixture()
        val initial = events()
        assertEquals(row, editor.load(row.id))
        assertEquals(HubResourceEditResult.Saved, editor.save(row, "", row.value))
        assertEquals(row, database.hubResourceDao().resource(row.id))
        assertEquals(initial, events())
        val nextText = "\n  Changed text\n  "
        assertEquals(HubResourceEditResult.Saved, editor.save(row, "", nextText))
        val saved = requireNotNull(database.hubResourceDao().resource(row.id))
        assertEquals(row.copy(value = nextText, updatedAt = saved.updatedAt), saved)
        assertEquals(initial + 1, events())
    }

    @Test fun invalidWebAddressRejectsTitleAndAddressTogether() = runBlocking {
        val row = fixture(HubResourceKinds.WEB_URL, "https://example.org/original")
        val initial = events()
        for (invalid in listOf("", "https:///missing-host", "javascript:alert(1)", "file:///tmp/local")) {
            assertEquals(HubResourceEditResult.Invalid, editor.save(row, "Do not save", invalid))
            assertEquals(row, database.hubResourceDao().resource(row.id))
        }
        assertEquals(initial, events())
        assertEquals(HubResourceEditResult.Saved, editor.save(row, " New title ", " https://example.org/new "))
        val saved = requireNotNull(editor.load(row.id))
        assertEquals("New title", saved.title)
        assertEquals("https://example.org/new", saved.value)
        assertEquals(row.id, saved.id)
    }

    @Test fun localFilesCannotBeAddedAsAppLinksOrSuggestedAsNewAttachments() = runBlocking {
        val adapter = ResourceHubAdapter(context, database)
        val original = fixture(HubResourceKinds.ANDROID_URI, "example://item/123")
        for (reference in listOf("content://fixture/document/123", "FILE:///example.pdf", "data:text/plain,document")) {
            assertNull(adapter.create(HubCreateRequest("File", mapOf(
                "kind" to HubResourceKinds.ANDROID_URI, "value" to reference))))
            assertEquals(HubResourceEditResult.Invalid, editor.save(original, "Changed", reference))
        }
        assertEquals(original, editor.load(original.id))
        val legacy = HubResource("legacy", HubResourceKinds.SAF_DOCUMENT, "Archive",
            "content://fixture/document/42", true, 1, 1)
        database.hubResourceDao().insert(legacy)
        val summaries = adapter.summaries(setOf(original.id, legacy.id))
        assertTrue(summaries.getValue(original.id).canAddFromSearch())
        assertFalse(summaries.getValue(legacy.id).canAddFromSearch())
        assertEquals(legacy, editor.load(legacy.id))
    }

    @Test fun documentTitleKeepsOriginalReferenceAndPermissionMetadata() = runBlocking {
        val row = fixture(HubResourceKinds.SAF_DOCUMENT, "content://synthetic-provider/document/42", true)
        assertFalse(editor.valueEditable(row))
        assertEquals(HubResourceEditResult.Locked, editor.save(row, "Rejected", "content://other/document/43"))
        assertEquals(row, editor.load(row.id))
        assertEquals(HubResourceEditResult.Saved, editor.save(row, "Local title", row.value))
        val saved = requireNotNull(editor.load(row.id))
        assertEquals(row.copy(title = "Local title", updatedAt = saved.updatedAt), saved)
    }

    @Test fun staleAndDeletedRowsAreNeverOverwrittenOrRecreated() = runBlocking {
        val row = fixture()
        val newer = row.copy(title = "Other writer", updatedAt = 3)
        database.hubResourceDao().update(newer)
        assertEquals(HubResourceEditResult.Changed, editor.save(row, "Old draft", "Old draft"))
        assertEquals(newer, editor.load(row.id))
        database.hubResourceDao().delete(row.id)
        assertEquals(HubResourceEditResult.Missing, editor.save(newer, "Recreate", row.value))
        assertNull(editor.load(row.id))
    }

    @Test fun managedWorkflowyReferenceRespectsVisibilityAndRemainsTitleOnly() = runBlocking {
        val row = fixture(HubResourceKinds.WEB_URL, "https://workflowy.com/#/synthetic-node")
        assertNull(editor.load(row.id))
        assertEquals(HubResourceEditResult.Missing, editor.save(row, "Hidden", row.value))
        WorkflowyIntegrationSettings.setEnabled(context, true)
        assertEquals(row, editor.load(row.id))
        assertFalse(editor.valueEditable(row))
        assertEquals(HubResourceEditResult.Locked, editor.save(row, "Rejected", "https://example.org/"))
        assertEquals(HubResourceEditResult.Saved, editor.save(row, "Local label", row.value))
        assertEquals(row.value, requireNotNull(editor.load(row.id)).value)
    }

    @Test fun editingOrdinaryLinkCannotSilentlyConvertItToManagedWorkflowy() = runBlocking {
        val row = fixture(HubResourceKinds.WEB_URL, "https://example.org/")
        assertEquals(HubResourceEditResult.Locked,
            editor.save(row, "Rejected", "https://workflowy.com/#/synthetic-node"))
        assertEquals(row, editor.load(row.id))
    }

    @Test fun resourceSearchFillsTheLimitAfterSkippingHiddenWorkflowyPages() = runBlocking {
        val dao = database.hubResourceDao()
        val adapter = ResourceHubAdapter(context, database)
        repeat(105) { index ->
            val id = "hidden-${index.toString().padStart(3, '0')}"
            dao.insert(HubResource(id, HubResourceKinds.WEB_URL, "Garden $index",
                "https://beta.workflowy.com/#/test-$index", false, 1, 2))
        }
        dao.insert(HubResource("visible-new", HubResourceKinds.WEB_URL, "Garden web page",
            "https://workflowy.com.example.org/garden", false, 1, 2))
        dao.insert(HubResource("visible-old", HubResourceKinds.NOTE, "Garden note", "ordinary note", false, 1, 1))

        assertEquals(listOf("visible-new", "visible-old"), adapter.search("garden", 2).map { it.ref.canonicalId })
        assertEquals(listOf("visible-new"), adapter.search("garden", 1).map { it.ref.canonicalId })
        assertTrue(adapter.search("test-", 10).isEmpty())
        WorkflowyIntegrationSettings.setEnabled(context, true)
        assertEquals(listOf("hidden-000", "hidden-001"), adapter.search("garden", 2).map { it.ref.canonicalId })
    }

    @Test fun resourceSearchTreatsPercentUnderscoreAndBackslashAsLiteralText() = runBlocking {
        val dao = database.hubResourceDao()
        val adapter = ResourceHubAdapter(context, database)
        dao.insert(HubResource("formatting", HubResourceKinds.NOTE, "Fees 5%", "Folder_Name\\child", false, 1, 1))
        dao.insert(HubResource("unrelated", HubResourceKinds.NOTE, null, "Fees 500 FolderXName/child", false, 1, 2))

        for (query in listOf("5%", "_name", "\\child")) {
            assertEquals("formatting", adapter.search(query, 10).single().ref.canonicalId)
        }
        assertEquals(listOf("unrelated", "formatting"), adapter.search("  ", 10).map { it.ref.canonicalId })
    }
}
