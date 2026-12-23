package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyCardinalityTest {
    @Test fun remoteDeleteFailurePreservesBindingThenSuccessRemovesIt() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkflowyIntegrationSettings.setEnabled(context, true)
        val resourceAdapter = ResourceHubAdapter(context)
        HubContextRuntime.initialize(context, listOf(FakeAnchor(), resourceAdapter))
        val anchor = canonicalFixture(com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context), "people", "person", UUID.randomUUID().toString())
        val url = "https://workflowy.com/#/59d823cea257"
        val resource = WorkflowyHubBridge.attachUrl(context, anchor, url)
        var remoteCalls = 0
        try {
            val failed = runCatching {
                WorkflowyHubBridge.deleteLinkedNodeUsing(context, anchor, resource.ref) { _, actual ->
                    assertEquals(url, actual)
                    remoteCalls++
                    error("injected remote failure")
                }
            }
            assertTrue(failed.isFailure)
            assertEquals(1, remoteCalls)
            assertEquals(url, WorkflowyHubBridge.notificationUrl(context, anchor))
            assertEquals(1, HubContextRuntime.contexts(anchor).size)
            WorkflowyHubBridge.deleteLinkedNodeUsing(context, anchor, resource.ref) { _, actual ->
                assertEquals(url, actual)
                remoteCalls++
            }
            assertEquals(2, remoteCalls)
            assertTrue(HubContextRuntime.contexts(anchor).isEmpty())
            assertEquals(null, WorkflowyHubBridge.notificationUrl(context, anchor))
        } finally {
            HubContextRuntime.contexts(anchor).forEach { HubContextRuntime.deleteContext(it.context.id) }
            resourceAdapter.delete(resource.ref.canonicalId)
            WorkflowyIntegrationSettings.setEnabled(context, false)
        }
    }

    @Test fun genericComposerCannotBypassOneLinkPerEntity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkflowyIntegrationSettings.setEnabled(context, true)
        val resourceAdapter = ResourceHubAdapter(context)
        HubContextRuntime.initialize(context, listOf(FakeAnchor(), resourceAdapter))
        val anchor = canonicalFixture(com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context), "people", "person", UUID.randomUUID().toString())
        val first = requireNotNull(resourceAdapter.create(HubCreateRequest(
            "Workflowy", mapOf("kind" to HubResourceKinds.WEB_URL,
                "value" to "https://workflowy.com/#/59d823cea257"))))
        val second = requireNotNull(resourceAdapter.create(HubCreateRequest(
            "Workflowy", mapOf("kind" to HubResourceKinds.WEB_URL,
                "value" to "https://workflowy.com/#/59d823cea258"))))
        val contextId = HubContextRuntime.createContext(listOf(anchor to "", first.ref to ""), title = "Workflowy")
        try {
            assertEquals("https://workflowy.com/#/59d823cea257", WorkflowyHubBridge.notificationUrl(context, anchor))
            val values = HubValueBuilder().apply {
                record(HubValueRecord(anchor, "A"))
                includeSharedValues(context, com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context))
            }.build()
            assertTrue(values.fields(anchor).none { it.ref == first.ref })
            assertTrue(values.matches(HubValueKey.Entity(first.ref)).isEmpty())
            assertTrue(runCatching {
                HubContextRuntime.createContext(listOf(anchor to "", second.ref to ""), title = "Workflowy")
            }.isFailure)
            assertEquals(1, HubContextRuntime.contexts(anchor).size)
            WorkflowyIntegrationSettings.setEnabled(context, false)
            assertFalse(WorkflowyIntegrationSettings.isEnabled(context))
            assertEquals(null, WorkflowyHubBridge.notificationUrl(context, anchor))
            assertTrue(runCatching {
                WorkflowyHubBridge.attachUrl(context, anchor, "https://workflowy.com/#/59d823cea259")
            }.isFailure)
            WorkflowyIntegrationSettings.setEnabled(context, true)
            assertEquals(1, HubContextRuntime.contexts(anchor).size)
        } finally {
            WorkflowyIntegrationSettings.setEnabled(context, true)
            HubContextRuntime.deleteContext(contextId)
            val manual = WorkflowyHubBridge.attachUrl(context, anchor,
                "https://workflowy.com/#/59d823cea259")
            assertEquals(1, HubContextRuntime.contexts(anchor).size)
            assertTrue(runCatching {
                WorkflowyHubBridge.attachUrl(context, anchor, "https://workflowy.com/#/59d823cea260")
            }.isFailure)
            WorkflowyHubBridge.delink(context, anchor, manual.ref)
            assertTrue(HubContextRuntime.contexts(anchor).isEmpty())
            assertEquals(null, WorkflowyHubBridge.notificationUrl(context, anchor))
            resourceAdapter.delete(manual.ref.canonicalId)
            resourceAdapter.delete(first.ref.canonicalId)
            resourceAdapter.delete(second.ref.canonicalId)
            WorkflowyIntegrationSettings.setEnabled(context, false)
        }
    }

    private class FakeAnchor : HubEntityAdapter {
        override val moduleId = "people"
        override val entityKind = "person"
        override val capabilities = setOf("person")
        override suspend fun exists(canonicalId: String) = true
        override suspend fun lifecycle(canonicalId: String) = HubEntityLifecycle.ACTIVE
        override suspend fun summaries(canonicalIds: Set<String>) = canonicalIds.associateWith { id ->
            HubEntitySummary(HubEntityRef(moduleId, entityKind, id), "QA person")
        }
        override suspend fun search(query: String, limit: Int) = emptyList<HubEntitySummary>()
        override suspend fun openTarget(canonicalId: String): HubOpenTarget? = null
    }
}
