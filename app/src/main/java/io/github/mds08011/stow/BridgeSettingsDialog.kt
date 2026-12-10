package io.github.mds08011.stow

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Opt-in settings dialog for generic HTTPS Webhook Drop, optional Vikunja task capture
 * (including standalone LTE watch tasks), and the pure-Tailscale / HTTPS Wrist Reply Bridge.
 */
object BridgeSettingsDialog {

    fun show(context: Context) {
        val current = BridgeConfig.load(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 32, 50, 16)
        }

        fun addHeading(text: String) {
            layout.addView(
                TextView(context).apply {
                    this.text = text
                    textSize = 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding(0, 20, 0, 6)
                }
            )
        }

        fun addHint(text: String) {
            layout.addView(
                TextView(context).apply {
                    this.text = text
                    textSize = 12f
                    setPadding(4, 4, 4, 8)
                }
            )
        }

        fun addUrlField(value: String, hint: String): EditText = EditText(context).apply {
            setText(value)
            this.hint = hint
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layout.addView(this)
        }

        fun addSecretField(value: String, hint: String): EditText = EditText(context).apply {
            setText(value)
            this.hint = hint
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layout.addView(this)
        }

        // Section 1: Webhook Drop (watch -> phone -> HTTPS endpoint)
        addHeading("Webhook Drop (HTTPS)")
        val dropUrlInput = addUrlField(current.dropWebhookUrl, "https://your-host.ts.net/drop")
        val bearerInput = addSecretField(current.bearerToken, "Bearer token (shared with Bridge)")
        val autoDropCheckbox = CheckBox(context).apply {
            text = "Auto-drop watch transcripts to webhook"
            isChecked = current.autoDropWatchNotes
            setPadding(0, 8, 0, 0)
        }
        layout.addView(autoDropCheckbox)
        addHint("Forwards watch notes as JSON over HTTPS (e.g. Tailscale Serve) with offline retry.")

        val pendingDrops = WebhookDropClient.pendingCount(context)
        if (pendingDrops > 0) {
            val retryButton = Button(context).apply {
                text = "Retry $pendingDrops pending drop${if (pendingDrops == 1) "" else "s"}"
                setOnClickListener {
                    isEnabled = false
                    text = "Flushing…"
                    WebhookDropClient.flushAsync(context) { remaining ->
                        post {
                            if (remaining == 0) {
                                text = "All pending drops sent"
                            } else {
                                isEnabled = true
                                text = "Retry $remaining pending drop${if (remaining == 1) "" else "s"}"
                            }
                        }
                    }
                }
            }
            layout.addView(retryButton)
        }

        // Section 2: Optional Vikunja direct task capture (synced to watch for LTE mode)
        addHeading("Vikunja Task Capture (optional)")
        val vikunjaUrlInput = addUrlField(current.vikunjaUrl, "https://app.vikunja.cloud")
        val vikunjaTokenInput = addSecretField(current.vikunjaToken, "Vikunja API token")
        val vikunjaProjectInput = EditText(context).apply {
            setText(if (current.vikunjaProjectId > 0) current.vikunjaProjectId.toString() else "")
            hint = "Default project ID (e.g. 1)"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        layout.addView(vikunjaProjectInput)
        addHint("Syncs to Stow Wear so you can switch to Task mode and capture tasks directly over LTE.")

        // Section 3: Pure-Tailscale / HTTPS Wrist Reply Bridge (SSE -> RemoteInput)
        addHeading("Wrist Reply Bridge (SSE)")
        val bridgeSseInput = addUrlField(current.bridgeSseUrl, "https://your-host.ts.net/events")
        val bridgeEnabledCheckbox = CheckBox(context).apply {
            text = "Enable Wrist Reply Bridge (${WristBridgeService.connectionStatus})"
            isChecked = current.bridgeEnabled
            setPadding(0, 8, 0, 0)
        }
        layout.addView(bridgeEnabledCheckbox)
        addHint("Holds an opt-in HTTPS SSE stream and mirrors prompts to your watch with native voice Reply.")

        val dialog = AlertDialog.Builder(context)
            .setTitle("Webhook & Wrist Bridge")
            .setView(ScrollView(context).apply { addView(layout) })
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val dropUrl = dropUrlInput.text.toString().trim()
                val sseUrl = bridgeSseInput.text.toString().trim()
                val vkUrl = vikunjaUrlInput.text.toString().trim()
                val vkProjectId = vikunjaProjectInput.text.toString().trim().toIntOrNull() ?: 0

                var valid = true
                if (dropUrl.isNotEmpty() && !BridgeConfig.isValidHttpsUrl(dropUrl)) {
                    dropUrlInput.error = "Must start with https://"
                    valid = false
                } else {
                    dropUrlInput.error = null
                }
                if (sseUrl.isNotEmpty() && !BridgeConfig.isValidHttpsUrl(sseUrl)) {
                    bridgeSseInput.error = "Must start with https://"
                    valid = false
                } else {
                    bridgeSseInput.error = null
                }
                if (vkUrl.isNotEmpty() && !BridgeConfig.isValidHttpsUrl(vkUrl)) {
                    vikunjaUrlInput.error = "Must start with https://"
                    valid = false
                } else {
                    vikunjaUrlInput.error = null
                }
                if (!valid) {
                    Toast.makeText(context, "Fix invalid https:// URL before saving", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val updated = BridgeConfig.Snapshot(
                    dropWebhookUrl = dropUrl,
                    bearerToken = bearerInput.text.toString().trim(),
                    autoDropWatchNotes = autoDropCheckbox.isChecked,
                    vikunjaUrl = vkUrl,
                    vikunjaToken = vikunjaTokenInput.text.toString().trim(),
                    vikunjaProjectId = vkProjectId.coerceAtLeast(0),
                    bridgeSseUrl = sseUrl,
                    bridgeEnabled = bridgeEnabledCheckbox.isChecked
                )
                BridgeConfig.save(context, updated)
                WearConfigSync.sync(context, force = true)
                WristBridgeService.syncState(context)
                WebhookDropClient.flushAsync(context)
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
