package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkflowyProjectionTransportTest {
    @Test fun moveChangesPriorityEvenIfInsertionOrderInRestIsUnchanged() {
        val api = WorkflowyProjectionTransport(ApplicationProvider.getApplicationContext<Context>())
        val raw = """{"nodes":[
          {"id":"00000000-0000-0000-0000-000000000003","name":"Third","priority":300},
          {"id":"00000000-0000-0000-0000-000000000001","name":"First","priority":100,"completed":true},
          {"id":"00000000-0000-0000-0000-000000000002","name":"Second","priority":200}
        ]}"""
        val nodes = api.orderedChildren(raw)
        assertEquals(listOf("First", "Second", "Third"), nodes.map { it.name })
        assertTrue(nodes.first().completed)
    }

    @Test fun retryAfterUsesServerDeadlineWithoutRevealingResponseBody() {
        val at = Instant.parse("2026-12-24T11:00:00Z").toEpochMilli()
        assertEquals(at + 120_000L, workflowyRetryAt(429, "120", at))
        assertEquals(at + 120_000L, workflowyRetryAt(503, "Thu, 24 Dec 2026 11:02:00 GMT", at))
        assertEquals(at + 60_000L, workflowyRetryAt(429, "bad response", at))
        assertEquals(at + 60_000L, workflowyRetryAt(429, Long.MAX_VALUE.toString(), at))
        assertNull(workflowyRetryAt(401, "108", at))
    }

    @Test fun readOriginalAndMirrorIndependentlyAndIgnoreJsonNulls() {
        val api = WorkflowyProjectionTransport(ApplicationProvider.getApplicationContext<Context>())
        val source = "00000000-0000-0000-0000-000000000001"
        val id = "00000000-0000-0000-0000-000000000002"
        val original = api.node(JSONObject("""{"id":"$source","name":"Reading","note":null,
            "data":{"mirror":{"mirror_ids":["$id"]}}}"""))
        assertNull(original.mirrorOrigin)
        assertEquals("", original.note)
        assertFalse(original.completed)
        val location = api.node(JSONObject("""{"id":"$id","name":null,"completed":true,
            "data":{"mirror":{"origin_id":"$source"}}}"""))
        assertEquals(source, location.mirrorOrigin)
        assertEquals("", location.name)
        assertTrue(location.completed)
        assertTrue(runCatching { api.node(JSONObject("""{"id":"$id","data":{"mirror":{"origin_id":"bad"}}}""")) }.isFailure)
    }
}
