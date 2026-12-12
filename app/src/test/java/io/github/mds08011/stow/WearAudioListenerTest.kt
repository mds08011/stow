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
    fun `watch audio filename prefix is recognized for route tagging`() {
        assertTrue(RecordingService.isWatchAudioFile("/data/user/0/pkg/files/audio/audio_watch_w_1.m4a"))
        assertFalse(RecordingService.isWatchAudioFile("/data/user/0/pkg/files/audio/audio_1700000000.m4a"))
    }

    @Test
    fun `watch notes auto-copy in background and defer to MainActivity when UI is visible`() {
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = false, uiVisible = false))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = true, isWatchNote = false, uiVisible = false))
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = true, isWatchNote = true, uiVisible = false))
        assertTrue(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = true, uiVisible = false))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = false, isWatchNote = true, uiVisible = true))
        assertFalse(RecordingService.shouldCopyToClipboard(deferClipboard = true, isWatchNote = true, uiVisible = true))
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
