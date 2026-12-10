package io.github.mds08011.stow

import io.github.mds08011.stow.wearcommon.WearProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeAndWebhookTest {

    @Test
    fun bridgeConfig_validatesHttpsAndSameOrigin() {
        assertTrue(BridgeConfig.isValidHttpsUrl("https://box.example.ts.net/drop"))
        assertFalse(BridgeConfig.isValidHttpsUrl("http://box.example.ts.net/drop"))
        assertFalse(BridgeConfig.isValidHttpsUrl(""))

        assertTrue(
            BridgeConfig.sameOrigin(
                "https://box.example.ts.net/events",
                "https://box.example.ts.net/reply"
            )
        )
        assertFalse(
            BridgeConfig.sameOrigin(
                "https://box.example.ts.net/events",
                "https://evil.example.com/reply"
            )
        )
        assertFalse(
            BridgeConfig.sameOrigin(
                "https://box.example.ts.net:8443/events",
                "https://box.example.ts.net:9443/reply"
            )
        )
    }

    @Test
    fun webhookDropQueue_roundTripsDeduplicatesAndCaps() {
        val first = WebhookDropQueue.Item(
            noteId = "w_1",
            text = "Order 12 in ductile iron pipe",
            recordedAtMillis = 1_700_000_000_000L,
            durationSeconds = 11,
            route = WearProtocol.WATCH_ROUTE_LABEL,
            model = "whisper-large-v3-turbo",
            target = WearProtocol.TARGET_TASK,
            taskCreatedOnWatch = false,
            webhookPending = true,
            vikunjaPending = true
        )
        val q1 = WebhookDropQueue.enqueue(emptyList(), first)
        val parsed = WebhookDropQueue.parse(WebhookDropQueue.serialize(q1))
        assertEquals(listOf(first), parsed)

        val payload = JSONObject(WebhookDropQueue.buildWebhookPayloadJson(first))
        assertEquals("w_1", payload.getString("note_id"))
        assertEquals("task", payload.getString("target"))
        assertFalse(payload.getBoolean("task_created_on_watch"))

        // Duplicate noteId replaces the earlier entry rather than creating duplicates.
        val replaced = first.copy(text = "Updated pipe note")
        val q2 = WebhookDropQueue.enqueue(q1, replaced)
        assertEquals(1, q2.size)
        assertEquals("Updated pipe note", q2.first().text)

        // Queue caps at MAX_ITEMS (50), keeping the newest items.
        var capped = emptyList<WebhookDropQueue.Item>()
        for (i in 1..60) {
            capped = WebhookDropQueue.enqueue(capped, first.copy(noteId = "w_$i"))
        }
        assertEquals(WebhookDropQueue.MAX_ITEMS, capped.size)
        assertEquals("w_11", capped.first().noteId)
        assertEquals("w_60", capped.last().noteId)

        // Updating both flags to false removes the item.
        val cleared = WebhookDropQueue.updateOrRemove(
            q1,
            first.copy(webhookPending = false, vikunjaPending = false)
        )
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun uploadQueue_preservesWatchMetadataAcrossSerialization() {
        val watchItem = UploadQueue.Item(
            path = "/tmp/audio_watch_w1.m4a",
            durationSeconds = 19,
            addedAtMillis = 1_700_000_050_000L,
            watchNoteId = "w1",
            watchNodeId = "node_abc",
            watchTarget = WearProtocol.TARGET_TASK,
            recordedAtMillis = 1_700_000_000_000L
        )
        val roundTripped = UploadQueue.parse(UploadQueue.serialize(listOf(watchItem)))
        assertEquals(listOf(watchItem), roundTripped)
    }

    @Test
    fun wristBridgeProtocol_parsesValidPromptAndRejectsCrossOriginReplyUrl() {
        val baseUrl = "https://box.example.ts.net/events"
        val validJson = """
            {
              "id": "req-42",
              "title": "Build Check",
              "body": "Ship v2.9.0?",
              "reply_url": "https://box.example.ts.net/reply",
              "actions": ["Approve", "Hold", "ExtraIgnored"],
              "expires_at": 1700000999000
            }
        """.trimIndent()
        val parsed = WristBridgeProtocol.parsePromptEvent(validJson, baseUrl)
        assertEquals("req-42", parsed?.id)
        assertEquals("Build Check", parsed?.title)
        assertEquals("Ship v2.9.0?", parsed?.body)
        assertEquals(listOf("Approve", "Hold"), parsed?.actions)
        assertEquals(1_700_000_999_000L, parsed?.expiresAtMillis)

        val spoofedOrigin = """
            {
              "id": "req-43",
              "title": "Spoof",
              "body": "Steal token",
              "reply_url": "https://attacker.example.com/reply"
            }
        """.trimIndent()
        assertNull(WristBridgeProtocol.parsePromptEvent(spoofedOrigin, baseUrl))

        val replyJson = JSONObject(
            WristBridgeProtocol.buildReplyJson("req-42", "reply", "Go ahead", 1_700_000_123_000L)
        )
        assertEquals("req-42", replyJson.getString("id"))
        assertEquals("reply", replyJson.getString("action"))
        assertEquals("Go ahead", replyJson.getString("reply_text"))
        assertEquals(1_700_000_123_000L, replyJson.getLong("replied_at"))
    }
}
