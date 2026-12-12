package io.github.mds08011.stow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearAudioListenerTest {

    @Test
    fun `duplicate detection matches recorded note ids only`() {
        val ids = WearAudioListenerService.recordNoteId(null, "w_1")
        assertTrue(WearAudioListenerService.isDuplicateNoteId(ids, "w_1"))
        assertFalse(WearAudioListenerService.isDuplicateNoteId(ids, "w_2"))
    }

    @Test
    fun `recent note id ring drops oldest ids past limit`() {
        var csv: String? = null
        for (i in 1..5) {
            csv = WearAudioListenerService.recordNoteId(csv, "w_$i", maxSize = 3)
        }
        assertEquals("w_3,w_4,w_5", csv)
        assertFalse(WearAudioListenerService.isDuplicateNoteId(csv, "w_1"))
        assertTrue(WearAudioListenerService.isDuplicateNoteId(csv, "w_5"))
    }

    @Test
    fun `watch audio filename prefix is recognized and note id extracted`() {
        assertTrue(RecordingService.isWatchAudioFile("/data/user/0/pkg/files/audio/audio_watch_w_1.m4a"))
        assertFalse(RecordingService.isWatchAudioFile("/data/user/0/pkg/files/audio/audio_1700000000.m4a"))
        assertEquals("w_1", RecordingService.extractWatchNoteId("/data/user/0/pkg/files/audio/audio_watch_w_1.m4a"))
        assertEquals(null, RecordingService.extractWatchNoteId("/data/user/0/pkg/files/audio/audio_1700000000.m4a"))
    }

    @Test
    fun `single-owner clipboard rule respects active recording, watch ownership, and quiet retries`() {
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = false, isRecordingNow = false, quietRunNow = false))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = true, isWatchNote = false, isRecordingNow = false, quietRunNow = false))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = false, isRecordingNow = false, quietRunNow = true))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = false, isRecordingNow = true, quietRunNow = false))

        // Watch notes always copy on main thread when not recording (even if UI is open or riding behind a quiet retry),
        // and never clobber clipboard when a phone recording has started.
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = true, isWatchNote = true, isRecordingNow = false, quietRunNow = false))
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = true, isRecordingNow = false, quietRunNow = true))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = true, isRecordingNow = true, quietRunNow = false))
    }

    @Test
    fun `standalone sync commit sequence survives crash at every boundary without losing drops or duplicating history`() {
        var history = emptyList<TranscriptionHistory.Entry>()
        var drops = emptyList<WebhookDropQueue.Item>()
        var seenCsv: String? = null
        var syncedAcks = 0
        var flushes = 0
        var dispatches = 0

        fun runAttempt(
            failHistoryFlush: Boolean = false,
            failDropCommit: Boolean = false,
            failSeenCommit: Boolean = false
        ): WearAudioListenerService.StandaloneCommitOutcome {
            val noteId = "w_crash_1"
            return WearAudioListenerService.commitStandaloneTranscript(
                isDuplicate = { WearAudioListenerService.isDuplicateNoteId(seenCsv, noteId) },
                upsertHistory = {
                    val candidate = TranscriptionHistory.Entry(
                        id = "h_${history.size + 1}",
                        timestampMillis = 1_700_000_000_000L,
                        durationSeconds = 6,
                        rawText = "Check valve bolts",
                        polishedText = null,
                        sourceNoteId = noteId
                    )
                    val res = TranscriptionHistory.addOrReuseEntry(history, candidate)
                    history = res.entries
                    res.entry.id
                },
                flushHistory = { !failHistoryFlush },
                commitPendingDrops = {
                    if (failDropCommit) {
                        false
                    } else {
                        val item = WebhookDropQueue.Item(
                            noteId = noteId,
                            text = "Check valve bolts",
                            recordedAtMillis = 1_700_000_000_000L,
                            durationSeconds = 6,
                            route = "Watch mic (LTE/Wi-Fi)",
                            model = "whisper-large-v3-turbo",
                            webhookPending = true
                        )
                        drops = WebhookDropQueue.enqueueIfAbsent(drops, item)
                        true
                    }
                },
                commitSeenId = {
                    if (failSeenCommit) {
                        false
                    } else {
                        seenCsv = WearAudioListenerService.recordNoteId(seenCsv, noteId)
                        true
                    }
                },
                sendSyncedAck = { syncedAcks++ },
                triggerDropFlush = { flushes++ },
                onCommitted = { dispatches++ }
            )
        }

        // Boundary 1: history flush fails -> no ACK, no drop, no seen-ID.
        assertEquals(
            WearAudioListenerService.StandaloneCommitOutcome.ABORTED_HISTORY_FLUSH,
            runAttempt(failHistoryFlush = true)
        )
        assertEquals(0, syncedAcks)
        assertEquals(0, drops.size)
        assertEquals(null, seenCsv)

        // Boundary 2: history already landed on disk, drop commit fails -> no ACK, no duplicate history.
        assertEquals(
            WearAudioListenerService.StandaloneCommitOutcome.ABORTED_DROP_COMMIT,
            runAttempt(failDropCommit = true)
        )
        assertEquals(1, history.size)
        assertEquals(0, syncedAcks)
        assertEquals(0, drops.size)
        assertEquals(null, seenCsv)

        // Boundary 3: drop committed, seen-ID commit fails -> no ACK, drop preserved, history still 1.
        assertEquals(
            WearAudioListenerService.StandaloneCommitOutcome.ABORTED_SEEN_ID_COMMIT,
            runAttempt(failSeenCommit = true)
        )
        assertEquals(1, history.size)
        assertEquals(1, drops.size)
        assertEquals(0, syncedAcks)
        assertEquals(null, seenCsv)

        // Recovery retry: succeeds cleanly with zero duplicate History or Drop entries.
        assertEquals(
            WearAudioListenerService.StandaloneCommitOutcome.COMMITTED_AND_ACKED,
            runAttempt()
        )
        assertEquals(1, history.size)
        assertEquals(1, drops.size)
        assertEquals(1, syncedAcks)
        assertEquals(1, flushes)
        assertEquals(1, dispatches)

        // Boundary 4: watch missed STATUS_SYNCED and retries -> duplicate branch re-ACKs AND flushes drops.
        assertEquals(
            WearAudioListenerService.StandaloneCommitOutcome.DUPLICATE_ACKED,
            runAttempt()
        )
        assertEquals(1, history.size)
        assertEquals(1, drops.size)
        assertEquals(2, syncedAcks)
        assertEquals(2, flushes)
        assertEquals(1, dispatches)
    }

    @Test
    fun `standalone ui decision never clobbers clipboard when phone is busy`() {
        val busy = WearAudioListenerService.decideStandaloneUiAction(
            phoneBusy = true,
            uiVisible = true,
            textNotBlank = true
        )
        assertFalse(busy.shouldCopy)
        assertFalse(busy.shouldUpdatePendingResult)
        assertFalse(busy.shouldBroadcastSuccess)
        assertTrue(busy.shouldNotify)

        val idleVisible = WearAudioListenerService.decideStandaloneUiAction(
            phoneBusy = false,
            uiVisible = true,
            textNotBlank = true
        )
        assertTrue(idleVisible.shouldCopy)
        assertTrue(idleVisible.shouldUpdatePendingResult)
        assertTrue(idleVisible.shouldBroadcastSuccess)
        assertFalse(idleVisible.shouldNotify)

        val idleHidden = WearAudioListenerService.decideStandaloneUiAction(
            phoneBusy = false,
            uiVisible = false,
            textNotBlank = true
        )
        assertTrue(idleHidden.shouldCopy)
        assertTrue(idleHidden.shouldUpdatePendingResult)
        assertFalse(idleHidden.shouldBroadcastSuccess)
        assertTrue(idleHidden.shouldNotify)
    }

    @Test
    fun `phone updater skips wear apk even when listed first`() {
        val assets = JSONArray()
            .put(JSONObject().put("name", "stow-wear-v2.9.0.apk").put("browser_download_url", "https://example/wear.apk"))
            .put(JSONObject().put("name", "stow-app-v2.9.0.apk").put("browser_download_url", "https://example/phone.apk"))
        assertEquals("https://example/phone.apk", MainActivity.selectPhoneApkUrl(assets))
    }

    @Test
    fun `phone updater returns empty when only wear apk is present`() {
        val assets = JSONArray()
            .put(JSONObject().put("name", "stow-wear-v2.9.0.apk").put("browser_download_url", "https://example/wear.apk"))
        assertEquals("", MainActivity.selectPhoneApkUrl(assets))
    }

    @Test
    fun `phone updater falls back to legacy apk name when stow-app prefix is absent`() {
        val assets = JSONArray()
            .put(JSONObject().put("name", "app-release.apk").put("browser_download_url", "https://example/legacy.apk"))
        assertEquals("https://example/legacy.apk", MainActivity.selectPhoneApkUrl(assets))
    }
}
