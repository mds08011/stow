package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroqUsageTest {

    private val t0 = 1_800_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min
    private val clock: (Long) -> String = { "9:00" }
    private val turbo = AudioTranscriber.MODEL_TURBO
    private val chat = TranscriptionPolisher.MODEL

    private fun state() = mutableMapOf<String, GroqUsage.ModelState>()

    private fun call(
        s: MutableMap<String, GroqUsage.ModelState>,
        model: String,
        at: Long,
        audio: Int = 0,
        success: Boolean = true,
        limit: String? = null,
        remaining: String? = null,
        reset: String? = null
    ) = GroqUsage.apply(s, model, at, success, audio, limit, remaining, reset)

    @Test
    fun parsesGroqResetDurations() {
        assertEquals(179_560L, GroqUsage.parseDuration("2m59.56s"))
        assertEquals(7_660L, GroqUsage.parseDuration("7.66s"))
        assertEquals(3_720_000L, GroqUsage.parseDuration("1h2m"))
        assertEquals(250L, GroqUsage.parseDuration("250ms"))
        assertNull(GroqUsage.parseDuration(""))
        assertNull(GroqUsage.parseDuration("soon"))
    }

    @Test
    fun audioCountsTheTenSecondMinimumAndRollingWindows() {
        val s = state()
        call(s, turbo, t0, audio = 4)                     // billed as 10 s
        call(s, turbo, t0 + 30 * min, audio = 15 * 60)    // 15 min
        call(s, turbo, t0 + 2 * hour, audio = 6 * 60)     // 6 min, an hour later
        val now = t0 + 2 * hour + min
        val line = GroqUsage.summarize(s, now, clock)
        // Only the last call is inside the hour; all three are inside the day.
        assertTrue(line, line.contains("audio 6/30 min hr (20%)"))
        assertTrue(line, line.contains("22/120 min day (18%)"))
        assertTrue(line, line.contains("3/100 req (3%) Stow only"))
    }

    @Test
    fun entriesOlderThanADayDropOut() {
        val s = state()
        call(s, chat, t0)
        call(s, chat, t0 + 25 * hour)
        assertEquals(1, s.getValue(chat).calls.size)
    }

    @Test
    fun refusedRequestsKeepHeadersButAreNotCounted() {
        val s = state()
        call(s, turbo, t0, audio = 600, success = false, limit = "2000", remaining = "0", reset = "5m")
        assertEquals(0, s.getValue(turbo).calls.size)
        assertEquals(0, s.getValue(turbo).audio.size)
        assertEquals(0, s.getValue(turbo).header!!.remaining)
    }

    @Test
    fun beforeTheCutoverTheOldLimitIsShownAsGroqsOwnCount() {
        val s = state()
        call(s, chat, t0, limit = "1000", remaining = "940", reset = "1h")
        val line = GroqUsage.summarize(s, t0 + min, clock)
        assertTrue(line, line.contains("1/100 req (1%) Stow only"))
        assertTrue(line, line.contains("Groq: 940/1000 left all apps @9:00"))
    }

    @Test
    fun afterTheCutoverTheHeaderIsTheOrgWideFigure() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "37", reset = "6h")
        val line = GroqUsage.summarize(s, t0 + min, clock)
        assertTrue(line, line.contains("63/100 req (63%) all apps"))
    }

    @Test
    fun anExpiredHeaderFallsBackToStowsCount() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "37", reset = "10m")
        val line = GroqUsage.summarize(s, t0 + hour, clock)
        assertTrue(line, line.contains("1/100 req (1%) Stow only"))
    }

    @Test
    fun saysSoWhenGroqSendsNoRequestHeaders() {
        val s = state()
        call(s, turbo, t0, audio = 60)
        val line = GroqUsage.summarize(s, t0 + min, clock)
        assertTrue(line, line.contains("Groq sends no request count"))
    }

    @Test
    fun survivesARoundTripThroughStorage() {
        val s = state()
        call(s, turbo, t0, audio = 90, limit = "2000", remaining = "1990", reset = "2m")
        call(s, chat, t0 + min)
        val back = GroqUsage.decode(GroqUsage.encode(s))
        assertEquals(
            GroqUsage.summarize(s, t0 + 2 * min, clock),
            GroqUsage.summarize(back, t0 + 2 * min, clock)
        )
    }

    @Test
    fun nothingSentSaysSo() {
        assertTrue(GroqUsage.summarize(state(), t0, clock).contains("nothing sent"))
    }
}
