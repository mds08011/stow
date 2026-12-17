package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plan for sending a long recording in pieces. The cutting itself needs a phone and
 * is checked on one: see the device checks in docs/roadmap.md.
 */
class AudioPiecesTest {

    private val minute = 60_000L

    // region Which recordings go in pieces

    @Test
    fun `an ordinary note goes whole`() {
        assertFalse(AudioPieces.needsSplitting(bytes = 300_000, durationSeconds = 75))
        assertFalse(AudioPieces.needsSplitting(bytes = 4_700_000, durationSeconds = 20 * 60))
    }

    @Test
    fun `a recording over twenty minutes goes in pieces however small the file`() {
        assertTrue(AudioPieces.needsSplitting(bytes = 4_900_000, durationSeconds = 20 * 60 + 1))
    }

    @Test
    fun `a recording over twenty megabytes goes in pieces whatever its length`() {
        assertTrue(AudioPieces.needsSplitting(bytes = 20L * 1024 * 1024 + 1, durationSeconds = 0))
        assertFalse(AudioPieces.needsSplitting(bytes = 20L * 1024 * 1024, durationSeconds = 0))
    }

    // endregion

    // region Where the cuts fall

    @Test
    fun `what is left is divided evenly`() {
        // 21 minutes: three pieces of 7, not 10, 10 and 1.
        val total = 21 * minute
        val first = AudioPieces.targetEnd(0, total, AudioPieces.PIECE_MAX_MS)
        val second = AudioPieces.targetEnd(first, total, AudioPieces.PIECE_MAX_MS)
        val third = AudioPieces.targetEnd(second, total, AudioPieces.PIECE_MAX_MS)

        assertEquals(7 * minute, first)
        assertEquals(14 * minute, second)
        assertEquals(total, third)
    }

    @Test
    fun `no planned piece is longer than the limit and the plan always ends`() {
        for (totalSeconds in listOf(1, 59, 600, 601, 1201, 3599, 3600, 6000, 7201, 14_400)) {
            val total = totalSeconds * 1000L
            var at = 0L
            var pieces = 0
            while (at < total) {
                val end = AudioPieces.targetEnd(at, total, AudioPieces.PIECE_MAX_MS)
                assertTrue("piece must move forward at $totalSeconds s", end > at)
                assertTrue("piece of ${end - at} ms at $totalSeconds s", end - at <= AudioPieces.PIECE_MAX_MS)
                at = end
                pieces++
                assertTrue("too many pieces at $totalSeconds s", pieces <= 100)
            }
            assertEquals(total, at)
        }
    }

    @Test
    fun `a recording that fits in one piece is one piece`() {
        assertEquals(9 * minute, AudioPieces.targetEnd(0, 9 * minute, AudioPieces.PIECE_MAX_MS))
        assertEquals(1, AudioPieces.piecesLeft(0, 9 * minute, AudioPieces.PIECE_MAX_MS))
    }

    @Test
    fun `a recording just over the limit is two halves, not one piece and a sliver`() {
        val total = 10 * minute + 3_000
        val first = AudioPieces.targetEnd(0, total, AudioPieces.PIECE_MAX_MS)
        assertEquals(total / 2, first)
        assertEquals(total, AudioPieces.targetEnd(first, total, AudioPieces.PIECE_MAX_MS))
    }

    @Test
    fun `a run starts at the full piece length`() {
        assertEquals(
            AudioPieces.PIECE_MAX_MS,
            AudioPieces.startingPieceMs(saved = AudioPieces.PIECE_MAX_MS, forced = null, totalMs = 60 * minute)
        )
    }

    @Test
    fun `refusals in one run do not leave later runs sending slivers`() {
        // An earlier run was halved down to 75 seconds. An hour-long recording starts
        // the next run at the full length again.
        assertEquals(
            AudioPieces.PIECE_MAX_MS,
            AudioPieces.startingPieceMs(saved = 75_000, forced = null, totalMs = 60 * minute)
        )
        // A 12 minute recording Groq refused whole starts again at half of it.
        assertEquals(6 * minute, AudioPieces.startingPieceMs(saved = 75_000, forced = null, totalMs = 12 * minute))
    }

    @Test
    fun `a recording Groq refused whole starts at half its length`() {
        assertEquals(
            6 * minute,
            AudioPieces.startingPieceMs(saved = AudioPieces.PIECE_MAX_MS, forced = 6 * minute, totalMs = 12 * minute)
        )
        // Never above the limit, whatever is asked for.
        assertEquals(
            AudioPieces.PIECE_MAX_MS,
            AudioPieces.startingPieceMs(saved = AudioPieces.PIECE_MAX_MS, forced = 40 * minute, totalMs = 90 * minute)
        )
    }

    @Test
    fun `nothing is left to plan at or past the end`() {
        assertEquals(5 * minute, AudioPieces.targetEnd(5 * minute, 5 * minute, AudioPieces.PIECE_MAX_MS))
        assertEquals(0, AudioPieces.piecesLeft(5 * minute, 5 * minute, AudioPieces.PIECE_MAX_MS))
        assertEquals(6, AudioPieces.piecesLeft(0, 60 * minute, AudioPieces.PIECE_MAX_MS))
        assertEquals(4, AudioPieces.piecesLeft(20 * minute, 60 * minute, AudioPieces.PIECE_MAX_MS))
    }

    @Test
    fun `a refused recording is tried at half its length, and never over the limit`() {
        assertEquals(6 * minute, AudioPieces.pieceMaxAfterRefusal(12 * minute))
        assertEquals(AudioPieces.PIECE_MAX_MS, AudioPieces.pieceMaxAfterRefusal(90 * minute))
        // Too short for its size to be the trouble.
        assertNull(AudioPieces.pieceMaxAfterRefusal(90_000))
    }

    @Test
    fun `halving a refused piece stops at the floor`() {
        assertEquals(5 * minute, AudioPieces.halved(10 * minute))
        assertEquals(AudioPieces.PIECE_MIN_MS, AudioPieces.halved(2 * AudioPieces.PIECE_MIN_MS))
        assertNull(AudioPieces.halved(2 * AudioPieces.PIECE_MIN_MS - 2))
        var size: Long? = AudioPieces.PIECE_MAX_MS
        var steps = 0
        while (size != null) {
            size = AudioPieces.halved(size)
            steps++
        }
        assertTrue(steps in 2..10)
    }

    // endregion

    // region Cutting at a pause

    /** One level every 50 ms across [fromMs, toMs): speech, except inside the pauses. */
    private fun levels(fromMs: Long, toMs: Long, vararg pauses: LongRange, pauseRms: Double = 20.0) =
        (fromMs until toMs step 50).map { at ->
            AudioPieces.Level(at, if (pauses.any { at in it }) pauseRms else 3000.0 + (at % 7) * 100)
        }

    @Test
    fun `the cut lands inside the pause`() {
        val cut = AudioPieces.quietestCut(levels(0, 30_000, 12_000L..12_800L), targetMs = 15_000)
        assertNotNull(cut)
        assertTrue("cut at $cut", cut!! in 12_000L..12_800L)
    }

    @Test
    fun `of two pauses as quiet as each other the one nearer the planned cut wins`() {
        val cut = AudioPieces.quietestCut(
            levels(0, 30_000, 4_000L..4_600L, 17_000L..17_600L),
            targetMs = 15_000
        )
        assertTrue("cut at $cut", cut!! in 17_000L..17_600L)
    }

    @Test
    fun `a much quieter pause further off beats a breath nearby`() {
        val all = levels(0, 30_000, 4_000L..4_600L).map {
            // A breath at 14 s: quieter than speech, far from silent.
            if (it.atMs in 14_000L..14_600L) it.copy(rms = 900.0) else it
        }
        val cut = AudioPieces.quietestCut(all, targetMs = 15_000)
        assertTrue("cut at $cut", cut!! in 4_000L..4_600L)
    }

    @Test
    fun `speech all the way through has no pause to cut at`() {
        assertNull(AudioPieces.quietestCut(levels(0, 30_000), targetMs = 15_000))
    }

    @Test
    fun `a gap shorter than a pause is not one`() {
        // 100 ms of quiet: the gap inside a word, not between two.
        assertNull(AudioPieces.quietestCut(levels(0, 30_000, 15_000L..15_099L), targetMs = 15_000))
    }

    @Test
    fun `too little to listen to gives no cut`() {
        assertNull(AudioPieces.quietestCut(emptyList(), targetMs = 15_000))
        assertNull(AudioPieces.quietestCut(levels(0, 150), targetMs = 100))
    }

    @Test
    fun `silence throughout still gives a cut near the plan`() {
        val silent = (0L until 30_000 step 50).map { AudioPieces.Level(it, 0.0) }
        val cut = AudioPieces.quietestCut(silent, targetMs = 15_000)
        assertTrue("cut at $cut", cut!! in 14_500L..15_500L)
    }

    @Test
    fun `levels may arrive out of order and at uneven steps`() {
        val uneven = (levels(0, 30_000, 9_000L..9_900L).filterIndexed { i, _ -> i % 3 != 1 }).shuffled(java.util.Random(7))
        val cut = AudioPieces.quietestCut(uneven, targetMs = 10_000)
        assertTrue("cut at $cut", cut!! in 9_000L..9_900L)
    }

    // endregion

    // region Progress kept between tries

    private fun piece(endMs: Long, text: String, model: String = AudioTranscriber.MODEL_TURBO) =
        AudioPieces.Piece(endMs, model, text, avgLogprob = -0.2, maxNoSpeechProb = 0.1, maxCompressionRatio = 1.4)

    @Test
    fun `progress survives being written and read back`() {
        val progress = AudioPieces.Progress(sourceBytes = 9_000_000, sourceModified = 1_700_000_000_000, maxPieceMs = 5 * minute)
            .plus(piece(5 * minute, "First part."))
            .plus(AudioPieces.Piece(10 * minute, AudioTranscriber.MODEL_LARGE, ""))

        val back = AudioPieces.decode(AudioPieces.encode(progress), 9_000_000, 1_700_000_000_000)

        assertEquals(progress, back)
        assertEquals(10 * minute, back!!.doneUntilMs)
    }

    @Test
    fun `a fresh recording starts at the beginning`() {
        assertEquals(0L, AudioPieces.Progress(1, 2).doneUntilMs)
        assertEquals(AudioPieces.PIECE_MAX_MS, AudioPieces.Progress(1, 2).maxPieceMs)
    }

    @Test
    fun `progress kept for another recording is not used`() {
        val text = AudioPieces.encode(AudioPieces.Progress(9_000_000, 111).plus(piece(minute, "Hello.")))

        assertNull(AudioPieces.decode(text, sourceBytes = 9_000_001, sourceModified = 111))
        assertNull(AudioPieces.decode(text, sourceBytes = 9_000_000, sourceModified = 112))
        assertNotNull(AudioPieces.decode(text, sourceBytes = 9_000_000, sourceModified = 111))
    }

    @Test
    fun `progress that will not parse or runs backwards is not used`() {
        assertNull(AudioPieces.decode(null, 1, 2))
        assertNull(AudioPieces.decode("", 1, 2))
        assertNull(AudioPieces.decode("not json", 1, 2))
        assertNull(AudioPieces.decode("{}", 1, 2))
        val backwards = """{"sourceBytes":1,"sourceModified":2,"pieces":[
            {"endMs":60000,"model":"m","text":"a"},{"endMs":60000,"model":"m","text":"b"}]}"""
        assertNull(AudioPieces.decode(backwards, 1, 2))
    }

    @Test
    fun `a piece length outside the limits is brought back inside them`() {
        val huge = """{"sourceBytes":1,"sourceModified":2,"maxPieceMs":999999999,"pieces":[]}"""
        val tiny = """{"sourceBytes":1,"sourceModified":2,"maxPieceMs":5,"pieces":[]}"""
        assertEquals(AudioPieces.PIECE_MAX_MS, AudioPieces.decode(huge, 1, 2)!!.maxPieceMs)
        assertEquals(AudioPieces.PIECE_MIN_MS, AudioPieces.decode(tiny, 1, 2)!!.maxPieceMs)
    }

    // endregion

    // region Joining

    @Test
    fun `the pieces join in order with one space between them`() {
        val pieces = listOf(piece(minute, "  Pour the east footing first. "), piece(2 * minute, "Then strip the forms.\n"))
        assertEquals("Pour the east footing first. Then strip the forms.", AudioPieces.joinText(pieces))
    }

    @Test
    fun `a piece with no speech leaves a line saying which stretch it was`() {
        val pieces = listOf(piece(10 * minute, "Before the break."), piece(20 * minute + 5_000, ""), piece(30 * minute, "After it."))
        val joined = AudioPieces.combined(pieces)!!
        assertEquals("Before the break. [No speech heard from 10:00 to 20:05] After it.", joined.text)
    }

    @Test
    fun `a silent first piece is marked from the start`() {
        val pieces = listOf(piece(7 * minute, " "), piece(14 * minute, "Then it starts."))
        assertEquals("[No speech heard from 0:00 to 7:00] Then it starts.", AudioPieces.joinText(pieces))
    }

    @Test
    fun `positions past an hour read as hours`() {
        assertEquals("0:00", AudioPieces.clock(0))
        assertEquals("9:05", AudioPieces.clock(9 * minute + 5_900))
        assertEquals("1:09:05", AudioPieces.clock(69 * minute + 5_000))
    }

    @Test
    fun `a recording with no speech in any piece has no note`() {
        assertNull(AudioPieces.combined(listOf(piece(minute, ""), piece(2 * minute, "  "))))
        assertNull(AudioPieces.combined(emptyList()))
    }

    @Test
    fun `the joined note carries the worst figures and a length-weighted confidence`() {
        val pieces = listOf(
            AudioPieces.Piece(3 * minute, "m", "Long piece.", avgLogprob = -0.1, maxNoSpeechProb = 0.2, maxCompressionRatio = 1.2),
            AudioPieces.Piece(4 * minute, "m", "Short piece.", avgLogprob = -0.5, maxNoSpeechProb = 0.7, maxCompressionRatio = 2.6),
            // No speech: its figures say nothing about the note.
            AudioPieces.Piece(5 * minute, "m", "", avgLogprob = -3.0, maxNoSpeechProb = 0.99, maxCompressionRatio = 9.0)
        )
        val joined = AudioPieces.combined(pieces)!!

        assertEquals(-0.2, joined.avgLogprob!!, 1e-9)
        assertEquals(0.7, joined.maxNoSpeechProb!!, 1e-9)
        assertEquals(2.6, joined.maxCompressionRatio!!, 1e-9)
    }

    @Test
    fun `pieces without figures leave the note without them`() {
        val joined = AudioPieces.combined(listOf(AudioPieces.Piece(minute, "m", "Plain.")))!!
        assertNull(joined.avgLogprob)
        assertNull(joined.maxNoSpeechProb)
        assertNull(joined.maxCompressionRatio)
    }

    @Test
    fun `the note is labelled with the model that transcribed most of it`() {
        val pieces = listOf(
            piece(2 * minute, "a", AudioTranscriber.MODEL_TURBO),
            piece(9 * minute, "b", AudioTranscriber.MODEL_LARGE),
            piece(10 * minute, "c", AudioTranscriber.MODEL_TURBO)
        )
        assertEquals(AudioTranscriber.MODEL_LARGE, AudioPieces.mainModel(pieces, "fallback"))
        assertEquals("fallback", AudioPieces.mainModel(emptyList(), "fallback"))
    }

    // endregion

    // region What the screen says when a run stops part way

    @Test
    fun `a run stopped part way says how much is kept and where retry carries on`() {
        val progress = AudioPieces.Progress(1, 2).plus(piece(10 * minute, "a")).plus(piece(20 * minute, "b"))
        val note = AudioPieces.stoppedNote(progress, totalMs = 60 * minute)

        assertTrue(note, note.startsWith("2 of 6 pieces of this recording are transcribed and kept."))
        assertTrue(note, note.contains("Retry carries on from piece 3."))
    }

    @Test
    fun `a run stopped before its first piece adds nothing to the reason`() {
        assertEquals("", AudioPieces.stoppedNote(AudioPieces.Progress(1, 2), totalMs = 60 * minute))
    }

    // endregion

    // region Words on screen

    @Test
    fun `a size refusal carries Groq's own sentence`() {
        val body = """{"error":{"message":"Request too large for model. Limit 1800, requested 2400.","type":"x"}}"""
        val said = RecordingService.describeApiError(413, body)

        assertTrue(said, said.startsWith("Groq refused this recording as too large. The audio was kept."))
        assertTrue(said, said.contains("Groq said: Request too large for model. Limit 1800, requested 2400."))
    }

    @Test
    fun `a size refusal with no sentence in it still reads whole`() {
        for (body in listOf(null, "", "<html>413</html>", """{"error":{}}""", """{"error":"nope"}""", """{"error":{"message":null}}""")) {
            assertEquals(
                "Groq refused this recording as too large. The audio was kept.",
                RecordingService.describeApiError(413, body)
            )
        }
    }

    @Test
    fun `a very long sentence from Groq is cut short`() {
        val said = RecordingService.groqSaid("""{"error":{"message":"${"x".repeat(600)}"}}""")
        assertTrue(said.length < 270)
        assertTrue(said.endsWith("…"))
    }

    @Test
    fun `a waiting recording is listed by when it was made, its length and its size`() {
        assertEquals("Dec 17, 7:12 AM · 34 min · 8.1 MB", MainActivity.waitingLabel("Dec 17, 7:12 AM", 34 * 60 + 20, 8_500_000))
        assertEquals("Dec 17, 7:12 AM · 42 s · 0.2 MB", MainActivity.waitingLabel("Dec 17, 7:12 AM", 42, 170_000))
        // The queue does not always know the length.
        assertEquals("Dec 17, 7:12 AM · 0.0 MB", MainActivity.waitingLabel("Dec 17, 7:12 AM", 0, 44))
    }

    // endregion
}
