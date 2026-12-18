package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A recording with no audio in it, such as a tap and an instant stop, used to sit in the
 * Retry queue for good: Groq refused it with a 400 on every try. These cover the rule
 * that takes it out of the queue, and the History line that says where it went.
 */
class EmptyRecordingTest {

    /** Groq's answer to a recording with nothing in it, as seen on a phone on 2026-12-17. */
    private val tooShort = """{"error":{"message":"Audio file is too short. Minimum audio length is 0.01 seconds.",""" +
        """"type":"invalid_request_error","code":"audio_too_short"}}"""

    // region What Groq's refusal means

    @Test
    fun `Groq's too-short refusal is recognised`() {
        assertTrue(TranscriptionResponse.isAudioTooShort(tooShort))
        assertTrue(TranscriptionResponse.isAudioTooShort("""{"error":{"code":"audio_too_short"}}"""))
    }

    @Test
    fun `any other refusal is not too short and keeps its place in the queue`() {
        val others = listOf(
            """{"error":{"message":"file must be one of the following types","type":"invalid_request_error"}}""",
            """{"error":{"message":"could not process file","type":"invalid_request_error","code":"invalid_file"}}""",
            """{"error":{"message":"Audio file is too short.","code":null}}""",
            """{"error":{"message":"Audio file is too short.","code":400}}""",
            """{"error":"audio_too_short"}""",
            """{"code":"audio_too_short"}""",
            """{"text":""}""",
            "audio_too_short",
            "not json",
            "{}",
            "",
            "   "
        )
        for (body in others) assertFalse(body, TranscriptionResponse.isAudioTooShort(body))
        assertFalse(TranscriptionResponse.isAudioTooShort(null))
    }

    @Test
    fun `too short is not the same answer as no speech heard`() {
        assertFalse(TranscriptionResponse.isNoSpeech(tooShort))
        assertFalse(TranscriptionResponse.isAudioTooShort("""{"text":"  "}"""))
    }

    // endregion

    // region Groq's word alone does not take a recording out of the queue

    @Test
    fun `only a file too small to hold speech counts as empty`() {
        assertTrue(RecordingService.isEmptyRecording(0L))
        assertTrue(RecordingService.isEmptyRecording(1_200L))
        assertTrue(RecordingService.isEmptyRecording(RecordingService.EMPTY_AUDIO_MAX_BYTES))
        assertFalse(RecordingService.isEmptyRecording(RecordingService.EMPTY_AUDIO_MAX_BYTES + 1))
        // Ten seconds, a minute and half an hour at the capture bit rate of 32 kbps.
        for (seconds in listOf(10L, 60L, 1_800L)) {
            assertFalse("$seconds s", RecordingService.isEmptyRecording(seconds * 32_000 / 8))
        }
    }

    @Test
    fun `too short takes a recording out of the queue only when the file is tiny as well`() {
        val limit = RecordingService.EMPTY_AUDIO_MAX_BYTES
        assertTrue(RecordingService.leavesAsEmpty(400, tooShort, 1_200L))
        assertTrue(RecordingService.leavesAsEmpty(400, tooShort, limit))

        // A file that could hold speech stays under Retry whatever Groq says of it.
        assertFalse(RecordingService.leavesAsEmpty(400, tooShort, limit + 1))
        assertFalse(RecordingService.leavesAsEmpty(400, tooShort, 5L * 1024 * 1024))
        // A tiny file with any other refusal stays too.
        assertFalse(RecordingService.leavesAsEmpty(400, """{"error":{"code":"invalid_file"}}""", 1_200L))
        assertFalse(RecordingService.leavesAsEmpty(400, null, 1_200L))
        // And the same words under another status are that status's answer.
        for (status in listOf(200, 413, 422, 429, 500)) {
            assertFalse("$status", RecordingService.leavesAsEmpty(status, tooShort, 1_200L))
        }
    }

    @Test
    fun `a too-short refusal of a larger file is the recording's own problem and steps aside`() {
        assertFalse(RecordingService.leavesAsEmpty(400, tooShort, 40_000L))
        assertTrue(RecordingService.refusalIsTheRecordings(400, tooShort))
    }

    @Test
    fun `the size limit is a few seconds of audio and no more`() {
        val seconds = RecordingService.EMPTY_AUDIO_MAX_BYTES * 8 / 32_000
        assertTrue("$seconds s", seconds in 1..5)
    }

    // endregion

    // region What the History line keeps

    @Test
    fun `a file of no bytes keeps no audio and one with any bytes keeps it`() {
        assertNull(RecordingService.emptyRecordingAudioPath("/audio/a.m4a", 0L))
        assertNull(RecordingService.emptyRecordingAudioPath("/audio/a.m4a", -1L))
        assertEquals("/audio/a.m4a", RecordingService.emptyRecordingAudioPath("/audio/a.m4a", 1L))
        assertEquals("/audio/a.m4a", RecordingService.emptyRecordingAudioPath("/audio/a.m4a", 2_048L))
    }

    private fun line(id: String, noteId: String? = null, audioPath: String? = null) = TranscriptionHistory.Entry(
        id = id,
        timestampMillis = 1_700_000_000_000L,
        durationSeconds = null,
        rawText = TranscriptionHistory.NOTHING_RECORDED_TEXT,
        polishedText = null,
        routeLabel = "Watch mic",
        audioPath = audioPath,
        sourceNoteId = noteId
    )

    @Test
    fun `the line survives a save and a load with no model and its audio`() {
        val saved = TranscriptionHistory.serializeEntries(listOf(line("a", "watch-1", "/audio/a.m4a"), line("b")))
        val back = TranscriptionHistory.parseJson(saved)

        assertEquals(2, back.size)
        assertEquals("No speech recorded", back[0].rawText)
        assertEquals("No speech recorded", back[0].displayText())
        assertEquals("/audio/a.m4a", back[0].audioPath)
        assertEquals("watch-1", back[0].sourceNoteId)
        assertNull(back[0].model)
        assertNull(back[0].durationSeconds)
        assertNull(back[1].audioPath)
    }

    @Test
    fun `a watch note marked once is not marked again when it comes round a second time`() {
        val first = TranscriptionHistory.addOrReuseEntry(emptyList(), line("a", "watch-1"))
        val again = TranscriptionHistory.addOrReuseEntry(first.entries, line("b", "watch-1"))

        assertTrue(first.inserted)
        assertFalse(again.inserted)
        assertEquals(1, again.entries.size)
        assertEquals("a", again.entry.id)
    }

    @Test
    fun `two empty phone recordings each get their own line`() {
        val first = TranscriptionHistory.addOrReuseEntry(emptyList(), line("a"))
        val second = TranscriptionHistory.addOrReuseEntry(first.entries, line("b"))

        assertEquals(listOf("b", "a"), second.entries.map { it.id })
    }

    @Test
    fun `the line can be found by searching History`() {
        val entries = listOf(
            line("a"),
            TranscriptionHistory.Entry("n", 1_700_000_000_001L, 5, "Check the valve box.", null)
        )
        assertEquals(listOf("a"), TranscriptionHistory.filterEntries(entries, "no speech recorded").map { it.id })
    }

    // endregion
}
