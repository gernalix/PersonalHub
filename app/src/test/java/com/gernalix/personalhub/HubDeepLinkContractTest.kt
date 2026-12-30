package com.gernalix.personalhub

import android.net.Uri
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.SinceWhenSourceDescriptor
import com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HubDeepLinkContractTest {
    @Test fun featureEditRequestRecognizesBothOwnedDeliveryForms() {
        assertFalse(HubDeepLinkContract.isEditRequest(null))
        assertFalse(HubDeepLinkContract.isEditRequest(android.content.Intent(android.content.Intent.ACTION_VIEW)))
        assertTrue(HubDeepLinkContract.isEditRequest(android.content.Intent(android.content.Intent.ACTION_EDIT)))
        assertTrue(HubDeepLinkContract.isEditRequest(android.content.Intent(android.content.Intent.ACTION_VIEW)
            .putExtra(HubDeepLinkContract.EXTRA_ACTION, HubDeepLinkContract.ACTION_EDIT)))
        assertFalse(HubDeepLinkContract.isEditRequest(android.content.Intent().putExtra(HubDeepLinkContract.EXTRA_ACTION, "unsupported")))
    }
    @Test
    fun entityPermalinkRoundTripsEncodedCanonicalId() {
        val ref = HubEntityRef("people", "person", "id/with spaces")
        val uri = HubDeepLinkContract.entityUri(ref, HubDeepLinkContract.ACTION_EDIT)

        val result = HubDeepLinkContract.parse(uri)
        assertTrue(result.isSuccess)
        val target = result.target as HubDeepLinkContract.EntityTarget
        assertEquals(ref, target.ref)
        assertEquals(HubDeepLinkContract.ACTION_EDIT, target.action)
    }

    @Test
    fun contextAndEventPermalinksRoundTrip() {
        val context = HubDeepLinkContract.parse(HubDeepLinkContract.contextUri("ctx-1")).target
        val event = HubDeepLinkContract.parse(HubDeepLinkContract.eventUri("evt-1")).target
        assertEquals("ctx-1", (context as HubDeepLinkContract.ContextTarget).contextId)
        assertEquals("evt-1", (event as HubDeepLinkContract.EventTarget).eventId)
    }

    @Test
    fun sinceWhenCreateRequestPreservesSemanticTimestampChoices() {
        val source = SinceWhenSourceDescriptor(
            entityType = "soldi/transaction",
            entityId = "txn/42",
            defaultCounterTitle = "Coffee & tea",
            timestampSources = listOf(
                SinceWhenTimestampSource("transaction_date", "Transaction date", 1_790_000_000_000, true),
                SinceWhenTimestampSource("added_at", "Added to PH", 1_790_000_123_000),
            ),
        )
        val parsed = HubDeepLinkContract.parse(HubDeepLinkContract.sinceWhenCreateUri(source))
        assertTrue(parsed.isSuccess)
        assertEquals(source, (parsed.target as HubDeepLinkContract.SinceWhenCreateTarget).source)
        assertEquals(false, (parsed.target as HubDeepLinkContract.SinceWhenCreateTarget).startEnabled)
        val enabled = HubDeepLinkContract.parse(HubDeepLinkContract.sinceWhenCreateUri(source, startEnabled = true))
            .target as HubDeepLinkContract.SinceWhenCreateTarget
        assertEquals(true, enabled.startEnabled)
    }

    @Test
    fun searchPreservesIsoRangeAndRepeatedModules() {
        val uri = HubDeepLinkContract.searchUri(
            "2026-09-11T11:15:00+02:00",
            "2026-09-11T11:49:00+02:00",
            listOf("places", "people", "places"),
        )
        val target = HubDeepLinkContract.parse(uri).target as HubDeepLinkContract.SearchTarget
        assertEquals("2026-09-11T11:15:00+02:00", target.fromIso)
        assertEquals("2026-09-11T11:49:00+02:00", target.toIso)
        assertEquals(listOf("people", "places"), target.modules)
    }

    @Test
    fun searchPreservesHumanQueryAndEntityFilter() {
        val uri = HubDeepLinkContract.searchUri(
            modules = listOf("people"),
            query = "Marco Rossi",
            entityKind = "person",
            entityId = "person-1",
        )

        val target = HubDeepLinkContract.parse(uri).target as HubDeepLinkContract.SearchTarget

        assertEquals("Marco Rossi", target.query)
        assertEquals("person", target.entityKind)
        assertEquals("person-1", target.entityId)
    }

    @Test
    fun moduleHistoryUriCreatesImmutableModuleScope() {
        val uri = HubDeepLinkContract.moduleHistoryUri("people")
        val target = HubDeepLinkContract.parse(uri).target as HubDeepLinkContract.SearchTarget

        assertEquals(listOf("people"), target.modules)
        assertEquals("people", target.scopeModuleId)
    }

    @Test
    fun parserRejectsHistoryScopeOutsideRequestedModules() {
        val parsed = HubDeepLinkContract.parse(
            Uri.parse("personalhub://search/v1?module=places&scope_module=people"),
        )

        assertNull(parsed.target)
        assertEquals(HubDeepLinkContract.ParseError.MALFORMED, parsed.error)
    }

    @Test
    fun moduleUriKeepsLegacyShapeAndCentralizesMatching() {
        val uri = HubDeepLinkContract.moduleUri(
            "timer",
            "quickEventTemplateId" to "42",
            "optional" to null,
        )
        assertEquals("personalhub://module/timer?quickEventTemplateId=42", uri.toString())
        assertTrue(HubDeepLinkContract.isModuleUri(uri, "timer"))
        assertFalse(HubDeepLinkContract.isModuleUri(uri, "places"))
        assertFalse(HubDeepLinkContract.isModuleUri(Uri.parse("https://module/timer"), "timer"))
    }

    @Test
    fun appLinksReuseExistingReadOnlyTargetsAndEncodedQueries() {
        val links = listOf(
            HubDeepLinkContract.entityUri(HubEntityRef("people", "person", "id/with spaces")),
            HubDeepLinkContract.contextUri("ctx-1"),
            HubDeepLinkContract.eventUri("evt-1"),
            HubDeepLinkContract.searchUri(modules = listOf("people", "places"), query = "synthetic+value"),
            Uri.parse("personalhub://entity/v1/people/person/48?profile=test-digest"),
        )
        for (link in links) {
            val https = requireNotNull(HubDeepLinkContract.appLink(link))
            assertEquals("https", https.scheme)
            assertEquals(HubDeepLinkContract.APP_LINK_HOST, https.host)
            assertEquals(link, HubDeepLinkContract.canonicalUri(https))
            assertEquals(HubDeepLinkContract.parse(link), HubDeepLinkContract.parse(https))
        }
    }

    @Test
    fun appLinksRejectOtherHostsAuthoritiesAndNonReadOnlyRoutes() {
        val bad = listOf(
            "https://ph.danielegalati.com.evil.example/entity/v1/people/person/48",
            "https://ph.danielegalati.com@evil.example/entity/v1/people/person/48",
            "https://user@ph.danielegalati.com/entity/v1/people/person/48",
            "https://ph.danielegalati.com:443/entity/v1/people/person/48",
            "https://ph.danielegalati.com/entity/v1/people/person/48#fragment",
            "https://ph.danielegalati.com/since_when/v1/create?source=%7B%7D",
            "https://ph.danielegalati.com/entity/v1/people/person/48?action=delete",
            "https://ph.danielegalati.com/entity/v1/people/person/48?action=edit&action=view",
            "https://ph.danielegalati.com/entity/v2/people/person/48",
        )
        for (link in bad) assertFalse(link, HubDeepLinkContract.parse(Uri.parse(link)).isSuccess)
        assertNull(HubDeepLinkContract.appLink(Uri.parse("personalhub://since_when/v1/create?source=%7B%7D")))
    }

    @Test
    fun parserRejectsUnknownVersionAndDestructiveAction() {
        val old = HubDeepLinkContract.parse(Uri.parse("personalhub://entity/v2/people/person/48"))
        assertNull(old.target)
        assertEquals(HubDeepLinkContract.ParseError.UNSUPPORTED_VERSION, old.error)

        val destructive = HubDeepLinkContract.parse(Uri.parse("personalhub://entity/v1/people/person/48?action=delete"))
        assertNull(destructive.target)
        assertEquals(HubDeepLinkContract.ParseError.UNSUPPORTED_ACTION, destructive.error)
    }
}
