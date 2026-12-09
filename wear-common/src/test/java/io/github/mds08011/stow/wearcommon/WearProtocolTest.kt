package io.github.mds08011.stow.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearProtocolTest {

    @Test
    fun `channel path round-trips note id and duration`() {
        val path = WearProtocol.buildAudioChannelPath("w_1700000000_1", 42)
        assertEquals("/stow/v1/audio/w_1700000000_1/42", path)

        val parsed = WearProtocol.parseAudioChannelPath(path)
        assertEquals(WearProtocol.AudioChannelMeta("w_1700000000_1", 42), parsed)
    }

    @Test
    fun `channel path sanitizes unsafe id characters and clamps negative durations`() {
        val path = WearProtocol.buildAudioChannelPath("bad/id with spaces!", -5)
        assertEquals("/stow/v1/audio/badidwithspaces/0", path)
        assertEquals(
            WearProtocol.AudioChannelMeta("badidwithspaces", 0),
            WearProtocol.parseAudioChannelPath(path)
        )
    }

    @Test
    fun `malformed channel paths are rejected`() {
        assertNull(WearProtocol.parseAudioChannelPath(null))
        assertNull(WearProtocol.parseAudioChannelPath("/other/v1/audio/a/1"))
        assertNull(WearProtocol.parseAudioChannelPath("/stow/v1/audio/onlyid"))
        assertNull(WearProtocol.parseAudioChannelPath("/stow/v1/audio/id/notanumber"))
        assertNull(WearProtocol.parseAudioChannelPath("/stow/v1/audio/id/-3"))
        assertNull(WearProtocol.parseAudioChannelPath("/stow/v1/audio//10"))
    }

    @Test
    fun `status payload round-trips and truncates long detail`() {
        val longDetail = "word ".repeat(60)
        val encoded = WearProtocol.encodeStatus(
            WearProtocol.WatchStatus("n1", WearProtocol.STATUS_DONE, longDetail)
        )
        val decoded = WearProtocol.decodeStatus(encoded)
        assertEquals("n1", decoded?.noteId)
        assertEquals(WearProtocol.STATUS_DONE, decoded?.state)
        assertTrue((decoded?.detail?.length ?: 0) <= 161)
        assertTrue(decoded?.detail?.endsWith("…") == true)
    }

    @Test
    fun `corrupt status payload returns null`() {
        assertNull(WearProtocol.decodeStatus(null))
        assertNull(WearProtocol.decodeStatus(ByteArray(0)))
        assertNull(WearProtocol.decodeStatus("not json".toByteArray()))
        assertNull(WearProtocol.decodeStatus("""{"id":"","state":"done"}""".toByteArray()))
        assertNull(WearProtocol.decodeStatus("""{"id":null,"state":"done"}""".toByteArray()))
        val decodedNullDetail = WearProtocol.decodeStatus("""{"id":"n1","state":"done","detail":null}""".toByteArray())
        assertEquals("", decodedNullDetail?.detail)
    }

    @Test
    fun `preview snippet collapses whitespace and truncates cleanly`() {
        assertEquals("Hello world", WearProtocol.previewSnippet("  Hello\n  world  "))
        val snippet = WearProtocol.previewSnippet("a".repeat(120), maxLen = 20)
        assertEquals("a".repeat(20) + "…", snippet)
    }

    @Test
    fun `completed transcript round-trips with metrics and handles missing metrics`() {
        val full = WearProtocol.CompletedTranscript(
            noteId = "w_123",
            rawText = "Check invert elevation at MH-14",
            durationSeconds = 18,
            timestampMillis = 1_700_000_000_000L,
            model = GroqWhisperClient.MODEL_TURBO,
            avgLogprob = -0.25,
            maxNoSpeechProb = 0.12,
            maxCompressionRatio = 1.4
        )
        assertEquals(full, WearProtocol.decodeTranscript(WearProtocol.encodeTranscript(full)))

        val minimal = WearProtocol.CompletedTranscript(
            noteId = "w_124",
            rawText = "Quick note",
            durationSeconds = 4,
            timestampMillis = 1_700_000_001_000L,
            model = GroqWhisperClient.MODEL_LARGE
        )
        assertEquals(minimal, WearProtocol.decodeTranscript(WearProtocol.encodeTranscript(minimal)))

        assertNull(WearProtocol.decodeTranscript("""{"id":null,"rawText":"hi"}""".toByteArray()))
        assertNull(WearProtocol.decodeTranscript("""{"id":"w_1","rawText":null}""".toByteArray()))
    }
}
