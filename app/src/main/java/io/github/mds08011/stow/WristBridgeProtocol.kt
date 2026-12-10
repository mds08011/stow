package io.github.mds08011.stow

import org.json.JSONObject

/**
 * Wire protocol for the opt-in HTTPS / Tailscale Wrist Reply Bridge.
 *
 * Server -> Phone Stow (SSE `event: prompt` data JSON):
 *   {"id":"req-1","title":"Agent","body":"Merge branch?","reply_url":"https://.../reply","actions":["Approve","Hold"]}
 *
 * Phone Stow -> Server (HTTPS POST to same-origin `reply_url`):
 *   {"id":"req-1","action":"reply","reply_text":"Ship it","replied_at":1700000000000}
 */
object WristBridgeProtocol {

    const val MAX_QUICK_ACTIONS = 2
    const val ACTION_REPLY = "reply"

    data class PromptEvent(
        val id: String,
        val title: String,
        val body: String,
        val replyUrl: String,
        val actions: List<String>,
        val expiresAtMillis: Long = 0L
    )

    fun parsePromptEvent(json: String?, bridgeBaseUrl: String?): PromptEvent? {
        if (json.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(json)
            val id = optString(obj, "id")
            val body = optString(obj, "body")
            val replyUrl = optString(obj, "reply_url")
            if (id.isEmpty() || body.isEmpty() || replyUrl.isEmpty()) return null
            if (!BridgeConfig.sameOrigin(bridgeBaseUrl, replyUrl)) return null

            val title = optString(obj, "title").ifEmpty { "Stow Bridge" }
            val actions = mutableListOf<String>()
            val arr = obj.optJSONArray("actions")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (actions.size >= MAX_QUICK_ACTIONS) break
                    val label = if (arr.isNull(i)) "" else arr.optString(i, "").trim()
                    if (label.isNotEmpty() && label !in actions) {
                        actions.add(label.take(32))
                    }
                }
            }
            val expiresAt = obj.optLong("expires_at", 0L).coerceAtLeast(0L)
            PromptEvent(
                id = id.take(64),
                title = title.take(80),
                body = body.take(1000),
                replyUrl = replyUrl,
                actions = actions,
                expiresAtMillis = expiresAt
            )
        } catch (_: Exception) {
            null
        }
    }

    fun buildReplyJson(
        requestId: String,
        action: String,
        replyText: String,
        repliedAtMillis: Long
    ): String = JSONObject()
        .put("id", requestId)
        .put("action", action)
        .put("reply_text", replyText)
        .put("replied_at", repliedAtMillis)
        .toString()

    /** Stable non-zero Android notification id in a dedicated range [30000, 39999]. */
    fun notificationIdFor(requestId: String): Int {
        val hash = requestId.hashCode() and 0x7fffffff
        return 30000 + (hash % 10000)
    }

    private fun optString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()
}
