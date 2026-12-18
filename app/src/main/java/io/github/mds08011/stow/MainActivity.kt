package io.github.mds08011.stow

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.util.Linkify
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Chronometer
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var sharedPreferences: SharedPreferences
    private val polisher = TranscriptionPolisher(onResponse = { model, response ->
        GroqUsage.record(applicationContext, model, response.headers, success = response.isSuccessful)
        runOnUiThread { if (!isFinishing && !isDestroyed) refreshUsage() }
    })

    /**
     * Counts a polish request as it goes out. Done here and not inside the polisher,
     * whose request code is shared with the other Stow apps and checked against them.
     * The polisher sends nothing when the model is blank, so neither does this count.
     */
    private fun countPolishRequest(model: String) {
        if (model.isBlank()) return
        try {
            GroqUsage.recordSent(applicationContext, model)
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "usage record failed", e)
        }
    }

    // Registered here, before the activity starts, as the result API requires.
    private val saveBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) writeBackupTo(uri)
        }
    private val openBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importBackupFrom(uri)
        }

    private lateinit var btnRecord: Button
    private lateinit var etTranscription: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvResultLabel: TextView
    private lateinit var resultHeaderRow: LinearLayout
    private lateinit var btnToggleVariant: Button
    private lateinit var resultActionRow: LinearLayout

    private lateinit var btnSettings: ImageButton
    private lateinit var btnInfo: ImageButton
    private lateinit var btnJargon: ImageButton
    private lateinit var tvMicIndicator: TextView
    private lateinit var chronometer: Chronometer
    private lateinit var tvUsage: TextView
    private lateinit var tvVersion: TextView
    private lateinit var btnHistory: Button
    private lateinit var btnPolish: Button
    private lateinit var btnPolishPreset: Button
    private lateinit var btnPauseResume: Button
    private lateinit var btnRetryUpload: Button
    private lateinit var btnCopyResult: Button

    private var isRecording = false
    private var isPaused = false
    /** Route reported by the recorder for the current/most recent take. */
    private var lastRouteLabel: String? = null
    private var lastRouteSampleRate: Int? = null

    private val countdownHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var countdownRunnable: Runnable? = null
    /** How many recordings are waiting behind the Retry button. */
    private var waitingUploads = 0
    /** onStart runs again on every return to the app, and must not stack this dialog. */
    private var unfinishedDialogShowing = false
    /** Watches for signal while the screen is visible. See [watchNetwork]. */
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var lastRawTranscription: String = ""
    private var lastDurationSeconds: Int? = null
    private var lastHistoryEntryId: String? = null
    /** True when the editable result field is showing the polished (or user-chosen polished) text. */
    private var resultShowsPolished = false
    private var isPolishing = false
    private var showingResult = false

    // History browser state preserved across screen rotations.
    private var historyDialog: AlertDialog? = null
    private var historyBrowserOpen = false
    private var historyQuery: String = ""
    private var historyWatchOnly: Boolean = false
    private var historySelectMode: Boolean = false
    private val historySelectedIds = LinkedHashSet<String>()
    private val historySearchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stow-history-search")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RecordingService.BROADCAST_STATE) {
                val state = intent.getStringExtra(RecordingService.EXTRA_STATE)
                val text = intent.getStringExtra(RecordingService.EXTRA_TEXT)

                when (state) {
                    RecordingService.STATE_RECORDING -> {
                        isRecording = true
                        showingResult = false
                        btnRecord.text = "Stop Recording"
                        setStatus(STATUS_RECORDING)
                        etTranscription.setText("")
                        isPaused = false
                        btnRetryUpload.visibility = View.GONE
                        updatePauseButton()
                        btnPolish.isEnabled = false
                        lastRawTranscription = ""
                        lastDurationSeconds = null
                        lastHistoryEntryId = null
                        resultShowsPolished = false
                        showRecordingUi()

                        // The route is resolved from the recorder itself and arrives in a
                        // follow-up STATE_ROUTE broadcast; never inferred from what happens
                        // to be connected.
                        lastRouteLabel = null
                        lastRouteSampleRate = null
                        tvMicIndicator.text = "Mic: checking…"

                        chronometer.base = SystemClock.elapsedRealtime()
                        chronometer.start()
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    RecordingService.STATE_ROUTE -> {
                        lastRouteLabel = intent.getStringExtra(RecordingService.EXTRA_ROUTE_LABEL)
                        lastRouteSampleRate = intent
                            .getIntExtra(RecordingService.EXTRA_ROUTE_SAMPLE_RATE, -1)
                            .takeIf { it > 0 }
                        updateMicIndicator()
                    }
                    RecordingService.STATE_PAUSED -> {
                        isPaused = true
                        updatePauseButton()
                        setStatus(STATUS_PAUSED)
                        // Freeze the display at the elapsed active time.
                        chronometer.stop()
                        val elapsed = intent.getIntExtra(RecordingService.EXTRA_DURATION, 0)
                        chronometer.base = SystemClock.elapsedRealtime() - elapsed * 1000L
                    }
                    RecordingService.STATE_RESUMED -> {
                        isPaused = false
                        updatePauseButton()
                        setStatus(STATUS_RECORDING)
                        val elapsed = intent.getIntExtra(RecordingService.EXTRA_DURATION, 0)
                        chronometer.base = SystemClock.elapsedRealtime() - elapsed * 1000L
                        chronometer.start()
                    }
                    RecordingService.STATE_LOADING -> {
                        isRecording = false
                        isPaused = false
                        updatePauseButton()
                        btnRecord.text = "Start Recording"
                        setStatus(STATUS_UPLOADING)
                        btnPolish.isEnabled = false
                        chronometer.stop()
                        chronometer.base = SystemClock.elapsedRealtime()
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    RecordingService.STATE_SUCCESS -> {
                        val newEntryId = intent.getStringExtra(RecordingService.EXTRA_ENTRY_ID)
                        if (newEntryId != null && newEntryId == lastHistoryEntryId && (showingResult || isPolishing)) {
                            clearPendingResult()
                            refreshRetryButton()
                            return
                        }
                        if (showingResult && lastHistoryEntryId != null && lastHistoryEntryId != newEntryId) {
                            val edited = currentEditableText()
                            if (isUsableTranscription(edited)) {
                                persistEditedResult(edited)
                            }
                        }
                        val transcription = text.orEmpty()
                        lastRawTranscription = transcription
                        val duration = intent.getIntExtra(RecordingService.EXTRA_DURATION, -1)
                        lastDurationSeconds = if (duration >= 0) duration else null

                        // The service already saved this note; adopt its entry rather than
                        // creating a second one, and mark the hand-off as claimed.
                        lastHistoryEntryId = newEntryId
                        val savedEntry = newEntryId?.let { TranscriptionHistory.getById(this@MainActivity, it) }
                        if (savedEntry != null && (savedEntry.routeLabel != null || savedEntry.routeSampleRate != null)) {
                            lastRouteLabel = savedEntry.routeLabel
                            lastRouteSampleRate = savedEntry.routeSampleRate
                        }
                        updateMicIndicator()
                        clearPendingResult()
                        // Not simply hidden: a recording too large to send may still be waiting.
                        refreshRetryButton()

                        val batch = intent.getIntExtra(RecordingService.EXTRA_BATCH_COUNT, 0)
                        if (batch > 1) {
                            Toast.makeText(
                                this@MainActivity,
                                "$batch notes transcribed. The earlier ones are in History.",
                                Toast.LENGTH_LONG
                            ).show()
                        }

                        if (intent.getIntExtra(RecordingService.EXTRA_USAGE, -1) != -1) {
                            refreshUsage()
                        }

                        val skipAutoPolish = intent.getBooleanExtra(RecordingService.EXTRA_SKIP_AUTO_POLISH, false)
                        val alreadyCopied = intent.getBooleanExtra(RecordingService.EXTRA_ALREADY_COPIED, false)
                        if (!skipAutoPolish && isAutoPolishEnabled() && transcription.isNotBlank()) {
                            startPolish(transcription, autoTriggered = true)
                        } else {
                            showEditableResult(
                                displayText = transcription,
                                rawText = transcription,
                                polishedText = null,
                                saveHistory = true,
                                autoCopy = !alreadyCopied
                            )
                            Toast.makeText(
                                this@MainActivity,
                                "Transcription copied — edit if needed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        // After the result is up. Before it, the reason went to the status
                        // line, and showing the result cleared that line again.
                        surfaceHeldError()
                    }
                    RecordingService.STATE_QUIET_DONE -> {
                        // Notes sent without a tap went to History. The screen is left
                        // as it was, so a toast is all that says so.
                        refreshRetryButton()
                        refreshUsage()
                        val failed = intent.getBooleanExtra(RecordingService.EXTRA_FAILED, false)
                        val count = intent.getIntExtra(RecordingService.EXTRA_BATCH_COUNT, 0)
                        if (failed) autoSendFailures++ else if (count > 0) autoSendFailures = 0
                        if (tvStatus.text?.toString() == STATUS_SENDING_WAITING) {
                            // With no result on screen, the line keeps the reason, as a
                            // failure from a tap would. Otherwise the toast is all.
                            setStatus(if (failed) text.orEmpty() else "")
                        }
                        val message = if (failed) {
                            "Waiting notes not sent yet. ${text.orEmpty()}"
                        } else {
                            when (val n = intent.getIntExtra(RecordingService.EXTRA_BATCH_COUNT, 0)) {
                                // Nothing landed, but the run may still have something
                                // to say, such as a waiting note with no speech in it.
                                0 -> text?.takeIf { it.isNotBlank() }
                                1 -> "Signal is back: 1 waiting note was transcribed. It's in History."
                                else -> "Signal is back: $n waiting notes were transcribed. They're in History."
                            }
                        }
                        message?.let { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
                        // A recording Groq refused during a run that otherwise went through.
                        if (!failed) surfaceHeldError()
                        // A note sent while away left a notification that nothing else
                        // clears, since a quiet run hands no result to the screen.
                        if (count > 0) {
                            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                                .cancel(RecordingService.RESULT_NOTIFICATION_ID)
                        }
                    }
                    RecordingService.STATE_ERROR -> {
                        // Shown here, so there is nothing left for onStart to catch up on.
                        RecordingService.liveLastError = null
                        isRecording = false
                        isPaused = false
                        updatePauseButton()
                        btnRecord.text = "Start Recording"
                        showingResult = false
                        showRecordingUi()
                        setStatus(text ?: "An error occurred")
                        refreshRetryButton()
                        btnPolish.isEnabled = false
                        lastRawTranscription = ""
                        lastDurationSeconds = null
                        lastHistoryEntryId = null
                        chronometer.stop()
                        chronometer.base = SystemClock.elapsedRealtime()
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        sharedPreferences = getSharedPreferences("StowPrefs", Context.MODE_PRIVATE)

        btnRecord = findViewById(R.id.btnRecord)
        etTranscription = findViewById(R.id.etTranscription)
        // Disable framework view-state freezing on etTranscription: Android runs
        // onRestoreInstanceState() AFTER onStart(), which otherwise overwrites a newer
        // pending result (or cleared recording box) with stale frozen text. Text and
        // selection are saved/restored explicitly in onCreate() via restoreInstanceState().
        etTranscription.isSaveEnabled = false
        tvStatus = findViewById(R.id.tvStatus)
        tvResultLabel = findViewById(R.id.tvResultLabel)
        resultHeaderRow = findViewById(R.id.resultHeaderRow)
        btnToggleVariant = findViewById(R.id.btnToggleVariant)
        resultActionRow = findViewById(R.id.resultActionRow)
        btnSettings = findViewById(R.id.btnSettings)
        btnInfo = findViewById(R.id.btnInfo)
        btnJargon = findViewById(R.id.btnJargon)
        tvMicIndicator = findViewById(R.id.tvMicIndicator)
        chronometer = findViewById(R.id.chronometer)
        tvUsage = findViewById(R.id.tvUsage)
        usageDefaultColors = tvUsage.textColors
        tvUsage.setOnClickListener { showUsageDetail() }
        tvVersion = findViewById(R.id.tvVersion)
        btnHistory = findViewById(R.id.btnHistory)
        btnPolish = findViewById(R.id.btnPolish)
        btnPolishPreset = findViewById(R.id.btnPolishPreset)
        btnPauseResume = findViewById(R.id.btnPauseResume)
        btnRetryUpload = findViewById(R.id.btnRetryUpload)
        btnCopyResult = findViewById(R.id.btnCopyResult)

        updatePresetButton()
        tvVersion.text = "v${BuildConfig.VERSION_NAME}"
        loadInitialUsage()
        showRecordingUi()
        setStatus("")

        if (getApiKey().isNullOrEmpty()) {
            showApiKeyDialog()
        } else {
            // Only once the app is actually usable — stacking two dialogs on first launch
            // would bury the API key prompt.
            maybeAskBatteryOptimization()
        }

        btnSettings.setOnClickListener { showApiKeyDialog() }
        btnInfo.setOnClickListener { showInfoDialog() }
        btnJargon.setOnClickListener { showJargonDialog() }
        btnHistory.setOnClickListener { showHistoryBrowser() }

        btnCopyResult.setOnClickListener {
            val text = currentEditableText()
            if (text.isBlank()) {
                Toast.makeText(this, "Nothing to copy", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyToClipboard(text)
            persistEditedResult(text)
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        btnPolish.setOnClickListener {
            val raw = lastRawTranscription.ifBlank { currentEditableText() }
            if (!isUsableTranscription(raw)) {
                Toast.makeText(this, "No transcription to polish", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startPolish(raw, autoTriggered = false)
        }

        btnPolishPreset.setOnClickListener { showPresetChooserDialog() }

        btnToggleVariant.setOnClickListener { toggleResultVariant() }

        btnPauseResume.setOnClickListener {
            val action = if (isPaused) RecordingService.ACTION_RESUME else RecordingService.ACTION_PAUSE
            startService(Intent(this, RecordingService::class.java).apply { this.action = action })
        }

        btnRetryUpload.setOnClickListener {
            // Defensive: the countdown disables the button, but never let a tap through
            // early — an premature retry just consumes another rate-limit slot.
            val retryAt = sharedPreferences.getLong(RecordingService.PREF_FAILED_RETRY_AT, 0L)
            if (retryAt > System.currentTimeMillis()) {
                tickRetryCountdown()
                return@setOnClickListener
            }
            dispatchRetryUpload()
        }

        // The only way to reach a recording Groq will not take: share its audio to another
        // app, or drop it. Clear saved audio in Settings deliberately leaves the queue alone.
        btnRetryUpload.setOnLongClickListener {
            showWaitingUploadsMenu()
            true
        }

        restoreInstanceState(savedInstanceState)

        btnRecord.setOnClickListener {
            if (isRecording) {
                stopRecording()
            } else {
                // startRecording() clears the result screen — doing it here instead would
                // wipe the user's text even when the permission request is then denied.
                if (checkPermissions()) {
                    startRecording()
                } else {
                    requestPermissions()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // etTranscription has isSaveEnabled = false so post-onStart framework restoration
        // cannot clobber a newer pending result. Save its text and cursor explicitly here
        // alongside screen mode so rotation keeps in-progress edits.
        outState.putString(STATE_TRANSCRIPTION_TEXT, etTranscription.text?.toString().orEmpty())
        outState.putInt(STATE_TRANSCRIPTION_SEL_START, etTranscription.selectionStart)
        outState.putInt(STATE_TRANSCRIPTION_SEL_END, etTranscription.selectionEnd)
        outState.putBoolean(STATE_SHOWING_RESULT, showingResult)
        outState.putBoolean(STATE_SHOWS_POLISHED, resultShowsPolished)
        outState.putString(STATE_RAW_TRANSCRIPTION, lastRawTranscription)
        outState.putString(STATE_ENTRY_ID, lastHistoryEntryId)
        outState.putString(STATE_STATUS, tvStatus.text?.toString().orEmpty())
        outState.putString(STATE_ROUTE_LABEL, lastRouteLabel)
        lastDurationSeconds?.let { outState.putInt(STATE_DURATION, it) }
        lastRouteSampleRate?.let { outState.putInt(STATE_ROUTE_RATE, it) }
        outState.putBoolean(STATE_HISTORY_OPEN, historyBrowserOpen || historyDialog?.isShowing == true)
        outState.putString(STATE_HISTORY_QUERY, historyQuery)
        outState.putBoolean(STATE_HISTORY_WATCH_ONLY, historyWatchOnly)
        outState.putBoolean(STATE_HISTORY_SELECT_MODE, historySelectMode)
        outState.putStringArrayList(STATE_HISTORY_SELECTED_IDS, ArrayList(historySelectedIds))
    }

    /** Re-enters the result screen after a rotation without re-copying or re-saving. */
    private fun restoreInstanceState(savedInstanceState: Bundle?) {
        val state = savedInstanceState ?: return

        lastRawTranscription = state.getString(STATE_RAW_TRANSCRIPTION).orEmpty()
        lastHistoryEntryId = state.getString(STATE_ENTRY_ID)
        lastDurationSeconds = if (state.containsKey(STATE_DURATION)) {
            state.getInt(STATE_DURATION)
        } else {
            null
        }
        resultShowsPolished = state.getBoolean(STATE_SHOWS_POLISHED, false)
        lastRouteLabel = state.getString(STATE_ROUTE_LABEL)
        lastRouteSampleRate = if (state.containsKey(STATE_ROUTE_RATE)) {
            state.getInt(STATE_ROUTE_RATE)
        } else {
            null
        }
        if (lastRouteLabel != null || lastRouteSampleRate != null) {
            updateMicIndicator()
        }

        if (state.getBoolean(STATE_SHOWING_RESULT, false)) {
            showResultUi()
            btnPolish.isEnabled = lastRawTranscription.isNotBlank()
            updateVariantToggle()
        }
        val savedText = state.getString(STATE_TRANSCRIPTION_TEXT)
        if (savedText != null) {
            etTranscription.setText(savedText)
            val (selStart, selEnd) = clampSelection(
                textLength = savedText.length,
                rawStart = state.getInt(STATE_TRANSCRIPTION_SEL_START, -1),
                rawEnd = state.getInt(STATE_TRANSCRIPTION_SEL_END, -1)
            )
            etTranscription.setSelection(selStart, selEnd)
        }
        // After showResultUi, which clears the status line.
        setStatus(state.getString(STATE_STATUS).orEmpty())

        historyQuery = state.getString(STATE_HISTORY_QUERY).orEmpty()
        historyWatchOnly = state.getBoolean(STATE_HISTORY_WATCH_ONLY, false)
        historySelectMode = state.getBoolean(STATE_HISTORY_SELECT_MODE, false)
        historySelectedIds.clear()
        state.getStringArrayList(STATE_HISTORY_SELECTED_IDS)?.let { historySelectedIds.addAll(it) }
        if (state.getBoolean(STATE_HISTORY_OPEN, false)) {
            historyBrowserOpen = true
            window.decorView.post {
                if (!isFinishing && !isDestroyed && historyDialog?.isShowing != true) {
                    showHistoryBrowser(restoreState = true)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(RecordingService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        sharedPreferences.edit().putBoolean(RecordingService.PREF_UI_VISIBLE, true).apply()
        // The windows are rolling, so the line goes stale while the app is away.
        refreshUsage()
        checkForUpdatesDaily()
        // First: everything below depends on isRecording being true to life.
        syncWithService()
        refreshRetryButton()
        // Last: registering reports the current network at once, which is how Stow coming
        // to the front sends what is waiting.
        watchNetwork()
        WearConfigSync.sync(this)
        WristBridgeService.syncState(this)
        WebhookDropClient.flushAsync(this)
        WristReplyQueue.flushAsync(this)
    }

    override fun onResume() {
        super.onResume()
        // Run after onRestoreInstanceState() so any recreated view state is settled before
        // a pending background or watch result takes the front screen.
        consumePendingResult()
        surfaceHeldError()
        offerUnfinishedRecording()
        showHistoryNoticeIfAny()
    }

    /**
     * Says once, in a dialog, when History's file could not be read in full and was set
     * aside. Until 2.9.0 that happened silently and the next note wrote over the file.
     */
    private fun showHistoryNoticeIfAny() {
        if (isFinishing || isDestroyed) return
        val notice = TranscriptionHistory.consumeLoadNotice(this) ?: return
        AlertDialog.Builder(this)
            .setTitle("History")
            .setMessage(
                "$notice\n\nThe kept file is in Stow's Documents folder on this phone. " +
                    "History → Export or import → Import a backup file can read it back."
            )
            .setPositiveButton("Close", null)
            .show()
    }

    /**
     * Sends the queue without a tap when signal comes back, while Stow is on screen. The
     * callback reports the network as it stands the moment it is registered, so coming to
     * the front with signal counts as signal coming back. It fires only on the change from
     * no usable network to one Android has checked reaches the internet, so a note that
     * keeps failing on a weak signal is not resent every time the bars move.
     *
     * Only while the screen is visible: Android 12 and later will not let an app start
     * the upload service from the background. With Stow closed, the queue waits for the
     * next time it is opened, or for the next recording.
     */
    private fun watchNetwork() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            private var usable = false

            override fun onCapabilitiesChanged(
                network: android.net.Network,
                caps: android.net.NetworkCapabilities
            ) {
                val now = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val cameBack = now && !usable
                usable = now
                if (cameBack) runOnUiThread { maybeAutoSend() }
            }

            override fun onLost(network: android.net.Network) {
                usable = false
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            // Too many callbacks registered, or a restricted profile. Retry is still a tap.
            android.util.Log.w("Stow", "network watch failed", e)
        }
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** Signal is usable: send what is waiting, quietly, if [UploadQueue.shouldAutoSend] agrees. */
    private fun maybeAutoSend() {
        if (isFinishing || isDestroyed || networkCallback == null) return
        val waiting = UploadQueue.load(sharedPreferences).count { java.io.File(it.path).exists() }
        val busy = isRecording || isPolishing || unfinishedDialogShowing ||
            RecordingService.liveState != RecordingService.LIVE_IDLE ||
            RecordingService.uploadInFlight
        val now = System.currentTimeMillis()
        val go = UploadQueue.shouldAutoSend(
            waiting = waiting,
            retryable = sharedPreferences.getBoolean(RecordingService.PREF_FAILED_AUTO_SEND, false),
            busy = busy,
            retryAt = sharedPreferences.getLong(RecordingService.PREF_FAILED_RETRY_AT, 0L),
            lastAutoAt = lastAutoSendAt,
            online = true,
            hasKey = !getApiKey().isNullOrBlank(),
            now = now,
            failuresInARow = autoSendFailures
        )
        if (!go) return
        lastAutoSendAt = now
        dispatchRetryUpload(quiet = true)
    }

    /**
     * Reports an upload failure that no screen has shown yet: one that happened in the
     * background, or while a newer recording had the screen. Its audio is kept and the
     * Retry button offers it. This is the reason. On the status line when that is free,
     * as a toast when a result or a polish is using the screen. Left alone while the
     * service is busy, and reported when it is done.
     */
    private fun surfaceHeldError() {
        if (RecordingService.liveState != RecordingService.LIVE_IDLE || RecordingService.uploadInFlight) return
        val error = RecordingService.liveLastError ?: return
        RecordingService.liveLastError = null
        if (showingResult || isPolishing) {
            Toast.makeText(this, "An earlier upload failed. $error", Toast.LENGTH_LONG).show()
        } else {
            setStatus(error)
        }
    }

    /**
     * Brings the screen back in line with what the service is really doing.
     *
     * The receiver is unregistered in onStop, so every state change that happens with the
     * screen off or another app in front is missed: a stop from the notification, a start
     * or stop from the Quick Settings tile, a pause, an upload finishing or failing. The
     * broadcasts are not replayed, so this reads the service's live state instead.
     *
     * Before v2.8.4 nothing did. Stopping from the lock-screen notification left this
     * activity believing it was still recording: the result was saved to history but never
     * shown or copied, the timer kept running, and Stop Recording did nothing. Rotating the
     * phone mid-recording lost the state the same way.
     */
    private fun syncWithService() {
        when (RecordingService.liveState) {
            RecordingService.LIVE_RECORDING, RecordingService.LIVE_PAUSED -> {
                val paused = RecordingService.liveState == RecordingService.LIVE_PAUSED
                if (!isRecording) {
                    // A take this screen never saw begin, such as one started from the
                    // tile. Same reset the STATE_RECORDING broadcast performs, plus saving
                    // any edits to the result that was on screen.
                    if (showingResult) prepareForNewRecording()
                    etTranscription.setText("")
                    btnRetryUpload.visibility = View.GONE
                    btnPolish.isEnabled = false
                    lastRawTranscription = ""
                    lastDurationSeconds = null
                    lastHistoryEntryId = null
                    resultShowsPolished = false
                }
                isRecording = true
                isPaused = paused
                showRecordingUi()
                btnRecord.text = "Stop Recording"
                updatePauseButton()
                setStatus(if (paused) STATUS_PAUSED else STATUS_RECORDING)

                chronometer.base = SystemClock.elapsedRealtime() - RecordingService.liveActiveMillis()
                if (paused) chronometer.stop() else chronometer.start()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                lastRouteLabel = RecordingService.liveRouteLabel
                lastRouteSampleRate = RecordingService.liveRouteSampleRate
                if (lastRouteLabel == null && lastRouteSampleRate == null) {
                    tvMicIndicator.text = "Mic: checking…"
                } else {
                    updateMicIndicator()
                }
            }
            RecordingService.LIVE_UPLOADING -> {
                if (isRecording) leaveRecordingUi()
                // Waiting notes going out without a tap: the screen stays as it was.
                if (RecordingService.quietRun) return
                // An upload this screen never saw start, with an older result still up.
                if (showingResult) {
                    prepareForNewRecording()
                    showRecordingUi()
                }
                setStatus(STATUS_UPLOADING)
                btnPolish.isEnabled = false
            }
            else -> {
                if (isRecording) leaveRecordingUi()
                // A status line describing work that has since ended.
                val status = tvStatus.text?.toString().orEmpty()
                if (status == STATUS_RECORDING || status == STATUS_PAUSED || status == STATUS_UPLOADING ||
                    status == STATUS_SENDING_WAITING
                ) {
                    setStatus("")
                }
                // An upload that failed while nobody was looking is reported by
                // surfaceHeldError, in onResume, once it is known whether a
                // result is about to take the screen.
            }
        }
    }

    /** Puts the record button, timer and pause control back to their not-recording state. */
    private fun leaveRecordingUi() {
        isRecording = false
        isPaused = false
        updatePauseButton()
        btnRecord.text = "Start Recording"
        chronometer.stop()
        chronometer.base = SystemClock.elapsedRealtime()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /**
     * Offers back a recording whose upload never reached a conclusion.
     *
     * A failed upload joins the upload queue and surfaces as Retry. This covers the
     * other case: the process being killed mid-upload, where no callback ever ran and the
     * audio would otherwise sit on the phone with nothing pointing at it. The service
     * checkpoints every recording the moment it stops, so that window is now recoverable.
     * Ported from Stow Web, where iPadOS evicting a background tab made it routine.
     */
    private fun offerUnfinishedRecording() {
        if (isRecording || isPolishing) return
        // The checkpoint is set from stop until the upload ends, so while the service is
        // busy it names the upload in flight, not an abandoned one. Offering it then
        // would upload the same recording twice, or delete it under the upload.
        if (RecordingService.liveState != RecordingService.LIVE_IDLE || RecordingService.uploadInFlight) return
        if (unfinishedDialogShowing) return
        // A completed-but-unclaimed result takes precedence. Uploads waiting behind Retry
        // do not: since v2.8.4 they are a queue, and this recording can join it.
        if (sharedPreferences.getString(RecordingService.PREF_PENDING_RESULT_ID, null) != null) return

        val path = sharedPreferences.getString(RecordingService.PREF_PENDING_AUDIO_PATH, null) ?: return
        val file = java.io.File(path)
        if (!file.exists()) {
            clearUnfinishedRecording(path)
            return
        }

        val durationSeconds = sharedPreferences.getInt(RecordingService.PREF_PENDING_AUDIO_DURATION, 0)
        val recordedAt = sharedPreferences.getLong(RecordingService.PREF_PENDING_AUDIO_AT, 0L)
        val when_ = if (recordedAt > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(recordedAt))
        } else {
            "an earlier session"
        }
        val length = if (durationSeconds >= 60) {
            "${durationSeconds / 60}m ${durationSeconds % 60}s"
        } else {
            "${durationSeconds}s"
        }

        unfinishedDialogShowing = true
        AlertDialog.Builder(this)
            .setOnDismissListener { unfinishedDialogShowing = false }
            .setTitle("Unfinished recording")
            .setMessage(
                "A recording from $when_ ($length) was never transcribed — Stow was closed " +
                    "or stopped before the upload finished.\n\nThe audio is still here."
            )
            .setPositiveButton("Transcribe it") { _, _ ->
                clearUnfinishedRecording(path)
                startRetryUpload(path, durationSeconds)
            }
            .setNegativeButton("Discard") { _, _ ->
                clearUnfinishedRecording(path)
                file.delete()
                Toast.makeText(this, "Recording discarded", Toast.LENGTH_SHORT).show()
            }
            .setCancelable(false)
            .show()
    }

    /**
     * Clears the checkpoint only if it still names [path]. The dialog can sit open while
     * a recording made from the tile stops and takes the checkpoint over.
     */
    private fun clearUnfinishedRecording(path: String) {
        if (sharedPreferences.getString(RecordingService.PREF_PENDING_AUDIO_PATH, null) != path) return
        sharedPreferences.edit()
            .remove(RecordingService.PREF_PENDING_AUDIO_PATH)
            .remove(RecordingService.PREF_PENDING_AUDIO_DURATION)
            .remove(RecordingService.PREF_PENDING_AUDIO_AT)
            .apply()
    }

    /**
     * Hands a stored recording back to the service. The service sends whatever is in the
     * upload queue, so a crash-recovered recording joins it first.
     */
    private fun startRetryUpload(path: String, durationSeconds: Int) {
        val item = UploadQueue.Item(path, durationSeconds, System.currentTimeMillis())
        UploadQueue.update(sharedPreferences) { UploadQueue.addOrMoveToBack(it, item) }

        // The retry sends the whole queue. If Groq has asked for a wait, it still applies:
        // the recording is queued and the Retry button counts the wait down.
        val retryAt = sharedPreferences.getLong(RecordingService.PREF_FAILED_RETRY_AT, 0L)
        if (retryAt > System.currentTimeMillis()) {
            refreshRetryButton()
            Toast.makeText(this, "Queued. Retry when the timer runs out.", Toast.LENGTH_LONG).show()
            return
        }
        dispatchRetryUpload()
    }

    private fun showWaitingUploadsMenu() {
        val waiting = UploadQueue.load(sharedPreferences).filter { java.io.File(it.path).exists() }
        if (waiting.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(if (waiting.size == 1) "1 recording waiting" else "${waiting.size} recordings waiting")
            .setItems(arrayOf("Share the audio", "Discard waiting uploads")) { _, which ->
                when (which) {
                    0 -> shareWaitingAudio(waiting)
                    1 -> confirmDiscardWaitingUploads()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Sharing sends a copy. The recording stays in the queue. */
    private fun shareWaitingAudio(waiting: List<UploadQueue.Item>) {
        if (waiting.size == 1) {
            shareAudio(java.io.File(waiting.first().path))
            return
        }
        val clock = java.text.SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        val labels = waiting.map { item ->
            val file = java.io.File(item.path)
            // A watch note's file dates from when the phone received it, not when it was spoken.
            val madeAt = item.recordedAtMillis.takeIf { it > 0L } ?: file.lastModified()
            waitingLabel(clock.format(java.util.Date(madeAt)), item.durationSeconds, file.length())
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Share which recording?")
            .setItems(labels) { _, which -> shareAudio(java.io.File(waiting[which].path)) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDiscardWaitingUploads() {
        val waiting = UploadQueue.load(sharedPreferences)
        if (waiting.isEmpty() || RecordingService.uploadInFlight) return
        val what = if (waiting.size == 1) "the recording" else "all ${waiting.size} recordings"
        AlertDialog.Builder(this)
            .setTitle("Discard waiting uploads?")
            .setMessage(
                "This deletes $what waiting to be uploaded. They have not been transcribed, " +
                    "and this cannot be undone."
            )
            .setPositiveButton("Discard") { _, _ ->
                // Signal may have come back and started a send while this was open.
                // Deleting under it would let a discarded note still reach History.
                if (RecordingService.uploadInFlight) {
                    Toast.makeText(this, "Sending now. Nothing was discarded.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val paths = waiting.map { it.path }.toSet()
                UploadQueue.update(sharedPreferences) { queue -> queue.filter { it.path !in paths } }
                paths.forEach { java.io.File(it).delete() }
                // Whatever was held about them no longer applies.
                RecordingService.liveLastError = null
                setStatus("")
                refreshRetryButton()
                Toast.makeText(this, "Waiting uploads discarded", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** [quiet]: sent without a tap. See [RecordingService.quietRun]. */
    private fun dispatchRetryUpload(quiet: Boolean = false) {
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_RETRY_UPLOAD
            putExtra(RecordingService.EXTRA_API_KEY, getApiKey())
            putExtra(RecordingService.EXTRA_JARGON, getJargon())
            putExtra(RecordingService.EXTRA_DEFER_CLIPBOARD, true)
            putExtra(RecordingService.EXTRA_QUIET, quiet)
        }
        // A tap proves Stow is in front. A network callback does not: signal can return
        // in the moment between the screen going off and onStop, when Android 12 and
        // later refuse to start a foreground service. Then nothing changes and Retry stays.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.w("Stow", "could not start the upload", e)
            if (!quiet) Toast.makeText(this, "Could not start the upload. Try again.", Toast.LENGTH_LONG).show()
            return
        }
        // A tap starts a fresh count of automatic tries.
        if (!quiet) autoSendFailures = 0
        btnRetryUpload.visibility = View.GONE
        stopRetryCountdown()
        when {
            !quiet -> setStatus(STATUS_UPLOADING)
            // A result on screen keeps its status line, which may be its quality warning.
            !showingResult -> setStatus(STATUS_SENDING_WAITING)
        }
    }

    override fun onStop() {
        super.onStop()
        unwatchNetwork()
        unregisterReceiver(receiver)
        stopRetryCountdown()
        sharedPreferences.edit().putBoolean(RecordingService.PREF_UI_VISIBLE, false).apply()
    }

    /**
     * Picks up a transcription that finished while this activity was stopped. The service
     * saves every result to history immediately, so nothing is lost when the broadcast has
     * no live receiver — this is where the user finally sees it.
     */
    private fun consumePendingResult() {
        val pendingId = sharedPreferences.getString(RecordingService.PREF_PENDING_RESULT_ID, null)
            ?: return
        val rawOnly = sharedPreferences.getBoolean(RecordingService.PREF_PENDING_RESULT_RAW_ONLY, false)
        val alreadyCopied = sharedPreferences.getBoolean(RecordingService.PREF_PENDING_RESULT_COPIED, false)
        // Not while more uploads are landing. Every note in a run of retries sets this id
        // in turn, and showing one mid-run would start a polish, or accept edits, that the
        // run's last note then lands on top of. The id is left for the end of the run.
        if (RecordingService.uploadInFlight) return
        // Nor while recording. The id and its notification are left in place, so a note
        // that landed during this recording can still be picked up afterwards.
        if (isRecording) return
        clearPendingResult()

        val entry = TranscriptionHistory.getById(this, pendingId) ?: return

        if (showingResult && lastHistoryEntryId != null && lastHistoryEntryId != entry.id) {
            val edited = currentEditableText()
            if (isUsableTranscription(edited)) {
                persistEditedResult(edited)
            }
        }

        lastHistoryEntryId = entry.id
        lastRawTranscription = entry.rawText
        lastDurationSeconds = entry.durationSeconds
        lastRouteLabel = entry.routeLabel
        lastRouteSampleRate = entry.routeSampleRate
        updateMicIndicator()

        // Honour auto-polish for an unclaimed phone result the user hasn't already copied
        // via the notification Copy button (watch notes always stay raw).
        if (shouldAutoPolishPendingResult(
                rawOnly = rawOnly,
                alreadyCopied = alreadyCopied,
                autoPolishEnabled = isAutoPolishEnabled(),
                hasPolishedText = !entry.polishedText.isNullOrBlank(),
                hasRawText = entry.rawText.isNotBlank()
            )
        ) {
            startPolish(entry.rawText, autoTriggered = true, alreadyCopied = alreadyCopied)
            return
        }

        showEditableResult(
            displayText = entry.displayText(),
            rawText = entry.rawText,
            polishedText = entry.polishedText,
            saveHistory = false,
            showingPolished = !entry.polishedText.isNullOrBlank(),
            autoCopy = !alreadyCopied
        )
        Toast.makeText(this, pendingResultToastMessage(alreadyCopied), Toast.LENGTH_SHORT).show()
    }

    private fun clearPendingResult() {
        sharedPreferences.edit()
            .remove(RecordingService.PREF_PENDING_RESULT_ID)
            .remove(RecordingService.PREF_PENDING_RESULT_RAW_ONLY)
            .remove(RecordingService.PREF_PENDING_RESULT_COPIED)
            .apply()
        (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .cancel(RecordingService.RESULT_NOTIFICATION_ID)
    }

    override fun onDestroy() {
        historyDialog?.dismiss()
        historyDialog = null
        historySearchExecutor.shutdownNow()
        super.onDestroy()
        downloadReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
    }

    private fun checkPermissions(): Boolean {
        val audio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return audio && notification
    }

    private fun requestPermissions() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, permissions.toTypedArray(), 200)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startRecording()
            } else {
                Toast.makeText(this, "Permissions required", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startRecording() {
        // Leaving the editable result: save any edits, clear the field, start fresh. Done
        // here (not on the button tap) so a denied permission never costs the user their text.
        if (showingResult) {
            prepareForNewRecording()
        }
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
            putExtra(RecordingService.EXTRA_API_KEY, getApiKey())
            putExtra(RecordingService.EXTRA_JARGON, getJargon())
            // Defer clipboard until the user finishes on the result screen (or polish choice).
            putExtra(RecordingService.EXTRA_DEFER_CLIPBOARD, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopRecording() {
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        }
        startService(intent)
    }

    private fun getApiKey(): String? = sharedPreferences.getString("api_key", "")

    private fun getJargon(): String? = sharedPreferences.getString("api_jargon", "")

    private fun isAutoPolishEnabled(): Boolean =
        sharedPreferences.getBoolean(PREF_AUTO_POLISH, false)

    /**
     * The chat model polish requests use. Editable in Settings so a Groq deprecation —
     * they retire chat models on a schedule the app has no say in — is a field to edit
     * rather than a release to cut. Blank means "use the shipped default".
     */
    private fun getPolishModel(): String =
        sharedPreferences.getString(PREF_POLISH_MODEL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: TranscriptionPolisher.MODEL

    /**
     * Status messages used to be written into the transcript field, which forced this to
     * blacklist their exact wording. They now live in their own view, so the field only ever
     * holds transcript text and a blank check is enough.
     */
    private fun isUsableTranscription(text: String): Boolean = text.isNotBlank()

    private fun currentEditableText(): String = etTranscription.text?.toString().orEmpty().trim()

    private fun setStatus(text: String) {
        tvStatus.text = text
        tvStatus.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    /**
     * Shows the microphone the recorder actually used. Reports "unknown" rather than
     * guessing — the previous indicator inferred Bluetooth from merely-connected devices
     * and so claimed a headset mic while the phone mic recorded.
     */
    private fun updateMicIndicator() {
        val label = lastRouteLabel?.takeIf { it.isNotBlank() }
        val rate = lastRouteSampleRate?.takeIf { it > 0 }?.let { "${it / 1000} kHz" }
        tvMicIndicator.text = when {
            label != null && rate != null -> "Mic: $label · $rate"
            label != null -> "Mic: $label"
            rate != null -> "Mic: unknown · $rate"
            else -> "Mic: unknown"
        }
    }

    private fun updatePauseButton() {
        btnPauseResume.visibility = if (isRecording) View.VISIBLE else View.GONE
        btnPauseResume.text = if (isPaused) "Resume" else "Pause"
    }

    /** Offers the retry only while a failed upload's audio is still on disk. */
    private fun refreshRetryButton() {
        val present = UploadQueue.update(sharedPreferences) { queue ->
            queue.filter { java.io.File(it.path).exists() }
        }
        if (present.isEmpty() && sharedPreferences.contains(RecordingService.PREF_FAILED_RETRY_AT)) {
            sharedPreferences.edit().remove(RecordingService.PREF_FAILED_RETRY_AT).apply()
        }
        waitingUploads = present.size
        // Hidden while uploads are in flight: the queue still lists every recording that
        // has not landed yet, and a second run over them would send one twice.
        val available = present.isNotEmpty() && !RecordingService.uploadInFlight
        btnRetryUpload.visibility = if (available && !isRecording) View.VISIBLE else View.GONE
        if (btnRetryUpload.visibility == View.VISIBLE) {
            tickRetryCountdown()
        } else {
            stopRetryCountdown()
        }
    }

    /**
     * Keeps the retry disabled until a retry could actually succeed.
     *
     * Groq reports the wait in a `Retry-After` header and again as prose in the error
     * body; the service takes whichever is larger. Retrying before then just burns
     * another rate-limit slot. Ported from Stow Web — see docs/parity.md.
     */
    private fun tickRetryCountdown() {
        stopRetryCountdown()

        val retryAt = sharedPreferences.getLong(RecordingService.PREF_FAILED_RETRY_AT, 0L)
        val remainingMillis = retryAt - System.currentTimeMillis()
        if (remainingMillis <= 0) {
            btnRetryUpload.isEnabled = true
            btnRetryUpload.alpha = 1f
            btnRetryUpload.text = if (waitingUploads > 1) {
                "Retry $waitingUploads uploads"
            } else {
                "Retry last upload"
            }
            return
        }

        val seconds = ((remainingMillis + 999) / 1000).toInt()
        // Dimmed, not disabled: a disabled button ignores a long-press, and the wait is
        // when the audio is most wanted elsewhere. A tap during the wait does nothing.
        btnRetryUpload.isEnabled = true
        btnRetryUpload.alpha = 0.5f
        btnRetryUpload.text = "Retry in ${formatWait(seconds)}"

        val runnable = Runnable { tickRetryCountdown() }
        countdownRunnable = runnable
        countdownHandler.postDelayed(runnable, 1000L)
    }

    private fun stopRetryCountdown() {
        countdownRunnable?.let { countdownHandler.removeCallbacks(it) }
        countdownRunnable = null
    }

    private fun formatWait(seconds: Int): String {
        if (seconds < 60) return "${seconds}s"
        val m = seconds / 60
        val s = seconds % 60
        return if (s > 0) "${m}m ${s}s" else "${m}m"
    }

    /**
     * Asked once per install. Aggressive OEM battery savers are the single most common reason
     * background recording dies, and the README's manual workaround assumed the user would go
     * looking for it.
     */
    private fun maybeAskBatteryOptimization() {
        if (sharedPreferences.getBoolean(PREF_ASKED_BATTERY_OPT, false)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return

        val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            sharedPreferences.edit().putBoolean(PREF_ASKED_BATTERY_OPT, true).apply()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Keep recording reliable")
            .setMessage(
                "Android's battery saver can kill Stow while it records in the background — " +
                    "the recording stops without warning when your screen is off or you switch apps.\n\n" +
                    "Allowing Stow to run unrestricted prevents that. Stow only uses power while " +
                    "you are actually recording."
            )
            .setPositiveButton("Allow") { _, _ ->
                sharedPreferences.edit().putBoolean(PREF_ASKED_BATTERY_OPT, true).apply()
                try {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    Toast.makeText(this, "Open Settings → Apps → Stow → Battery", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Not now") { _, _ ->
                sharedPreferences.edit().putBoolean(PREF_ASKED_BATTERY_OPT, true).apply()
            }
            .show()
    }

    private fun showRecordingUi() {
        showingResult = false
        resultHeaderRow.visibility = View.GONE
        resultActionRow.visibility = View.GONE
        btnRecord.visibility = View.VISIBLE
        if (!isRecording) {
            btnRecord.text = "Start Recording"
        }
        chronometer.visibility = View.VISIBLE
        setTranscriptionEditable(false)
    }

    private fun showResultUi() {
        showingResult = true
        // Name the variant on screen — without this there is no way to tell raw from
        // polished once the text is in the editable field — and the Whisper model, since
        // a note goes to large when turbo is at its limit.
        val variant = if (resultShowsPolished) "polished" else "raw"
        val model = lastHistoryEntryId
            ?.let { TranscriptionHistory.getById(this, it) }
            ?.modelLabel()
            ?.let { " · $it" }
            .orEmpty()
        tvResultLabel.text = "Result — $variant$model (editable)"
        resultHeaderRow.visibility = View.VISIBLE
        resultActionRow.visibility = View.VISIBLE
        setStatus("")
        // Keep Start at the same position as the main recording screen so the next take is one tap.
        btnRecord.visibility = View.VISIBLE
        btnRecord.text = "Start Recording"
        chronometer.visibility = View.GONE
        setTranscriptionEditable(true)
    }

    private fun setTranscriptionEditable(editable: Boolean) {
        etTranscription.isFocusable = editable
        etTranscription.isFocusableInTouchMode = editable
        etTranscription.isCursorVisible = editable
        etTranscription.isLongClickable = true
        if (!editable) {
            etTranscription.clearFocus()
        }
    }

    private fun showEditableResult(
        displayText: String,
        rawText: String,
        polishedText: String?,
        saveHistory: Boolean,
        showingPolished: Boolean = polishedText != null && displayText == polishedText,
        autoCopy: Boolean = true
    ) {
        lastRawTranscription = rawText
        resultShowsPolished = showingPolished
        showResultUi()
        etTranscription.setText(displayText)
        etTranscription.setSelection(etTranscription.text?.length ?: 0)
        btnPolish.isEnabled = rawText.isNotBlank()

        if (saveHistory && rawText.isNotBlank()) {
            // The service saves the entry as soon as the transcription lands, so normally
            // there is one to update. Only add when there genuinely isn't (e.g. polishing
            // text that never came from a recording).
            val existingId = lastHistoryEntryId
            val existing = existingId?.let { TranscriptionHistory.getById(this, it) }
            if (existing != null) {
                TranscriptionHistory.update(
                    this,
                    existing.copy(
                        rawText = rawText,
                        polishedText = polishedText ?: existing.polishedText
                    )
                )
            } else {
                val entry = TranscriptionHistory.add(
                    context = this,
                    rawText = rawText,
                    polishedText = polishedText,
                    durationSeconds = lastDurationSeconds
                )
                lastHistoryEntryId = entry?.id
            }
        }

        // Copy immediately so the text is ready to paste; bottom Copy updates after edits.
        if (autoCopy && displayText.isNotBlank()) {
            copyToClipboard(displayText)
        }

        // After history is settled — the toggle depends on the entry having both versions.
        updateVariantToggle()
        showQualityWarningIfAny()
    }

    /**
     * Whisper hallucinates confidently on poor audio, so bad output reads as fine. The
     * decode statistics are the only signal that something went wrong; surface them, but
     * never block or auto-retry.
     */
    private fun showQualityWarningIfAny() {
        val warning = lastHistoryEntryId
            ?.let { TranscriptionHistory.getById(this, it) }
            ?.qualityWarning()
            ?: return
        setStatus("Transcription may be unreliable — $warning")
    }

    /**
     * Shows the toggle only when the current note actually has both versions, and labels it
     * with the variant it would switch *to*.
     */
    private fun updateVariantToggle() {
        val entry = lastHistoryEntryId?.let { TranscriptionHistory.getById(this, it) }
        val hasBoth = entry != null &&
            entry.rawText.isNotBlank() &&
            !entry.polishedText.isNullOrBlank() &&
            entry.polishedText != entry.rawText
        btnToggleVariant.visibility = if (showingResult && hasBoth) View.VISIBLE else View.GONE
        btnToggleVariant.text = if (resultShowsPolished) "Show raw" else "Show polished"
    }

    /** Swaps the result field between raw and polished, keeping edits to each side. */
    private fun toggleResultVariant() {
        val id = lastHistoryEntryId ?: return

        // Save whatever the user typed into the version they are leaving.
        val current = currentEditableText()
        if (current.isNotBlank()) {
            persistEditedResult(current)
        }

        val entry = TranscriptionHistory.getById(this, id) ?: return
        val showPolished = !resultShowsPolished
        val target = if (showPolished) entry.polishedText.orEmpty() else entry.rawText
        if (target.isBlank()) return

        resultShowsPolished = showPolished
        showResultUi()
        etTranscription.setText(target)
        etTranscription.setSelection(target.length)
        copyToClipboard(target)
        updateVariantToggle()
        Toast.makeText(
            this,
            if (showPolished) "Polished copied" else "Raw copied",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun persistEditedResult(editedText: String) {
        val id = lastHistoryEntryId ?: return
        val existing = TranscriptionHistory.getById(this, id) ?: return
        val updated = if (resultShowsPolished) {
            existing.copy(polishedText = editedText)
        } else {
            existing.copy(rawText = editedText)
        }
        if (updated != existing) {
            TranscriptionHistory.update(this, updated)
        }
    }

    /** Persist edits if needed and clear result state before a brand-new recording. */
    private fun prepareForNewRecording() {
        val edited = currentEditableText()
        if (isUsableTranscription(edited)) {
            persistEditedResult(edited)
        }
        lastRawTranscription = ""
        lastDurationSeconds = null
        lastHistoryEntryId = null
        resultShowsPolished = false
        btnPolish.isEnabled = false
        showingResult = false
        resultHeaderRow.visibility = View.GONE
        resultActionRow.visibility = View.GONE
        setTranscriptionEditable(false)
        etTranscription.setText("")
        setStatus("")
    }

    private fun startPolish(rawText: String, autoTriggered: Boolean, alreadyCopied: Boolean = false) {
        if (isPolishing) {
            Toast.makeText(this, "Polish already in progress", Toast.LENGTH_SHORT).show()
            return
        }

        val apiKey = getApiKey().orEmpty()
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Set your Groq API key in Settings first", Toast.LENGTH_SHORT).show()
            showApiKeyDialog()
            return
        }

        // Both manual and auto-polish use the currently selected preset; auto-polish has no
        // UI moment of its own, so "last used" is the only sensible source.
        val preset = PolishPresets.getSelected(this)
        val systemPrompt = PolishPresets.buildSystemPrompt(preset, getJargon().orEmpty())

        val targetEntryId = lastHistoryEntryId
        if (autoTriggered && showingResult) {
            showRecordingUi()
            etTranscription.setText("")
        }
        isPolishing = true
        btnPolish.isEnabled = false
        setStatus("Polishing with ${preset.name}...")

        countPolishRequest(getPolishModel())
        polisher.polish(
            rawText = rawText,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            model = getPolishModel(),
            // Only Clean prose promises to stay close to the original length. A custom
            // preset may restructure the text and legitimately grow it.
            enforceLengthGuard = preset.id == PolishPresets.ID_CLEAN_PROSE,
            onSuccess = { polished ->
                // Save auto-polish results before touching the UI, so a screen rotation or
                // background exit mid-polish never discards the polished text.
                if (autoTriggered && targetEntryId != null) {
                    val existing = TranscriptionHistory.getById(applicationContext, targetEntryId)
                    if (existing != null) {
                        TranscriptionHistory.update(
                            applicationContext,
                            existing.copy(polishedText = polished, rawText = rawText)
                        )
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    isPolishing = false
                    btnPolish.isEnabled = true
                    if (autoTriggered) {
                        // Auto-polish means "always polished" — confirming it on every note
                        // is the friction the setting exists to remove. The result screen's
                        // Show raw toggle covers the times it gets it wrong.
                        openResultAfterPolish(
                            rawText,
                            displayText = polished,
                            polishedForHistory = polished,
                            chosePolished = true
                        )
                    } else {
                        showPolishResultDialog(rawText, polished, preset.name)
                    }
                }
            },
            onError = { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    isPolishing = false
                    btnPolish.isEnabled = rawText.isNotBlank()
                    if (autoTriggered) {
                        // Auto-polish has no dialog of its own, so the raw result screen is
                        // what the user lands on either way; the failure is explained over it.
                        showEditableResult(
                            displayText = rawText,
                            rawText = rawText,
                            polishedText = null,
                            saveHistory = true,
                            autoCopy = !alreadyCopied
                        )
                    } else {
                        // The transcript field was never overwritten by status text, so
                        // there is nothing to restore — just clear the spinner message.
                        setStatus("")
                    }
                    showPolishFailure(error)
                }
            }
        )
    }

    /**
     * Polish failures get a dialog rather than a toast. A toast saying the model was
     * decommissioned scrolls away in three seconds, and the fix — editing the model id in
     * Settings — is something the message has to spell out and the user has to act on.
     * The raw transcript is always what stays on screen; polish never replaces it on failure.
     */
    private fun showPolishFailure(error: String) {
        AlertDialog.Builder(this)
            .setTitle("Polish failed — showing the raw transcription")
            .setMessage(error)
            .setPositiveButton("OK", null)
            .setNeutralButton("Settings…") { _, _ -> showApiKeyDialog() }
            .show()
    }

    private fun showPolishResultDialog(rawText: String, polishedText: String, presetName: String) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val rawLabel = TextView(this).apply {
            text = "Raw transcription"
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val rawView = TextView(this).apply {
            text = rawText
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, 0, 0, gap)
        }

        val polishedLabel = TextView(this).apply {
            text = "Polished — $presetName (preview)"
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, gap, 0, 0)
        }
        val polishedInput = EditText(this).apply {
            setText(polishedText)
            textSize = 16f
            minLines = 4
            maxLines = 12
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(gap, gap, gap, gap)
        }

        container.addView(rawLabel)
        container.addView(rawView)
        container.addView(polishedLabel)
        container.addView(polishedInput)

        val scrollView = ScrollView(this).apply { addView(container) }

        AlertDialog.Builder(this)
            .setTitle("Polish result")
            .setView(scrollView)
            // Two buttons, both honest. There used to be a third ("Close") that read as
            // cancel but silently applied the polished text.
            .setPositiveButton("Use polished") { _, _ ->
                val finalText = polishedInput.text.toString().trim().ifBlank { polishedText }
                openResultAfterPolish(rawText, displayText = finalText, polishedForHistory = finalText, chosePolished = true)
            }
            .setNegativeButton("Use raw") { _, _ ->
                // Keep polished in history even if the user displays raw.
                val polishedFinal = polishedInput.text.toString().trim().ifBlank { polishedText }
                openResultAfterPolish(rawText, displayText = rawText, polishedForHistory = polishedFinal, chosePolished = false)
            }
            .setCancelable(true)
            .setOnCancelListener {
                openResultAfterPolish(rawText, displayText = polishedText, polishedForHistory = polishedText, chosePolished = true)
            }
            .show()
    }

    private fun openResultAfterPolish(
        rawText: String,
        displayText: String,
        polishedForHistory: String,
        chosePolished: Boolean
    ) {
        // If we already saved a history entry for this session, update it; otherwise add.
        val existingId = lastHistoryEntryId
        if (existingId != null) {
            val existing = TranscriptionHistory.getById(this, existingId)
            if (existing != null) {
                TranscriptionHistory.update(
                    this,
                    existing.copy(
                        polishedText = polishedForHistory,
                        rawText = rawText
                    )
                )
                resultShowsPolished = chosePolished
                showResultUi()
                etTranscription.setText(displayText)
                etTranscription.setSelection(etTranscription.text?.length ?: 0)
                lastRawTranscription = rawText
                btnPolish.isEnabled = true
                if (displayText.isNotBlank()) {
                    copyToClipboard(displayText)
                }
                updateVariantToggle()
                showQualityWarningIfAny()
                Toast.makeText(
                    this,
                    if (chosePolished) "Polished text copied — edit if needed"
                    else "Raw text copied — edit if needed",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
        }

        showEditableResult(
            displayText = displayText,
            rawText = rawText,
            polishedText = polishedForHistory,
            saveHistory = true,
            showingPolished = chosePolished,
            autoCopy = true
        )
        Toast.makeText(
            this,
            if (chosePolished) "Polished text copied — edit if needed"
            else "Raw text copied — edit if needed",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Recordings retained for troubleshooting, which Settings can clear. A recording that
     * has not been transcribed yet is not one of them: clearing saved audio must never
     * take the note waiting behind Retry with it.
     */
    private fun retainedAudioFiles(): List<java.io.File> {
        val unsent = RecordingService.unsentAudioPaths(sharedPreferences)
        return RecordingService.audioFiles(this).filter { it.absolutePath !in unsent }
    }

    private fun clearAudioButtonLabel(): String {
        val files = retainedAudioFiles()
        if (files.isEmpty()) return "Clear saved audio (none)"
        val megabytes = files.sumOf { it.length() }.toDouble() / (1024 * 1024)
        return String.format(Locale.getDefault(), "Clear saved audio (%.1f MB)", megabytes)
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Transcription", text)
        clipboard.setPrimaryClip(clip)
    }

    private fun shareText(text: String, title: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(sendIntent, title))
    }

    // region History browser

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
        } else {
            fallback
        }
    }

    private fun showHistoryBrowser(restoreState: Boolean = false) {
        if (!restoreState) {
            historyQuery = ""
            historyWatchOnly = false
            historySelectMode = false
            historySelectedIds.clear()
        }
        historyDialog?.dismiss()
        historyBrowserOpen = true

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val padSmall = (8 * density).toInt()
        val padTiny = (4 * density).toInt()
        val minTouch = (44 * density).toInt()

        val primaryInk = resolveThemeColor(android.R.attr.textColorPrimary, 0xFF111111.toInt())
        val secondaryInk = resolveThemeColor(android.R.attr.textColorSecondary, 0xFF6E6E6E.toInt())
        val accentInk = ContextCompat.getColor(this, R.color.primaryText)
        val primaryFill = ContextCompat.getColor(this, R.color.primary)
        val chipFillActive = (accentInk and 0x00FFFFFF) or 0x24000000
        val chipStroke = (secondaryInk and 0x00FFFFFF) or 0x44000000

        var allEntries: List<TranscriptionHistory.Entry> = emptyList()
        var currentRows: List<HistoryListFormatter.Row> = emptyList()
        val queryGeneration = java.util.concurrent.atomic.AtomicLong(0L)
        var dismissed = false

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, padSmall, pad, padSmall)
        }

        val searchInput = EditText(this).apply {
            hint = "Search notes…"
            setSingleLine(true)
            textSize = 16f
            minHeight = minTouch
            if (historyQuery.isNotEmpty()) {
                setText(historyQuery)
                setSelection(historyQuery.length)
            }
        }
        container.addView(searchInput)

        fun styleChip(view: TextView, active: Boolean) {
            view.setTextColor(if (active) accentInk else secondaryInk)
            view.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            view.background = GradientDrawable().apply {
                cornerRadius = 18 * density
                setColor(if (active) chipFillActive else 0x00000000)
                setStroke((1 * density).toInt().coerceAtLeast(1), if (active) accentInk else chipStroke)
            }
        }

        fun makeActionChip(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            minHeight = minTouch
            minWidth = (56 * density).toInt()
            setPadding((14 * density).toInt(), 0, (14 * density).toInt(), 0)
        }

        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, padTiny, 0, padTiny)
        }
        val chipAll = makeActionChip("All")
        val chipWatch = makeActionChip("Watch")
        val filterGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(chipAll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = padSmall
            })
            addView(chipWatch)
            visibility = View.GONE
        }
        val spacer = View(this)
        val btnSelectMode = TextView(this).apply {
            text = "Select"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentInk)
            gravity = Gravity.CENTER
            minHeight = minTouch
            minWidth = (60 * density).toInt()
            setPadding(padSmall, 0, padTiny, 0)
        }
        controlsRow.addView(filterGroup)
        controlsRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        controlsRow.addView(btnSelectMode)
        container.addView(controlsRow)

        val emptyView = TextView(this).apply {
            text = "No notes yet. Record something to build history."
            textSize = 14f
            setTextColor(secondaryInk)
            setPadding(0, pad, 0, pad)
            visibility = View.GONE
        }
        container.addView(emptyView)

        val listView = ListView(this).apply {
            dividerHeight = 1
        }
        val listHeight = (resources.displayMetrics.heightPixels * 0.56f).toInt()
            .coerceAtLeast((360 * density).toInt())
        container.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight)
        )

        val btnCopySelected = Button(this).apply {
            text = "Copy selected"
            isAllCaps = false
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                cornerRadius = 10 * density
                setColor(primaryFill)
            }
            minHeight = minTouch
            visibility = View.GONE
        }
        container.addView(
            btnCopySelected,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = padSmall
            }
        )

        var dialogRef: AlertDialog? = null

        fun updateSelectionBar() {
            btnSelectMode.text = if (historySelectMode) "Cancel" else "Select"
            btnCopySelected.visibility = if (historySelectMode) View.VISIBLE else View.GONE
            val count = historySelectedIds.size
            btnCopySelected.text = if (count == 0) "Copy selected" else "Copy selected ($count)"
            btnCopySelected.isEnabled = count > 0
            btnCopySelected.alpha = if (count > 0) 1f else 0.45f
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = currentRows.size
            override fun getItem(position: Int): HistoryListFormatter.Row = currentRows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int = when (currentRows[position]) {
                is HistoryListFormatter.Row.Header -> 0
                is HistoryListFormatter.Row.Note -> 1
            }

            override fun isEnabled(position: Int): Boolean =
                position in currentRows.indices && currentRows[position] is HistoryListFormatter.Row.Note

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return when (val row = currentRows[position]) {
                    is HistoryListFormatter.Row.Header -> {
                        val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(secondaryInk)
                            setPadding(0, (12 * density).toInt(), 0, padTiny)
                        }
                        tv.text = row.label
                        tv
                    }
                    is HistoryListFormatter.Row.Note -> {
                        val entry = row.entry
                        val rowView = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())

                            val check = CheckBox(this@MainActivity).apply {
                                id = View.generateViewId()
                                isClickable = false
                                isFocusable = false
                                isFocusableInTouchMode = false
                            }
                            addView(check, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply {
                                marginEnd = padSmall
                            })

                            val textCol = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                            }
                            val bodyView = TextView(this@MainActivity).apply {
                                textSize = 15f
                                setTextColor(primaryInk)
                                maxLines = 3
                                ellipsize = TextUtils.TruncateAt.END
                                setLineSpacing(0f, 1.15f)
                            }
                            val metaView = TextView(this@MainActivity).apply {
                                textSize = 12f
                                setTextColor(secondaryInk)
                                setSingleLine(true)
                                ellipsize = TextUtils.TruncateAt.END
                                setPadding(0, (3 * density).toInt(), 0, 0)
                            }
                            textCol.addView(bodyView)
                            textCol.addView(metaView)
                            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                            val copyView = TextView(this@MainActivity).apply {
                                text = "Copy"
                                textSize = 13f
                                setTypeface(null, Typeface.BOLD)
                                setTextColor(accentInk)
                                gravity = Gravity.CENTER
                                minWidth = (56 * density).toInt()
                                minHeight = minTouch
                                setPadding(padSmall, 0, padTiny, 0)
                                isFocusable = false
                                isFocusableInTouchMode = false
                            }
                            addView(copyView)
                            tag = arrayOf(check, bodyView, metaView, copyView)
                        }

                        @Suppress("UNCHECKED_CAST")
                        val holder = rowView.tag as Array<View>
                        val check = holder[0] as CheckBox
                        val bodyView = holder[1] as TextView
                        val metaView = holder[2] as TextView
                        val copyView = holder[3] as TextView

                        bodyView.text = HistoryListFormatter.previewText(entry)
                        metaView.text = HistoryListFormatter.formatMetaLine(entry)
                        check.visibility = if (historySelectMode) View.VISIBLE else View.GONE
                        check.isChecked = entry.id in historySelectedIds
                        copyView.visibility = if (historySelectMode) View.GONE else View.VISIBLE
                        copyView.setOnClickListener {
                            val text = entry.displayText()
                            if (text.isNotBlank()) {
                                copyToClipboard(text)
                                Toast.makeText(this@MainActivity, "Copied", Toast.LENGTH_SHORT).show()
                                dialogRef?.dismiss()
                            }
                        }
                        rowView
                    }
                }
            }
        }
        listView.adapter = adapter

        fun refreshList() {
            val gen = queryGeneration.incrementAndGet()
            val querySnapshot = historyQuery
            val watchOnlySnapshot = historyWatchOnly
            val appCtx = applicationContext
            try {
                historySearchExecutor.execute {
                    // Load, filter, and group from one consistent snapshot off the UI thread.
                    val snapshot = TranscriptionHistory.getAll(appCtx)
                    val searched = TranscriptionHistory.filterEntries(snapshot, querySnapshot)
                    val hasWatch = HistoryListFormatter.hasWatchEntries(snapshot)
                    val effectiveWatchOnly = watchOnlySnapshot && hasWatch
                    val rows = HistoryListFormatter.buildRows(searched, watchOnly = effectiveWatchOnly)

                    runOnUiThread {
                        if (dismissed || isFinishing || isDestroyed || queryGeneration.get() != gen) {
                            return@runOnUiThread
                        }
                        allEntries = snapshot
                        historyWatchOnly = effectiveWatchOnly
                        val validIds = snapshot.mapTo(HashSet(snapshot.size)) { it.id }
                        historySelectedIds.retainAll(validIds)

                        filterGroup.visibility = if (hasWatch) View.VISIBLE else View.GONE
                        styleChip(chipAll, !historyWatchOnly)
                        styleChip(chipWatch, historyWatchOnly)

                        currentRows = rows
                        if (currentRows.isEmpty()) {
                            emptyView.visibility = View.VISIBLE
                            emptyView.text = when {
                                querySnapshot.isNotBlank() -> "No notes match \"$querySnapshot\"."
                                historyWatchOnly -> "No watch notes yet."
                                else -> "No notes yet. Record something to build history."
                            }
                            listView.visibility = View.GONE
                        } else {
                            emptyView.visibility = View.GONE
                            listView.visibility = View.VISIBLE
                        }
                        updateSelectionBar()
                        adapter.notifyDataSetChanged()
                        // This load may be the one that found the file unreadable.
                        showHistoryNoticeIfAny()
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
        }

        chipAll.setOnClickListener {
            if (historyWatchOnly) {
                historyWatchOnly = false
                refreshList()
            }
        }
        chipWatch.setOnClickListener {
            if (!historyWatchOnly) {
                historyWatchOnly = true
                refreshList()
            }
        }
        btnSelectMode.setOnClickListener {
            historySelectMode = !historySelectMode
            if (!historySelectMode) historySelectedIds.clear()
            updateSelectionBar()
            adapter.notifyDataSetChanged()
        }
        btnCopySelected.setOnClickListener {
            val combined = HistoryListFormatter.combineSelected(allEntries, historySelectedIds)
            if (combined.isNotBlank()) {
                copyToClipboard(combined)
                val count = historySelectedIds.size
                val msg = if (count == 1) "Copied 1 note" else "Copied $count notes"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                dialogRef?.dismiss()
            }
        }

        refreshList()

        // Debounced so a fast typist does not re-filter the whole history on every keystroke.
        val searchHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var pendingSearch: Runnable? = null
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pendingSearch?.let { searchHandler.removeCallbacks(it) }
                val query = s?.toString().orEmpty()
                historyQuery = query
                val runnable = Runnable {
                    refreshList()
                }
                pendingSearch = runnable
                searchHandler.postDelayed(runnable, SEARCH_DEBOUNCE_MILLIS)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("History")
            .setView(container)
            .setPositiveButton("Close", null)
            .setNeutralButton("Export or import") { _, _ -> showHistoryTransferMenu() }
            .create()
        dialogRef = dialog
        historyDialog = dialog

        dialog.setOnDismissListener {
            dismissed = true
            queryGeneration.incrementAndGet()
            pendingSearch?.let { searchHandler.removeCallbacks(it) }
            if (historyDialog === dialog) {
                historyDialog = null
                if (!isChangingConfigurations) {
                    historyBrowserOpen = false
                }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val row = currentRows.getOrNull(position) as? HistoryListFormatter.Row.Note ?: return@setOnItemClickListener
            if (historySelectMode) {
                if (!historySelectedIds.add(row.entry.id)) {
                    historySelectedIds.remove(row.entry.id)
                }
                updateSelectionBar()
                adapter.notifyDataSetChanged()
            } else {
                dialog.dismiss()
                showHistoryDetail(row.entry)
            }
        }

        dialog.show()
        val dm = resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /** Text out through the share sheet, or a backup file out and back in. */
    private fun showHistoryTransferMenu() {
        val items = arrayOf(
            "Share all notes as text",
            "Save a backup file",
            "Import a backup file"
        )
        AlertDialog.Builder(this)
            .setTitle("Export or import")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val export = TranscriptionHistory.exportAll(this)
                        if (export == "No recording history found." || export.isBlank()) {
                            Toast.makeText(this, "Nothing to export", Toast.LENGTH_SHORT).show()
                        } else {
                            shareText(export, "Export history")
                        }
                    }
                    1 -> {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                        try {
                            saveBackupLauncher.launch("stow-backup-$stamp.json")
                        } catch (e: Exception) {
                            Toast.makeText(this, "No app on this phone can save a file", Toast.LENGTH_LONG).show()
                        }
                    }
                    2 -> {
                        try {
                            // Some file apps label a .json file as plain text or as unknown.
                            openBackupLauncher.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
                        } catch (e: Exception) {
                            Toast.makeText(this, "No app on this phone can open a file", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Writes every note, the Jargon Dictionary and the custom presets to the file the
     * user picked. No API key and no token goes in it. This is how History moves between
     * installs, since Android keeps each install's files apart.
     */
    private fun writeBackupTo(uri: android.net.Uri) {
        val appContext = applicationContext
        val jargon = getJargon()
        Thread {
            val message = try {
                val text = TranscriptionHistory.exportBackup(
                    appContext,
                    appVersion = BuildConfig.VERSION_NAME,
                    jargon = jargon,
                    customPresets = PolishPresets.exportCustom(appContext)
                )
                val stream = appContext.contentResolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("the file could not be opened")
                stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                val count = TranscriptionHistory.getAll(appContext).size
                "Backup saved: " + (if (count == 1) "1 note" else "$count notes") +
                    ". It holds no API key."
            } catch (e: Exception) {
                e.printStackTrace()
                "Backup not saved: ${e.message ?: "the file could not be written"}"
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /**
     * Adds the notes in a backup file that are not here already. Nothing here is changed
     * or removed. The Jargon Dictionary is taken only when this install has none, and
     * custom presets only when this install does not have them.
     */
    private fun importBackupFrom(uri: android.net.Uri) {
        val appContext = applicationContext
        Thread {
            val message = try {
                val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > MAX_BACKUP_BYTES) {
                            throw IllegalArgumentException("This file is too large to be a Stow backup.")
                        }
                    }
                    out.toByteArray()
                } ?: throw java.io.IOException("the file could not be opened")

                val result = TranscriptionHistory.importBackup(appContext, String(bytes, Charsets.UTF_8))
                val saved = result.added == 0 || TranscriptionHistory.flush()

                var tookJargon = false
                val backupJargon = result.jargon
                if (!backupJargon.isNullOrBlank() && sharedPreferences.getString("api_jargon", "").isNullOrBlank()) {
                    sharedPreferences.edit().putString("api_jargon", backupJargon).apply()
                    WearConfigSync.sync(appContext)
                    tookJargon = true
                }
                val presetsAdded = PolishPresets.importCustom(appContext, result.customPresets)
                importSummary(result, tookJargon, presetsAdded, saved)
            } catch (e: IllegalArgumentException) {
                e.message ?: "This file is not a Stow backup."
            } catch (e: OutOfMemoryError) {
                "This file is too large to be a Stow backup."
            } catch (e: Exception) {
                e.printStackTrace()
                "Import failed: ${e.message ?: "the file could not be read"}"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updatePresetButton()
                AlertDialog.Builder(this)
                    .setTitle("Import")
                    .setMessage(message)
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Open History") { _, _ -> showHistoryBrowser() }
                    .show()
            }
        }.start()
    }

    private fun showHistoryDetail(entry: TranscriptionHistory.Entry) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val meta = TextView(this).apply {
            val duration = entry.formattedDuration()?.let { " · $it" }.orEmpty()
            text = "${entry.formattedTimestamp()}$duration"
            textSize = 13f
            setTextColor(0xFF888888.toInt())
        }
        container.addView(meta)

        // Which model and microphone produced this note — the answer to "why is this
        // transcript bad?"
        val source = listOfNotNull(entry.modelLabel(), entry.formattedRoute())
        if (source.isNotEmpty()) {
            container.addView(
                TextView(this).apply {
                    text = source.joinToString(" · ")
                    textSize = 12f
                    setTextColor(0xFF888888.toInt())
                }
            )
        }

        entry.qualityWarning()?.let { warning ->
            container.addView(
                TextView(this).apply {
                    text = "⚠ Transcription may be unreliable — $warning"
                    textSize = 12f
                    setPadding(0, gap / 2, 0, 0)
                }
            )
        }

        val body = EditText(this).apply {
            setText(entry.displayText())
            textSize = 16f
            minLines = 6
            maxLines = 16
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(gap, gap, gap, gap)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        container.addView(body)

        if (!entry.polishedText.isNullOrBlank() && entry.polishedText != entry.rawText) {
            val rawLabel = TextView(this).apply {
                text = "Original raw"
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, gap, 0, 0)
            }
            val rawView = TextView(this).apply {
                text = entry.rawText
                textSize = 13f
                setTextIsSelectable(true)
            }
            container.addView(rawLabel)
            container.addView(rawView)
        }

        val scrollView = ScrollView(this).apply { addView(container) }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Note detail")
            .setView(scrollView)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ ->
                val text = body.text.toString().trim()
                if (text.isBlank()) {
                    Toast.makeText(this, "Nothing to copy", Toast.LENGTH_SHORT).show()
                } else {
                    copyToClipboard(text)
                    Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
            .create()

        dialog.setButton(AlertDialog.BUTTON_NEGATIVE, "More…") { _, _ ->
            // Overridden below after show so we can keep the dialog open / chain menus.
        }

        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            val text = body.text.toString().trim()
            showHistoryDetailActions(entry, text, dialog)
        }
    }

    private fun showHistoryDetailActions(
        entry: TranscriptionHistory.Entry,
        currentText: String,
        parentDialog: AlertDialog
    ) {
        // Built as label/action pairs so the audio entries can appear conditionally without
        // index drift.
        val actions = LinkedHashMap<String, () -> Unit>()

        actions["Share"] = {
            if (currentText.isBlank()) {
                Toast.makeText(this, "Nothing to share", Toast.LENGTH_SHORT).show()
            } else {
                shareText(currentText, "Share note")
            }
        }
        actions["Export note"] = { shareText(TranscriptionHistory.exportOne(entry), "Export note") }
        actions["Re-polish"] = {
            parentDialog.dismiss()
            rePolishHistoryEntry(entry)
        }

        // Only when the recording is still on disk — it is pruned after a few notes.
        val audioFile = entry.audioPath?.let { java.io.File(it) }?.takeIf { it.exists() }
        if (audioFile != null) {
            actions["Share audio"] = { shareAudio(audioFile) }
            actions["Re-transcribe…"] = {
                parentDialog.dismiss()
                showRetranscribeDialog(entry, audioFile)
            }
        }

        actions["Delete"] = {
            AlertDialog.Builder(this)
                .setTitle("Delete note?")
                .setMessage("This permanently removes the note from local history.")
                .setPositiveButton("Delete") { _, _ ->
                    TranscriptionHistory.delete(this, entry.id)
                    if (lastHistoryEntryId == entry.id) {
                        lastHistoryEntryId = null
                    }
                    parentDialog.dismiss()
                    Toast.makeText(this, "Note deleted", Toast.LENGTH_SHORT).show()
                    historySelectedIds.remove(entry.id)
                    showHistoryBrowser(restoreState = true)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        actions["Save edits"] = {
            val updated = if (entry.polishedText != null) {
                entry.copy(polishedText = currentText)
            } else {
                entry.copy(rawText = currentText)
            }
            TranscriptionHistory.update(this, updated)
            Toast.makeText(this, "Edits saved", Toast.LENGTH_SHORT).show()
            parentDialog.dismiss()
            showHistoryDetail(updated)
        }

        val labels = actions.keys.toTypedArray()
        val handlers = actions.values.toList()
        AlertDialog.Builder(this)
            .setTitle("Actions")
            .setItems(labels) { _, which -> handlers[which].invoke() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareAudio(file: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share recording"))
        } catch (e: Exception) {
            Toast.makeText(this, "Could not share the recording", Toast.LENGTH_SHORT).show()
            e.printStackTrace()
        }
    }

    /**
     * Re-runs a stored recording through a chosen model. This is the A/B that turns "the
     * transcription was bad" into evidence about whether the audio or the model was at fault.
     */
    private fun showRetranscribeDialog(
        entry: TranscriptionHistory.Entry,
        audioFile: java.io.File
    ) {
        val apiKey = getApiKey().orEmpty()
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Set your Groq API key in Settings first", Toast.LENGTH_SHORT).show()
            showApiKeyDialog()
            return
        }

        val models = arrayOf(
            AudioTranscriber.MODEL_TURBO to "whisper-large-v3-turbo (the usual model)",
            AudioTranscriber.MODEL_LARGE to "whisper-large-v3 (slower, more accurate)"
        )

        AlertDialog.Builder(this)
            .setTitle("Re-transcribe with")
            .setItems(models.map { it.second }.toTypedArray()) { _, which ->
                val model = models[which].first
                Toast.makeText(this, "Re-transcribing…", Toast.LENGTH_SHORT).show()
                AudioTranscriber.transcribe(
                    file = audioFile,
                    apiKey = apiKey,
                    jargon = getJargon().orEmpty(),
                    model = model,
                    onRequest = { GroqUsage.recordSent(applicationContext, model) },
                    onResponse = { response ->
                        // A 429 here also keeps the next recording off this model. The
                        // re-transcription itself never switches: the user chose it.
                        val refusedFor = if (response.code == 429) {
                            RecordingService.retryAfterSeconds(response.header("retry-after"), null, 429)
                        } else {
                            0L
                        }
                        GroqUsage.record(
                            applicationContext,
                            model,
                            response.headers,
                            success = response.isSuccessful,
                            audioSeconds = entry.durationSeconds ?: 0,
                            refusedForSeconds = refusedFor
                        )
                        runOnUiThread { if (!isFinishing && !isDestroyed) refreshUsage() }
                    },
                    onSuccess = { parsed ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            showRetranscribeComparison(entry, parsed, model, models[which].second)
                        }
                    },
                    onError = { error ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                            showHistoryDetail(entry)
                        }
                    }
                )
            }
            .setNegativeButton("Cancel") { _, _ -> showHistoryDetail(entry) }
            .show()
    }

    private fun showRetranscribeComparison(
        entry: TranscriptionHistory.Entry,
        parsed: TranscriptionResponse.Parsed,
        model: String,
        modelLabel: String
    ) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun label(text: String) = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, gap, 0, 0)
        }

        fun bodyText(text: String) = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextIsSelectable(true)
        }

        container.addView(label("Current" + entry.modelLabel()?.let { " — $it" }.orEmpty()))
        container.addView(bodyText(entry.rawText))
        container.addView(label("New — $modelLabel"))
        container.addView(bodyText(parsed.text))

        val candidate = entry.copy(
            avgLogprob = parsed.avgLogprob,
            maxNoSpeechProb = parsed.maxNoSpeechProb,
            maxCompressionRatio = parsed.maxCompressionRatio
        )
        candidate.qualityWarning()?.let {
            container.addView(
                TextView(this).apply {
                    text = "⚠ The new transcription also looks unreliable — $it"
                    textSize = 12f
                    setPadding(0, gap, 0, 0)
                }
            )
        }

        AlertDialog.Builder(this)
            .setTitle("Re-transcription")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Replace") { _, _ ->
                // Only the raw text, its statistics and its model change; polish stays the user's.
                val updated = candidate.copy(rawText = parsed.text, model = model)
                TranscriptionHistory.update(this, updated)
                Toast.makeText(this, "Transcription replaced", Toast.LENGTH_SHORT).show()
                showHistoryDetail(updated)
            }
            .setNegativeButton("Keep existing") { _, _ -> showHistoryDetail(entry) }
            .show()
    }

    private fun rePolishHistoryEntry(entry: TranscriptionHistory.Entry) {
        val apiKey = getApiKey().orEmpty()
        if (apiKey.isBlank()) {
            Toast.makeText(this, "Set your Groq API key in Settings first", Toast.LENGTH_SHORT).show()
            showApiKeyDialog()
            return
        }
        if (isPolishing) {
            Toast.makeText(this, "Polish already in progress", Toast.LENGTH_SHORT).show()
            return
        }

        val preset = PolishPresets.getSelected(this)
        isPolishing = true
        Toast.makeText(this, "Re-polishing with ${preset.name}…", Toast.LENGTH_SHORT).show()

        countPolishRequest(getPolishModel())
        polisher.polish(
            rawText = entry.rawText,
            apiKey = apiKey,
            systemPrompt = PolishPresets.buildSystemPrompt(preset, getJargon().orEmpty()),
            model = getPolishModel(),
            enforceLengthGuard = preset.id == PolishPresets.ID_CLEAN_PROSE,
            onSuccess = { polished ->
                val updated = entry.copy(polishedText = polished)
                TranscriptionHistory.update(applicationContext, updated)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    isPolishing = false
                    Toast.makeText(this@MainActivity, "Note re-polished", Toast.LENGTH_SHORT).show()
                    showHistoryDetail(updated)
                }
            },
            onError = { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    isPolishing = false
                    // The entry is untouched — an existing polish is not overwritten by a
                    // failed re-polish, and the raw text was never at risk.
                    showHistoryDetail(entry)
                    showPolishFailure(error)
                }
            }
        )
    }

    // endregion

    // region Polish presets

    private fun updatePresetButton() {
        btnPolishPreset.text = "${PolishPresets.getSelected(this).name} ▾"
    }

    /** Quick selector: pick the preset the next polish will use. */
    private fun showPresetChooserDialog() {
        val presets = PolishPresets.getAll(this)
        val selectedId = PolishPresets.getSelected(this).id
        val names = presets.map { it.name }.toTypedArray()
        val checked = presets.indexOfFirst { it.id == selectedId }

        AlertDialog.Builder(this)
            .setTitle("Polish preset")
            .setSingleChoiceItems(names, checked) { dialog, which ->
                PolishPresets.setSelected(this, presets[which].id)
                updatePresetButton()
                dialog.dismiss()
                Toast.makeText(this, "Using \"${presets[which].name}\"", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Manage…") { _, _ -> showPresetManagerDialog() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPresetManagerDialog() {
        val presets = PolishPresets.getAll(this)
        val labels = presets.map { preset ->
            if (preset.isBuiltIn) "${preset.name}  ·  built-in" else preset.name
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Polish presets")
            .setItems(labels) { _, which -> showPresetEditDialog(presets[which]) }
            .setNeutralButton("Add new") { _, _ -> showPresetEditDialog(null) }
            .setNegativeButton("Close", null)
            .show()
    }

    /** @param existing null to create a new preset. */
    private fun showPresetEditDialog(existing: PolishPresets.Preset?) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val nameLabel = TextView(this).apply {
            text = "Name"
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val nameInput = EditText(this).apply {
            setText(existing?.name.orEmpty())
            hint = "Preset name"
            setSingleLine(true)
            textSize = 16f
        }

        val promptLabel = TextView(this).apply {
            text = "System prompt"
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, gap, 0, 0)
        }
        val promptInput = EditText(this).apply {
            setText(existing?.prompt.orEmpty())
            hint = "Instructions sent as the system message"
            textSize = 14f
            minLines = 6
            maxLines = 16
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(gap, gap, gap, gap)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }

        val hint = TextView(this).apply {
            text = "The transcript is sent separately as the user message. Jargon Dictionary " +
                "terms are appended automatically, or inserted at " +
                "${PolishPresets.JARGON_PLACEHOLDER} if you include it. Use " +
                "${PolishPresets.TODAY_PLACEHOLDER} to insert today's date and weekday."
            textSize = 12f
            setPadding(0, gap, 0, 0)
        }

        container.addView(nameLabel)
        container.addView(nameInput)
        container.addView(promptLabel)
        container.addView(promptInput)
        container.addView(hint)

        val scrollView = ScrollView(this).apply { addView(container) }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New preset" else "Edit preset")
            .setView(scrollView)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel") { _, _ -> showPresetManagerDialog() }

        // Built-ins can be restored to their shipped text; custom presets can be removed.
        if (existing != null) {
            if (existing.isBuiltIn) {
                builder.setNeutralButton("Reset") { _, _ -> confirmResetPreset(existing) }
            } else {
                builder.setNeutralButton("Delete") { _, _ -> confirmDeletePreset(existing) }
            }
        }

        val dialog = builder.create()
        dialog.show()

        // Override after show() so validation failures keep the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameInput.text.toString().trim()
            val prompt = promptInput.text.toString().trim()
            if (name.isEmpty() || prompt.isEmpty()) {
                Toast.makeText(this, "Name and prompt are both required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (existing == null) {
                val created = PolishPresets.add(this, name, prompt)
                if (created == null) {
                    Toast.makeText(this, "Could not save preset", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                PolishPresets.setSelected(this, created.id)
                Toast.makeText(this, "Preset saved and selected", Toast.LENGTH_SHORT).show()
            } else {
                PolishPresets.update(this, existing.copy(name = name, prompt = prompt))
                Toast.makeText(this, "Preset saved", Toast.LENGTH_SHORT).show()
            }
            updatePresetButton()
            dialog.dismiss()
            showPresetManagerDialog()
        }
    }

    private fun confirmResetPreset(preset: PolishPresets.Preset) {
        AlertDialog.Builder(this)
            .setTitle("Reset \"${preset.name}\"?")
            .setMessage("Restores the built-in name and prompt text. Your edits to this preset are lost.")
            .setPositiveButton("Reset") { _, _ ->
                PolishPresets.resetToDefault(this, preset.id)
                updatePresetButton()
                Toast.makeText(this, "Preset reset", Toast.LENGTH_SHORT).show()
                showPresetManagerDialog()
            }
            .setNegativeButton("Cancel") { _, _ -> showPresetManagerDialog() }
            .show()
    }

    private fun confirmDeletePreset(preset: PolishPresets.Preset) {
        AlertDialog.Builder(this)
            .setTitle("Delete \"${preset.name}\"?")
            .setMessage("This permanently removes the preset.")
            .setPositiveButton("Delete") { _, _ ->
                PolishPresets.delete(this, preset.id)
                updatePresetButton()
                Toast.makeText(this, "Preset deleted", Toast.LENGTH_SHORT).show()
                showPresetManagerDialog()
            }
            .setNegativeButton("Cancel") { _, _ -> showPresetManagerDialog() }
            .show()
    }

    // endregion

    private fun showApiKeyDialog() {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Settings")
        builder.setMessage("Please enter your Groq API key to use dictation.")

        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(50, 40, 50, 10)

        val apiKeyInput = EditText(this).apply {
            setText(getApiKey())
            hint = "Groq API key"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        layout.addView(apiKeyInput)

        val autoPolishCheckbox = CheckBox(this).apply {
            text = "Auto-polish after transcription"
            isChecked = isAutoPolishEnabled()
            setPadding(0, 24, 0, 0)
        }
        layout.addView(autoPolishCheckbox)

        val autoPolishHint = TextView(this).apply {
            text = "When enabled, Stow runs a second free-tier-friendly Groq pass using the selected polish preset and goes straight to the editable result with the polished text already copied — no confirmation step. Use Show raw on the result screen if a polish goes wrong. Disable this to go straight to the raw transcript instead."
            textSize = 12f
            setPadding(8, 8, 8, 0)
        }
        layout.addView(autoPolishHint)

        val presetsButton = Button(this).apply {
            text = "Polish presets…"
            setPadding(0, 24, 0, 0)
            setOnClickListener { showPresetManagerDialog() }
        }
        layout.addView(presetsButton)

        val bridgeButton = Button(this).apply {
            text = "Webhook & Wrist Bridge…"
            setPadding(0, 16, 0, 0)
            setOnClickListener { BridgeSettingsDialog.show(this@MainActivity) }
        }
        layout.addView(bridgeButton)

        val polishModelLabel = TextView(this).apply {
            text = "Polish model"
            setPadding(0, 24, 0, 0)
        }
        layout.addView(polishModelLabel)

        val polishModelInput = EditText(this).apply {
            setText(getPolishModel())
            hint = TranscriptionPolisher.MODEL
            setSingleLine()
        }
        layout.addView(polishModelInput)

        // Groq retires chat models on its own schedule; this field is what keeps that from
        // being an app update. Transcription is not affected and has no field here.
        val polishModelHint = TextView(this).apply {
            text = "The Groq chat model used for polish. Default is ${TranscriptionPolisher.MODEL}. " +
                "If Groq retires it, put a current id from console.groq.com/docs/models here — " +
                "leave it empty to go back to the default. Transcription is unaffected."
            textSize = 12f
            setPadding(8, 4, 8, 0)
        }
        layout.addView(polishModelHint)

        // Recent recordings are kept on device for troubleshooting; be honest about the cost.
        val audioButton = Button(this).apply {
            text = clearAudioButtonLabel()
            setOnClickListener {
                val files = retainedAudioFiles()
                if (files.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No saved recordings", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                files.forEach { it.delete() }
                text = clearAudioButtonLabel()
                Toast.makeText(this@MainActivity, "Saved recordings deleted", Toast.LENGTH_SHORT).show()
            }
        }
        layout.addView(audioButton)

        val audioHint = TextView(this).apply {
            text = "Stow keeps the last ${RecordingService.MAX_RETAINED_AUDIO} recordings so a bad transcription can be shared or re-run from history. They are deleted automatically after a week."
            textSize = 12f
            setPadding(8, 4, 8, 0)
        }
        layout.addView(audioHint)

        // Enough fields now that a short screen would clip the buttons.
        builder.setView(ScrollView(this).apply { addView(layout) })

        builder.setPositiveButton("Save") { dialog, _ ->
            val key = apiKeyInput.text.toString().trim()
            // Store blank rather than the default string, so a future default change
            // reaches anyone who never overrode it.
            val polishModel = polishModelInput.text.toString().trim()
            sharedPreferences.edit()
                .putString("api_key", key)
                .putBoolean(PREF_AUTO_POLISH, autoPolishCheckbox.isChecked)
                .putString(
                    PREF_POLISH_MODEL,
                    if (polishModel == TranscriptionPolisher.MODEL) "" else polishModel
                )
                .apply()
            WearConfigSync.sync(this, force = true)
            dialog.dismiss()
        }

        builder.setNegativeButton("Cancel") { dialog, _ ->
            dialog.cancel()
        }

        builder.setCancelable(false)
        builder.show()
    }

    private fun showJargonDialog() {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Custom Vocabulary / Jargon")
        builder.setMessage("Enter comma-separated terms (e.g., CAD, HVAC, structural load)")

        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(50, 40, 50, 10)

        val jargonInput = EditText(this)
        jargonInput.setText(getJargon())
        layout.addView(jargonInput)

        builder.setView(layout)

        builder.setPositiveButton("Save") { dialog, _ ->
            val jargonText = jargonInput.text.toString().trim()
            sharedPreferences.edit()
                .putString("api_jargon", jargonText)
                .apply()
            WearConfigSync.sync(this, force = true)
            dialog.dismiss()
        }

        builder.setNegativeButton("Cancel") { dialog, _ ->
            dialog.cancel()
        }

        builder.show()
    }

    private fun showInfoDialog() {
        val message = TextView(this).apply {
            text = "Stow is an open-source background dictation app.\n\n" +
                "After each transcription, choose raw or polished — Stow copies your choice and opens an editable result screen. Use Copy to refresh the clipboard after edits, or Start at the top for the next recording.\n\n" +
                "History stores timestamp, duration, raw, and polished text. Search, open a note, re-polish, export, or delete — all offline on device.\n\n" +
                "View GitHub Repository:\nhttps://github.com/mds08011/stow\n\n" +
                "View Changelog & Updates:\nhttps://github.com/mds08011/stow/releases"
            setPadding(50, 40, 50, 40)
            textSize = 16f
            Linkify.addLinks(this, Linkify.WEB_URLS)
        }

        AlertDialog.Builder(this)
            .setTitle("Stow App - v${BuildConfig.VERSION_NAME}")
            .setView(message)
            .setPositiveButton("Close", null)
            .setNeutralButton("Check for Updates") { _, _ ->
                checkForUpdates()
            }
            .show()
    }

    private fun loadInitialUsage() = refreshUsage()

    /** Redraws the usage line from [GroqUsage]. See that object for what each figure means. */
    private fun refreshUsage() {
        val report = GroqUsage.report(this)
        tvUsage.text = report.text
        when (report.level) {
            GroqUsage.Level.OVER -> tvUsage.setTextColor(0xFFEF5350.toInt())
            GroqUsage.Level.WARN -> tvUsage.setTextColor(0xFFFFB300.toInt())
            GroqUsage.Level.NORMAL -> tvUsage.setTextColor(usageDefaultColors)
        }
        usageDetail = report.detail
    }

    private var usageDetail = ""
    private lateinit var usageDefaultColors: android.content.res.ColorStateList

    private fun showUsageDetail() {
        AlertDialog.Builder(this)
            .setTitle("Groq usage")
            .setMessage(usageDetail)
            .setPositiveButton("Close", null)
            .show()
    }

    private var downloadReceiver: BroadcastReceiver? = null

    /**
     * Once a day when Stow comes to the front, quietly: an update is offered if there is
     * one, and nothing is said otherwise. Until 2.8.6 the check ran only from About, so a
     * release could sit unnoticed.
     */
    private fun checkForUpdatesDaily() {
        // A debug build is a different app to Android. It would download the release APK
        // and install it as a second Stow beside itself.
        if (BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        val last = sharedPreferences.getLong(PREF_LAST_UPDATE_CHECK, 0L)
        if (now - last < 24 * 60 * 60 * 1000L) return
        sharedPreferences.edit().putLong(PREF_LAST_UPDATE_CHECK, now).apply()
        checkForUpdates(silent = true)
    }

    private fun checkForUpdates(silent: Boolean = false) {
        if (BuildConfig.DEBUG) {
            if (!silent) {
                Toast.makeText(this, "This is a debug build. It is updated by hand.", Toast.LENGTH_LONG).show()
            }
            return
        }
        val client = okhttp3.OkHttpClient()
        val request = okhttp3.Request.Builder()
            .url("https://api.github.com/repos/mds08011/stow/releases/latest")
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (silent) return
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Failed to check for updates", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val responseBody = response.body?.string()
                if (response.isSuccessful && responseBody != null) {
                    try {
                        val jsonObject = org.json.JSONObject(responseBody)
                        val tagName = jsonObject.getString("tag_name")
                        val assets = jsonObject.getJSONArray("assets")
                        val downloadUrl = selectPhoneApkUrl(assets)

                        val version = tagName.removePrefix("v")
                        val currentVersion = BuildConfig.VERSION_NAME

                        val comparison = compareVersions(version, currentVersion)
                        if (comparison == null) {
                            if (silent) return
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, "Error parsing version", Toast.LENGTH_SHORT).show()
                            }
                        } else if (comparison > 0 && downloadUrl.isNotEmpty()) {
                            runOnUiThread {
                                // The daily check never interrupts a recording; it asks again tomorrow.
                                if (silent && isRecording) return@runOnUiThread
                                if (!isFinishing && !isDestroyed) showUpdateDialog(version, downloadUrl)
                            }
                        } else if (!silent) {
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, "App is up to date", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        })
    }

    /**
     * Compares dotted version strings component-wise: negative, zero or positive like
     * [Comparator], or null when either side is not numeric.
     *
     * Replaces a toDouble() comparison that read "2.10" as 2.1 (so it would have gone
     * backwards from 2.4) and threw outright on three-part tags such as "2.4.1".
     */
    private fun compareVersions(a: String, b: String): Int? {
        val left = a.trim().removePrefix("v").split(".")
        val right = b.trim().removePrefix("v").split(".")
        val parts = maxOf(left.size, right.size)
        for (i in 0 until parts) {
            val l = (left.getOrNull(i) ?: "0").toIntOrNull() ?: return null
            val r = (right.getOrNull(i) ?: "0").toIntOrNull() ?: return null
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    private fun showUpdateDialog(version: String, downloadUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("Update Available")
            .setMessage("Update Available: v$version. Do you want to download and install?")
            .setPositiveButton("Update") { _, _ ->
                downloadAndInstallUpdate(downloadUrl, "stow-v$version.apk")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun downloadAndInstallUpdate(url: String, fileName: String) {
        downloadReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
            downloadReceiver = null
        }

        val request = android.app.DownloadManager.Request(android.net.Uri.parse(url))
            .setTitle("Stow Update")
            .setDescription("Downloading update $fileName")
            .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, android.os.Environment.DIRECTORY_DOWNLOADS, fileName)

        val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
        val downloadId = downloadManager.enqueue(request)

        downloadReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id == downloadId) {
                    installApk(fileName)
                    try {
                        unregisterReceiver(this)
                    } catch (_: Exception) {
                    }
                    downloadReceiver = null
                }
            }
        }

        // DownloadManager broadcasts from the downloads provider process, not this app,
        // so Android 14 drops ACTION_DOWNLOAD_COMPLETE under RECEIVER_NOT_EXPORTED.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                downloadReceiver,
                IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                Context.RECEIVER_EXPORTED
            )
        } else {
            registerReceiver(
                downloadReceiver,
                IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            )
        }
        Toast.makeText(this, "Downloading update...", Toast.LENGTH_SHORT).show()
    }

    private fun installApk(fileName: String) {
        try {
            val file = java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), fileName)
            if (!file.exists()) return

            // A release carries three APKs, and the watch app shares this app's id and
            // signing key, so Android would install it over the phone app without a word.
            val refusal = downloadedApkRefusal(file)
            if (refusal != null) {
                file.delete()
                if (isFinishing || isDestroyed) return
                AlertDialog.Builder(this)
                    .setTitle("Update not installed")
                    .setMessage(refusal)
                    .setPositiveButton("Close", null)
                    .show()
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                if (isFinishing || isDestroyed) return
                AlertDialog.Builder(this)
                    .setTitle("Allow app installs")
                    .setMessage(
                        "Android requires permission for Stow to install downloaded updates. " +
                            "Enable \"Allow from this source\" on the next screen, then check for updates again."
                    )
                    .setPositiveButton("Open Settings") { _, _ ->
                        try {
                            startActivity(
                                Intent(
                                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    android.net.Uri.parse("package:$packageName")
                                )
                            )
                        } catch (e: Exception) {
                            Toast.makeText(
                                this,
                                "Open Settings → Apps → Stow → Install unknown apps",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return
            }

            val uri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                file
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to install update: ${e.message}", Toast.LENGTH_SHORT).show()
            e.printStackTrace()
        }
    }

    /** Why the APK at [file] must not be installed over this app, or null when it may be. */
    private fun downloadedApkRefusal(file: java.io.File): String? {
        val info = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_CONFIGURATIONS)
        } catch (e: Exception) {
            null
        } ?: return null // Unreadable: Android's own installer refuses it and says why.
        return apkRefusal(
            archivePackage = info.packageName,
            requiredFeatures = info.reqFeatures?.mapNotNull { it.name }.orEmpty(),
            ownPackage = packageName
        )
    }

    companion object {
        private const val PREF_AUTO_POLISH = "auto_polish"

        /** One waiting recording in a list: when it was made, how long and how large. */
        internal fun waitingLabel(whenText: String, durationSeconds: Int, bytes: Long): String {
            val length = when {
                durationSeconds <= 0 -> null
                durationSeconds < 60 -> "$durationSeconds s"
                else -> "${durationSeconds / 60} min"
            }
            val size = String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024 * 1024))
            return listOfNotNull(whenText, length, size).joinToString(" · ")
        }

        /** A backup is text: years of notes fit in a few MB. Past this it is some other file. */
        private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024

        private const val FEATURE_WATCH = "android.hardware.type.watch"

        /**
         * Why a downloaded APK must not be installed as the phone app's update, or null
         * when it may be. A watch APK declares the watch feature; the watch app also has
         * this app's id, so the feature is the only thing that tells them apart.
         */
        internal fun apkRefusal(
            archivePackage: String?,
            requiredFeatures: List<String>,
            ownPackage: String
        ): String? = when {
            requiredFeatures.any { it == FEATURE_WATCH } ->
                "The download is a watch app, not the phone app. Nothing was installed. " +
                    "Get stow-app from the release page."
            archivePackage != null && archivePackage != ownPackage ->
                "The download is a different app ($archivePackage). Nothing was installed."
            else -> null
        }

        /** The words the Import dialog shows. Exposed for unit tests. */
        internal fun importSummary(
            result: TranscriptionHistory.ImportResult,
            tookJargon: Boolean,
            presetsAdded: Int,
            saved: Boolean
        ): String {
            val lines = mutableListOf<String>()
            lines += when (result.added) {
                0 -> "No new notes. Everything in the file is already in History."
                1 -> "Added 1 note."
                else -> "Added ${result.added} notes."
            }
            if (result.added > 0 && result.alreadyHere > 0) {
                lines += if (result.alreadyHere == 1) "1 was already here." else "${result.alreadyHere} were already here."
            }
            if (result.unreadable > 0) {
                lines += if (result.unreadable == 1) {
                    "1 entry in the file could not be read and was left out."
                } else {
                    "${result.unreadable} entries in the file could not be read and were left out."
                }
            }
            if (tookJargon) lines += "Jargon Dictionary taken from the file."
            if (presetsAdded > 0) {
                lines += if (presetsAdded == 1) "1 custom preset added." else "$presetsAdded custom presets added."
            }
            if (!saved) lines += "The notes are on screen but could not be written to storage. Import again."
            lines += "A backup holds no API key. Enter the key in Settings."
            return lines.joinToString("\n")
        }

        /**
         * Picks the phone APK from a GitHub Release assets array so the phone updater
         * never downloads the Wear OS companion APK (`stow-wear-*.apk`).
         */
        internal fun selectPhoneApkUrl(assets: org.json.JSONArray): String {
            var fallback = ""
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = if (asset.isNull("name")) "" else asset.optString("name", "")
                if (!name.endsWith(".apk")) continue
                val url = if (asset.isNull("browser_download_url")) "" else asset.optString("browser_download_url", "")
                if (url.isBlank()) continue
                if (name.startsWith("stow-app-")) return url
                if (!name.startsWith("stow-wear-") && !name.startsWith("stow-watchface-") && fallback.isEmpty()) {
                    fallback = url
                }
            }
            return fallback
        }
        private const val PREF_LAST_UPDATE_CHECK = "last_update_check"
        private const val PREF_POLISH_MODEL = "polish_model"
        private const val PREF_ASKED_BATTERY_OPT = "asked_battery_opt"
        private const val SEARCH_DEBOUNCE_MILLIS = 250L

        // Named because syncWithService has to recognise a status line that has gone stale.
        private const val STATUS_RECORDING = "Recording..."
        private const val STATUS_PAUSED = "Recording paused"
        private const val STATUS_UPLOADING = "Uploading and Transcribing..."
        private const val STATUS_SENDING_WAITING = "Signal is back. Sending the notes that were waiting…"

        /** When the screen last sent the queue on its own. Kept across rotations. */
        private var lastAutoSendAt = 0L
        /** Automatic sends failed in a row. See [UploadQueue.AUTO_SEND_MAX_FAILURES]. */
        private var autoSendFailures = 0

        private const val STATE_TRANSCRIPTION_TEXT = "transcriptionText"
        private const val STATE_TRANSCRIPTION_SEL_START = "transcriptionSelStart"
        private const val STATE_TRANSCRIPTION_SEL_END = "transcriptionSelEnd"
        private const val STATE_SHOWING_RESULT = "showingResult"
        private const val STATE_SHOWS_POLISHED = "resultShowsPolished"
        private const val STATE_RAW_TRANSCRIPTION = "lastRawTranscription"
        private const val STATE_DURATION = "lastDurationSeconds"
        private const val STATE_ENTRY_ID = "lastHistoryEntryId"
        private const val STATE_STATUS = "statusText"
        private const val STATE_ROUTE_LABEL = "lastRouteLabel"
        private const val STATE_ROUTE_RATE = "lastRouteSampleRate"
        private const val STATE_HISTORY_OPEN = "historyBrowserOpen"
        private const val STATE_HISTORY_QUERY = "historyQuery"
        private const val STATE_HISTORY_WATCH_ONLY = "historyWatchOnly"
        private const val STATE_HISTORY_SELECT_MODE = "historySelectMode"
        private const val STATE_HISTORY_SELECTED_IDS = "historySelectedIds"

        internal fun clampSelection(textLength: Int, rawStart: Int, rawEnd: Int): Pair<Int, Int> {
            val safeLen = textLength.coerceAtLeast(0)
            if (rawStart < 0 || rawEnd < 0) return safeLen to safeLen
            return rawStart.coerceIn(0, safeLen) to rawEnd.coerceIn(0, safeLen)
        }

        internal fun pendingResultToastMessage(alreadyCopied: Boolean): String =
            if (alreadyCopied) "Transcription ready" else "Transcription ready — copied"

        internal fun shouldAutoPolishPendingResult(
            rawOnly: Boolean,
            alreadyCopied: Boolean,
            autoPolishEnabled: Boolean,
            hasPolishedText: Boolean,
            hasRawText: Boolean
        ): Boolean = !rawOnly && !alreadyCopied && autoPolishEnabled && !hasPolishedText && hasRawText
    }
}
