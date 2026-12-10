package io.github.mds08011.stow

import android.content.Context
import io.github.mds08011.stow.wearcommon.VikunjaTaskClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * User-configured, opt-in settings for generic HTTPS Webhook Drop, optional Vikunja task capture,
 * and the pure-Tailscale / HTTPS Wrist Reply Bridge. All fields default blank/off.
 */
object BridgeConfig {

    private const val PREF_DROP_WEBHOOK_URL = "bridge_drop_webhook_url"
    private const val PREF_BEARER_TOKEN = "bridge_bearer_token"
    private const val PREF_AUTO_DROP_WATCH = "bridge_auto_drop_watch"
    private const val PREF_VIKUNJA_URL = "bridge_vikunja_url"
    private const val PREF_VIKUNJA_TOKEN = "bridge_vikunja_token"
    private const val PREF_VIKUNJA_PROJECT_ID = "bridge_vikunja_project_id"
    private const val PREF_BRIDGE_SSE_URL = "bridge_sse_url"
    private const val PREF_BRIDGE_ENABLED = "bridge_enabled"

    data class Snapshot(
        val dropWebhookUrl: String,
        val bearerToken: String,
        val autoDropWatchNotes: Boolean,
        val vikunjaUrl: String,
        val vikunjaToken: String,
        val vikunjaProjectId: Int,
        val bridgeSseUrl: String,
        val bridgeEnabled: Boolean
    ) {
        val hasValidDropWebhook: Boolean
            get() = isValidHttpsUrl(dropWebhookUrl)

        val hasValidBridgeSse: Boolean
            get() = isValidHttpsUrl(bridgeSseUrl)

        val vikunjaConfig: VikunjaTaskClient.Config?
            get() = VikunjaTaskClient.Config(vikunjaUrl, vikunjaToken, vikunjaProjectId)
                .takeIf { it.isValid }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): Snapshot {
        val p = prefs(context)
        return Snapshot(
            dropWebhookUrl = p.getString(PREF_DROP_WEBHOOK_URL, "").orEmpty().trim(),
            bearerToken = p.getString(PREF_BEARER_TOKEN, "").orEmpty().trim(),
            autoDropWatchNotes = p.getBoolean(PREF_AUTO_DROP_WATCH, true),
            vikunjaUrl = p.getString(PREF_VIKUNJA_URL, "").orEmpty().trim(),
            vikunjaToken = p.getString(PREF_VIKUNJA_TOKEN, "").orEmpty().trim(),
            vikunjaProjectId = p.getInt(PREF_VIKUNJA_PROJECT_ID, 0).coerceAtLeast(0),
            bridgeSseUrl = p.getString(PREF_BRIDGE_SSE_URL, "").orEmpty().trim(),
            bridgeEnabled = p.getBoolean(PREF_BRIDGE_ENABLED, false)
        )
    }

    fun save(context: Context, snapshot: Snapshot) {
        prefs(context).edit()
            .putString(PREF_DROP_WEBHOOK_URL, snapshot.dropWebhookUrl.trim())
            .putString(PREF_BEARER_TOKEN, snapshot.bearerToken.trim())
            .putBoolean(PREF_AUTO_DROP_WATCH, snapshot.autoDropWatchNotes)
            .putString(PREF_VIKUNJA_URL, snapshot.vikunjaUrl.trim())
            .putString(PREF_VIKUNJA_TOKEN, snapshot.vikunjaToken.trim())
            .putInt(PREF_VIKUNJA_PROJECT_ID, snapshot.vikunjaProjectId.coerceAtLeast(0))
            .putString(PREF_BRIDGE_SSE_URL, snapshot.bridgeSseUrl.trim())
            .putBoolean(PREF_BRIDGE_ENABLED, snapshot.bridgeEnabled && isValidHttpsUrl(snapshot.bridgeSseUrl))
            .apply()
    }

    fun isValidHttpsUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.host.isNotBlank()
    }

    /**
     * Verifies two HTTPS URLs share scheme, host, and port so an incoming SSE event's reply_url
     * can never redirect the user's bearer token to a different origin.
     */
    fun sameOrigin(baseUrl: String?, targetUrl: String?): Boolean {
        val base = baseUrl?.trim()?.toHttpUrlOrNull() ?: return false
        val target = targetUrl?.trim()?.toHttpUrlOrNull() ?: return false
        return base.isHttps &&
            target.isHttps &&
            base.host.equals(target.host, ignoreCase = true) &&
            base.port == target.port
    }
}
