package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroqUsageTest {

    private val t0 = 1_800_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min
    private val clock: (Long) -> String = { "+${(it - t0) / min}m" }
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

    private fun compact(s: Map<String, GroqUsage.ModelState>, now: Long) = GroqUsage.compact(s, now, clock)

    @Test
    fun matchesTheScreenshotCaseHighestFirst() {
        // 1 Dec, 5:41 PM: 25 min of audio this hour over 8 notes, 8 polishes.
        val s = state()
        repeat(8) { call(s, turbo, t0 + it * 5 * min, audio = 25 * 60 / 8) }
        repeat(8) { call(s, chat, t0 + it * 5 * min) }
        val (text, level) = compact(s, t0 + 40 * min)
        assertEquals(
            "Audio this hour 84% · today 21% · drops +60m\n" +
                "Polish 8% · Transcribe 8%\n" +
                "Updated +35m",
            text
        )
        assertEquals(GroqUsage.Level.WARN, level)
    }

    @Test
    fun audioCountsTheTenSecondMinimumAndRollingWindows() {
        val s = state()
        call(s, turbo, t0, audio = 4)                     // billed as 10 s
        call(s, turbo, t0 + 30 * min, audio = 15 * 60)    // 15 min
        call(s, turbo, t0 + 2 * hour, audio = 6 * 60)     // 6 min, an hour later
        val (text, _) = compact(s, t0 + 2 * hour + min)
        // Only the last call is inside the hour; all three are inside the day.
        assertTrue(text, text.startsWith("Audio this hour 20% · today 18%\n"))
        assertTrue(text, text.contains("Transcribe 3%"))
    }

    @Test
    fun aQuietHourLeavesTheDayWithItsFullLabel() {
        val s = state()
        call(s, turbo, t0, audio = 12 * 60)
        val (text, _) = compact(s, t0 + 2 * hour)
        assertTrue(text, text.startsWith("Audio today 10%\n"))
    }

    @Test
    fun overTheLimitIsRed() {
        val s = state()
        call(s, turbo, t0, audio = 31 * 60)
        assertEquals(GroqUsage.Level.OVER, compact(s, t0 + min).second)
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
    fun beforeTheCutoverGroqsOldLimitStaysInTheDetail() {
        val s = state()
        call(s, chat, t0, limit = "1000", remaining = "940", reset = "1h")
        assertTrue(compact(s, t0 + min).first.startsWith("Polish 1%\n"))
        val detail = GroqUsage.detail(s, t0 + min, clock)
        assertTrue(detail, detail.contains("Requests: 1 of 100 in 24 h, Stow only"))
        assertTrue(detail, detail.contains("Groq says 940 of 1000 requests left, all apps"))
    }

    @Test
    fun afterTheCutoverTheHeaderIsTheOrgWideFigure() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "20", reset = "6h")
        val (text, _) = compact(s, t0 + min)
        assertTrue(text, text.startsWith("Polish 80% · drops +360m\n"))
        assertTrue(GroqUsage.detail(s, t0 + min, clock).contains("80 of 100 today, all apps (Groq)"))
    }

    @Test
    fun anExpiredHeaderFallsBackToStowsCount() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "37", reset = "10m")
        assertTrue(compact(s, t0 + hour).first.startsWith("Polish 1%\n"))
    }

    @Test
    fun saysSoWhenGroqSendsNoRequestHeaders() {
        val s = state()
        call(s, turbo, t0, audio = 60)
        assertTrue(GroqUsage.detail(s, t0 + min, clock).contains("Groq sent no request count"))
    }

    @Test
    fun survivesARoundTripThroughStorage() {
        val s = state()
        call(s, turbo, t0, audio = 90, limit = "2000", remaining = "1990", reset = "2m")
        call(s, chat, t0 + min)
        val back = GroqUsage.decode(GroqUsage.encode(s))
        assertEquals(compact(s, t0 + 2 * min), compact(back, t0 + 2 * min))
        assertEquals(GroqUsage.detail(s, t0 + 2 * min, clock), GroqUsage.detail(back, t0 + 2 * min, clock))
    }

    @Test
    fun nothingSentSaysSo() {
        assertEquals("Groq: nothing used today", compact(state(), t0).first)
    }
}
