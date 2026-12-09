package io.github.mds08011.stow.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Holds the Groq API key and Jargon Dictionary synced from Phone Stow over Wearable DataClient,
 * enabling standalone LTE/Wi-Fi transcription when the phone is out of range.
 *
 * Tracks [PREF_UPDATED_AT] monotonically inside a synchronized save so a delayed startup pull
 * can never overwrite a newer live DataChanged update.
 */
object WearConfigStore {

    private const val TAG = "StowWearConfig"
    private const val PREFS_NAME = "StowWearPrefs"
    private const val PREF_API_KEY = "synced_api_key"
    private const val PREF_JARGON = "synced_jargon"
    private const val PREF_UPDATED_AT = "synced_updated_at"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getApiKey(context: Context): String =
        prefs(context).getString(PREF_API_KEY, "").orEmpty().trim()

    @Synchronized
    fun getJargon(context: Context): String =
        prefs(context).getString(PREF_JARGON, "").orEmpty().trim()

    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotBlank()

    @Synchronized
    fun save(context: Context, apiKey: String, jargon: String, updatedAtMillis: Long = 0L) {
        val p = prefs(context)
        val currentUpdated = p.getLong(PREF_UPDATED_AT, 0L)
        if (updatedAtMillis > 0L && updatedAtMillis < currentUpdated) {
            return
        }
        val nextUpdated = if (updatedAtMillis > 0L) updatedAtMillis else currentUpdated
        p.edit()
            .putString(PREF_API_KEY, apiKey.trim())
            .putString(PREF_JARGON, jargon.trim())
            .putLong(PREF_UPDATED_AT, nextUpdated)
            .apply()
    }

    /**
     * Pulls any already-published config DataItem from Wearable DataClient across all nodes
     * so a freshly installed watch picks up Phone Stow's key/jargon immediately on first launch.
     */
    fun pullFromDataLayerAsync(context: Context) {
        val appContext = context.applicationContext
        try {
            Wearable.getDataClient(appContext).dataItems
                .addOnSuccessListener { buffer ->
                    try {
                        for (item in buffer) {
                            if (item.uri.path == WearProtocol.CONFIG_DATA_PATH) {
                                val dataMap = DataMapItem.fromDataItem(item).dataMap
                                val key = dataMap.getString(WearProtocol.CONFIG_KEY_API_KEY, "").orEmpty()
                                val jargon = dataMap.getString(WearProtocol.CONFIG_KEY_JARGON, "").orEmpty()
                                val updatedAt = dataMap.getLong(WearProtocol.CONFIG_KEY_UPDATED_AT, 0L)
                                save(appContext, key, jargon, updatedAt)
                                Log.i(TAG, "Pulled synced config from Data Layer (hasKey=${key.isNotBlank()})")
                            }
                        }
                    } finally {
                        buffer.release()
                    }
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Config pull failed", e)
                }
        } catch (e: Exception) {
            Log.w(TAG, "Config pull unavailable", e)
        }
    }
}
