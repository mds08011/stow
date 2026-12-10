package io.github.mds08011.stow.wear

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import io.github.mds08011.stow.wear.databinding.ActivityWearMainBinding
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Single circular control screen for Stow Wear.
 *
 * Launched directly or from the Wear OS Tile / watch-face Complication (with [EXTRA_AUTO_START]
 * set so one tap on the watch face or Tile starts recording immediately without a second tap).
 * Focuses [btnRecord] by default so Wear OS double-pinch triggers record/stop one-handed.
 */
class WearMainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_INTENDED_ACTION = "intended_action"
        const val INTENT_ACTION_START = "start"
        const val INTENT_ACTION_STOP = "stop"
    }

    private lateinit var binding: ActivityWearMainBinding
    private var pendingStartAfterPermission = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            hasRecordPermission()
        if (micGranted && pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            startRecordingService()
        } else {
            pendingStartAfterPermission = false
            renderState()
            if (!micGranted) {
                binding.tvStatus.text = "Mic permission required"
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WearRecordingService.BROADCAST_STATE) {
                renderState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWearMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WearConfigStore.pullFromDataLayerAsync(this)

        binding.btnRecord.setOnClickListener {
            toggleRecording()
        }

        binding.btnMode.setOnClickListener {
            WearRecordingService.toggleTargetMode()
            renderState()
            binding.btnRecord.requestFocus()
        }

        binding.btnRetry.setOnClickListener {
            startForegroundAction(WearRecordingService.ACTION_RETRY_PENDING, forceRetry = true)
        }

        binding.tvStatus.setOnClickListener {
            val full = WearRecordingService.liveLastTranscript?.takeIf { it.isNotBlank() }
                ?: WearCompletedTranscriptStore.findById(this, WearRecordingService.liveLastNoteId)?.rawText
                ?: WearCompletedTranscriptStore.load(this).lastOrNull()?.rawText
            if (!full.isNullOrBlank() && WearRecordingService.liveState == WearRecordingService.LIVE_IDLE) {
                showTranscriptDialog(full)
            }
        }

        if (savedInstanceState == null) {
            handleLaunchIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(WearRecordingService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        renderState()
    }

    override fun onResume() {
        super.onResume()
        // Keep the primary button focused for Wear OS double-pinch gesture activation.
        binding.btnRecord.requestFocus()
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
        binding.chronometer.stop()
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            val intended = intent.getStringExtra(EXTRA_INTENDED_ACTION)
            intent.removeExtra(EXTRA_AUTO_START)
            intent.removeExtra(EXTRA_INTENDED_ACTION)
            when (intended) {
                INTENT_ACTION_START -> if (!WearRecordingService.isCapturing()) toggleRecording()
                INTENT_ACTION_STOP -> if (WearRecordingService.isCapturing()) toggleRecording()
                else -> toggleRecording()
            }
        }
    }

    private fun toggleRecording() {
        if (WearRecordingService.isCapturing()) {
            try {
                startService(
                    Intent(this, WearRecordingService::class.java).apply {
                        action = WearRecordingService.ACTION_STOP
                    }
                )
            } catch (_: Exception) {
                binding.tvStatus.text = "Could not stop — try again"
            }
            return
        }
        if (hasRecordPermission()) {
            startRecordingService()
        } else {
            pendingStartAfterPermission = true
            requestRequiredPermissions()
        }
    }

    private fun startRecordingService() {
        val target = if (WearConfigStore.hasVikunjaConfig(this)) {
            WearRecordingService.liveTargetMode
        } else {
            WearProtocol.TARGET_NOTE
        }
        startForegroundAction(WearRecordingService.ACTION_START, target = target)
    }

    private fun startForegroundAction(
        actionName: String,
        forceRetry: Boolean = false,
        target: String? = null
    ) {
        val intent = Intent(this, WearRecordingService::class.java).apply {
            action = actionName
            if (forceRetry) putExtra(WearRecordingService.EXTRA_FORCE_RETRY, true)
            if (target != null) putExtra(WearRecordingService.EXTRA_TARGET, target)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            binding.tvStatus.text = "Could not start — try again"
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !WearAudioQueueStore.hasAskedNotificationPermission(this)
        ) {
            WearAudioQueueStore.markAskedNotificationPermission(this)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun showTranscriptDialog(text: String) {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (16 * density).toInt()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(padH, padV, padH, padV)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun renderState() {
        val state = WearRecordingService.liveState
        val waitingAudio = WearAudioQueueStore.waitingCount(this)
        val unsyncedText = WearCompletedTranscriptStore.pendingCount(this)
        val hasVikunja = WearConfigStore.hasVikunjaConfig(this)

        when (state) {
            WearRecordingService.LIVE_RECORDING -> {
                binding.tvHeader.visibility = View.GONE
                binding.btnMode.visibility = View.GONE
                binding.chronometer.visibility = View.VISIBLE
                binding.chronometer.base = WearRecordingService.liveStartElapsed
                binding.chronometer.start()
                binding.btnRecord.setBackgroundResource(R.drawable.btn_record_active)
                binding.btnRecord.setImageResource(R.drawable.ic_stop)
                binding.btnRecord.contentDescription = "Stop recording"
                binding.btnRecord.isEnabled = true
                binding.tvStatus.text = if (WearRecordingService.liveTargetMode == WearProtocol.TARGET_TASK && hasVikunja) {
                    "Task · tap to stop"
                } else {
                    "Tap to stop"
                }
                binding.btnRetry.visibility = View.GONE
            }
            WearRecordingService.LIVE_SENDING -> {
                binding.chronometer.stop()
                binding.chronometer.visibility = View.GONE
                binding.tvHeader.visibility = View.VISIBLE
                binding.btnMode.visibility = View.GONE
                binding.btnRecord.setBackgroundResource(R.drawable.btn_record_idle)
                binding.btnRecord.setImageResource(R.drawable.ic_stat_mic)
                binding.btnRecord.contentDescription = "Start recording"
                binding.btnRecord.isEnabled = true
                binding.tvStatus.text = WearRecordingService.liveStatusText
                binding.btnRetry.visibility = View.GONE
            }
            else -> {
                binding.chronometer.stop()
                binding.chronometer.visibility = View.GONE
                binding.tvHeader.visibility = View.VISIBLE
                if (hasVikunja) {
                    binding.btnMode.visibility = View.VISIBLE
                    binding.btnMode.text = if (WearRecordingService.liveTargetMode == WearProtocol.TARGET_TASK) {
                        "Mode: Task"
                    } else {
                        "Mode: Note"
                    }
                } else {
                    binding.btnMode.visibility = View.GONE
                }
                binding.btnRecord.setBackgroundResource(R.drawable.btn_record_idle)
                binding.btnRecord.setImageResource(R.drawable.ic_stat_mic)
                binding.btnRecord.contentDescription = "Start recording"
                binding.btnRecord.isEnabled = true
                binding.tvStatus.text = WearRecordingService.liveStatusText
                when {
                    waitingAudio > 0 -> {
                        binding.btnRetry.visibility = View.VISIBLE
                        binding.btnRetry.text = if (waitingAudio == 1) "Retry 1" else "Retry $waitingAudio"
                    }
                    unsyncedText > 0 -> {
                        binding.btnRetry.visibility = View.VISIBLE
                        binding.btnRetry.text = if (unsyncedText == 1) "Sync 1" else "Sync $unsyncedText"
                    }
                    else -> {
                        binding.btnRetry.visibility = View.GONE
                    }
                }
            }
        }
    }
}
