package io.github.mds08011.stow.wear

import android.content.Context
import android.os.PowerManager
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Receives status replies from Phone Stow and automatically flushes queued watch recordings
 * whenever Phone Stow comes back into Bluetooth range.
 */
class WearStatusListenerService : WearableListenerService() {

    companion object {
        private const val AUTO_FLUSH_WAKELOCK_MS = 2L * 60 * 1000
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != WearProtocol.STATUS_MESSAGE_PATH) return
        val status = WearProtocol.decodeStatus(messageEvent.data) ?: return
        WearRecordingService.onPhoneStatus(applicationContext, status)
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name != WearProtocol.CAPABILITY_PHONE_RECEIVER) return
        if (capabilityInfo.nodes.isEmpty()) return
        if (WearRecordingService.liveState != WearRecordingService.LIVE_IDLE) return
        if (WearAudioQueueStore.waitingCount(applicationContext) == 0) return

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
