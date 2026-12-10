package io.github.mds08011.stow

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Syncs Phone Stow's Groq API key and Jargon Dictionary to the paired watch over Wearable
 * DataClient so Stow Wear can transcribe directly over LTE/Wi-Fi when the phone is left behind.
 *
 * Deduplication is per-process in memory (never persisted in Auto Backup prefs) so restoring
 * Stow onto a new phone always publishes fresh config into the new Wear Data Layer.
 */
object WearConfigSync {

    private const val TAG = "StowWearConfigSync"

    @Volatile
    private var lastSyncedFingerprint: String? = null

    fun sync(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString("api_key", "").orEmpty().trim()
        val jargon = prefs.getString("api_jargon", "").orEmpty().trim()
        val bridge = BridgeConfig.load(appContext)
        val vk = bridge.vikunjaConfig
        val vkUrl = vk?.baseUrl.orEmpty()
        val vkToken = vk?.token.orEmpty()
        val vkProjectId = vk?.projectId ?: 0
        val fingerprint = "${apiKey.hashCode()}:${apiKey.length}:${jargon.hashCode()}:${jargon.length}:" +
            "${vkUrl.hashCode()}:${vkToken.hashCode()}:$vkProjectId"

        if (!force && lastSyncedFingerprint == fingerprint) {
            return
        }

        try {
            val request = PutDataMapRequest.create(WearProtocol.CONFIG_DATA_PATH).apply {
                dataMap.putString(WearProtocol.CONFIG_KEY_API_KEY, apiKey)
                dataMap.putString(WearProtocol.CONFIG_KEY_JARGON, jargon)
                dataMap.putString(WearProtocol.CONFIG_KEY_VIKUNJA_URL, vkUrl)
                dataMap.putString(WearProtocol.CONFIG_KEY_VIKUNJA_TOKEN, vkToken)
                dataMap.putInt(WearProtocol.CONFIG_KEY_VIKUNJA_PROJECT_ID, vkProjectId)
                dataMap.putLong(WearProtocol.CONFIG_KEY_UPDATED_AT, System.currentTimeMillis())
            }.asPutDataRequest().setUrgent()

            Wearable.getDataClient(appContext).putDataItem(request)
                .addOnSuccessListener {
                    lastSyncedFingerprint = fingerprint
                    Log.i(TAG, "Synced Stow config to Wear Data Layer (hasKey=${apiKey.isNotEmpty()})")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Wear config sync failed", e)
                }
        } catch (e: Exception) {
            Log.w(TAG, "Wear config sync unavailable", e)
        }
    }
}
