package io.github.mds08011.stow

import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast

/**
 * Translucent single-frame helper launched by the "Copy" action on Phone Stow's
 * "Transcription ready" notification.
 *
 * Android 10+ silently drops background clipboard writes unless an activity has window
 * focus. Launching this translucent activity grabs focus briefly, copies the saved
 * transcript by entry id (avoiding Intent size limits on long notes), cancels the
 * notification, marks the pending result as already copied (leaving the pending entry id
 * intact so reopening Stow displays the latest note without re-copying), and finishes
 * immediately so the user stays in whichever app they were using.
 */
class QuickCopyActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getStringExtra(RecordingService.EXTRA_ENTRY_ID).isNullOrBlank()) {
            finish()
            return
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            performCopyAndFinish()
        }
    }

    override fun onStop() {
        super.onStop()
        // If interrupted before gaining focus (e.g. cancelled lock-screen unlock),
        // finish so a later unlock does not silently overwrite the clipboard.
        if (!handled && !isChangingConfigurations) {
            finish()
        }
    }

    private fun performCopyAndFinish() {
        handled = true
        val entryId = intent?.getStringExtra(RecordingService.EXTRA_ENTRY_ID).orEmpty()
        val entry = if (entryId.isNotBlank()) TranscriptionHistory.getById(this, entryId) else null
        val text = entry?.displayText().orEmpty()

        var copySucceeded = false
        if (text.isNotBlank()) {
            try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Transcription", text))
                copySucceeded = true
                Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Could not copy — open Stow", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Transcription not found", Toast.LENGTH_SHORT).show()
        }

        if (copySucceeded) {
            val prefs = getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
            if (shouldMarkPendingResultCopied(prefs.getString(RecordingService.PREF_PENDING_RESULT_ID, null), entryId)) {
                // Keep PREF_PENDING_RESULT_ID (and RAW_ONLY) so MainActivity updates the
                // front screen to this note on next open, while suppressing a duplicate copy.
                prefs.edit()
                    .putBoolean(RecordingService.PREF_PENDING_RESULT_COPIED, true)
                    .apply()
                try {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                        .cancel(RecordingService.RESULT_NOTIFICATION_ID)
                } catch (_: Exception) {
                }
            }
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        internal fun shouldMarkPendingResultCopied(pendingId: String?, copiedEntryId: String): Boolean =
            copiedEntryId.isNotBlank() && pendingId == copiedEntryId
    }
}
