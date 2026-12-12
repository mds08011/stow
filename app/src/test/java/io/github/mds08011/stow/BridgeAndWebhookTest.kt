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

    @Test
    fun webhookDropQueue_tracksSingleTaskOwnershipAndPreservesExistingOnCrashReplay() {
        val settledPhoneTask = WebhookDropQueue.Item(
            noteId = "w_task_9",
            text = "Order check valve gaskets",
            recordedAtMillis = 1_700_000_000_000L,
            durationSeconds = 9,
            route = WearProtocol.WATCH_ROUTE_LABEL,
            model = "whisper-large-v3-turbo",
            target = WearProtocol.TARGET_TASK,
            taskCreatedOnWatch = false,
            webhookPending = true,
            vikunjaPending = false,
            taskCreatedOnPhone = true,
            vikunjaTaskId = 512L,
            vikunjaAttempted = true
        )
        val roundTripped = WebhookDropQueue.parse(WebhookDropQueue.serialize(listOf(settledPhoneTask)))
        assertEquals(listOf(settledPhoneTask), roundTripped)

        val payload = JSONObject(WebhookDropQueue.buildWebhookPayloadJson(settledPhoneTask))
        assertFalse(payload.getBoolean("task_created_on_watch"))
        assertTrue(payload.getBoolean("task_created_on_phone"))
        assertTrue(payload.getBoolean("task_handled_by_client"))
        assertEquals(512L, payload.getLong("task_id"))

        // Crash replay via enqueueIfAbsent must not re-enable vikunjaPending on an already-settled item.
        val replay = settledPhoneTask.copy(vikunjaPending = true, taskCreatedOnPhone = false, vikunjaTaskId = null)
        val preserved = WebhookDropQueue.enqueueIfAbsent(listOf(settledPhoneTask), replay)
        assertEquals(1, preserved.size)
        assertFalse(preserved.single().vikunjaPending)
        assertTrue(preserved.single().taskCreatedOnPhone)
        assertEquals(512L, preserved.single().vikunjaTaskId)
    }

    @Test
    fun wristReplyQueue_roundTripsPrunesExpiredAndClassifiesHttpStatus() {
        val valid = WristReplyQueue.PendingReply(
            requestId = "req-1",
            replyUrl = "https://box.example.ts.net/reply",
            action = "reply",
            replyText = "Ship it",
            repliedAtMillis = 1_700_000_100_000L,
            expiresAtMillis = 1_700_000_500_000L,
            notificationId = 30001
        )
        val expired = valid.copy(
            requestId = "req-2",
            expiresAtMillis = 1_700_000_050_000L,
            notificationId = 30002
        )
        val q = WristReplyQueue.enqueue(WristReplyQueue.enqueue(emptyList(), valid), expired)
        assertEquals(q, WristReplyQueue.parse(WristReplyQueue.serialize(q)))

        val (stillValid, pruned) = WristReplyQueue.pruneExpired(q, nowMillis = 1_700_000_200_000L)
        assertEquals(listOf(valid), stillValid)
        assertEquals(listOf(expired), pruned)

        assertEquals(WristReplyQueue.SendOutcome.SENT, WristReplyQueue.classifyHttpStatus(200))
        assertEquals(WristReplyQueue.SendOutcome.ALREADY_ACCEPTED, WristReplyQueue.classifyHttpStatus(409))
        assertEquals(WristReplyQueue.SendOutcome.EXPIRED, WristReplyQueue.classifyHttpStatus(410))
        assertEquals(WristReplyQueue.SendOutcome.RETRYABLE_ERROR, WristReplyQueue.classifyHttpStatus(429))
        assertEquals(WristReplyQueue.SendOutcome.RETRYABLE_ERROR, WristReplyQueue.classifyHttpStatus(503))
        assertEquals(WristReplyQueue.SendOutcome.PERMANENT_ERROR, WristReplyQueue.classifyHttpStatus(400))

        val ids = WristReplyQueue.recordRepliedId(null, "req-1,special")
        assertTrue(WristReplyQueue.isRepliedId(ids, "req-1,special"))
        assertFalse(WristReplyQueue.isRepliedId(ids, "req-1"))
        assertFalse(WristReplyQueue.isRepliedId(ids, "req-2"))
    }
}
