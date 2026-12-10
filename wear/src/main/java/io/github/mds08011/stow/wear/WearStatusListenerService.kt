package io.github.mds08011.stow.wear

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Receives status replies and config updates from Phone Stow, and automatically flushes queued
 * watch audio or standalone transcripts whenever Phone Stow comes back into Bluetooth range.
 */
class WearStatusListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "StowWearStatusListener"
        private const val AUTO_FLUSH_WAKELOCK_MS = 2L * 60 * 1000
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != WearProtocol.STATUS_MESSAGE_PATH) return
        val status = WearProtocol.decodeStatus(messageEvent.data) ?: return
        WearRecordingService.onPhoneStatus(applicationContext, status)
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val appContext = applicationContext
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == WearProtocol.CONFIG_DATA_PATH
            ) {
                try {
                    val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                    val apiKey = dataMap.getString(WearProtocol.CONFIG_KEY_API_KEY, "").orEmpty()
                    val jargon = dataMap.getString(WearProtocol.CONFIG_KEY_JARGON, "").orEmpty()
                    val updatedAt = dataMap.getLong(WearProtocol.CONFIG_KEY_UPDATED_AT, 0L)
                    val vikunjaUrl = dataMap.getString(WearProtocol.CONFIG_KEY_VIKUNJA_URL, "").orEmpty()
                    val vikunjaToken = dataMap.getString(WearProtocol.CONFIG_KEY_VIKUNJA_TOKEN, "").orEmpty()
                    val vikunjaProjectId = dataMap.getInt(WearProtocol.CONFIG_KEY_VIKUNJA_PROJECT_ID, 0)
                    val hadKey = WearConfigStore.hasApiKey(appContext)
                    WearConfigStore.save(
                        appContext,
                        apiKey,
                        jargon,
                        updatedAt,
                        vikunjaUrl,
                        vikunjaToken,
                        vikunjaProjectId
                    )
                    WearRecordingService.broadcastUpdate(appContext)
                    Log.i(TAG, "Saved synced config from phone (hasKey=${apiKey.isNotBlank()}, hasVikunja=${vikunjaUrl.isNotBlank()})")
                    if (!hadKey && apiKey.isNotBlank() &&
                        WearRecordingService.liveState == WearRecordingService.LIVE_IDLE &&
                        WearAudioQueueStore.waitingCount(appContext) > 0
                    ) {
                        val result = PhoneTransferClient.flushQueue(appContext, forceRetryAwaitingAck = false)
                        WearRecordingService.notifyAutoFlushResult(appContext, result)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed reading synced config DataItem", e)
                }
            }
        }
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name != WearProtocol.CAPABILITY_PHONE_RECEIVER) return
        if (capabilityInfo.nodes.isEmpty()) return
        if (WearRecordingService.liveState != WearRecordingService.LIVE_IDLE) return
        val hasWork = WearAudioQueueStore.waitingCount(applicationContext) > 0 ||
            WearCompletedTranscriptStore.pendingCount(applicationContext) > 0
        if (!hasWork) return

        val appContext = applicationContext
        val wakeLock = try {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StowWear:AutoFlush")
                .apply {
                    setReferenceCounted(false)
                    acquire(AUTO_FLUSH_WAKELOCK_MS)
                }
        } catch (_: Exception) {
            null
        }
        try {
            val result = PhoneTransferClient.flushQueue(appContext, forceRetryAwaitingAck = false)
            WearRecordingService.notifyAutoFlushResult(appContext, result)
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Exception) {
            }
        }
    }
}
