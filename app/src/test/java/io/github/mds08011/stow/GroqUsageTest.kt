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
    private val large = AudioTranscriber.MODEL_LARGE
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
        reset: String? = null,
        refusedForMs: Long = 0
    ) = GroqUsage.apply(s, model, at, success, audio, limit, remaining, reset, refusedForMs)

    private fun refuse(s: MutableMap<String, GroqUsage.ModelState>, model: String, at: Long, forMs: Long) =
        call(s, model, at, success = false, refusedForMs = forMs)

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
    fun showsBothWhisperModelsThenRequests() {
        // 1 Dec, 5:41 PM: 25 min of audio this hour over 8 notes, 8 polishes.
        val s = state()
        repeat(8) { call(s, turbo, t0 + it * 5 * min, audio = 25 * 60 / 8) }
        repeat(8) { call(s, chat, t0 + it * 5 * min) }
        val (text, level) = compact(s, t0 + 40 * min)
        assertEquals(
            "Turbo hour 84% · day 21% · drops +60m\n" +
                "Large hour 0% · day 0%\n" +
                "Requests: Polish 8% · Turbo 8%\n" +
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
        assertTrue(text, text.startsWith("Turbo hour 20% · day 18%\n"))
        assertTrue(text, text.contains("Requests: Turbo 3%"))
    }

    @Test
    fun aQuietHourReadsZeroForTheHour() {
        val s = state()
        call(s, turbo, t0, audio = 12 * 60)
        val (text, _) = compact(s, t0 + 2 * hour)
        assertTrue(text, text.startsWith("Turbo hour 0% · day 10%\n"))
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
        assertTrue(compact(s, t0 + min).first.startsWith("Requests: Polish 1%\n"))
        val detail = GroqUsage.detail(s, t0 + min, clock)
        assertTrue(detail, detail.contains("Requests: 1 of 100 in 24 h, Stow only"))
        assertTrue(detail, detail.contains("Groq says 940 of 1000 requests left, all apps"))
    }

    @Test
    fun afterTheCutoverTheHeaderIsTheOrgWideFigure() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "20", reset = "6h")
        val (text, _) = compact(s, t0 + min)
        assertTrue(text, text.startsWith("Requests: Polish 80% · drops +360m\n"))
        assertTrue(GroqUsage.detail(s, t0 + min, clock).contains("80 of 100 today, all apps (Groq)"))
    }

    @Test
    fun anExpiredHeaderFallsBackToStowsCount() {
        val s = state()
        call(s, chat, t0, limit = "100", remaining = "37", reset = "10m")
        assertTrue(compact(s, t0 + hour).first.startsWith("Requests: Polish 1%\n"))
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

    // ---- choosing the model --------------------------------------------------------

    @Test
    fun aNoteGoesToTurboWhenTurboHasRoom() {
        val s = state()
        call(s, turbo, t0, audio = 20 * 60)
        assertEquals(GroqUsage.Choice(turbo, null), GroqUsage.choose(s, 5 * 60, t0 + min))
    }

    @Test
    fun aNoteThatWouldPassTurbosHourGoesToLarge() {
        // The 12/3 case: Turbo near the hourly limit, Large barely used.
        val s = state()
        call(s, turbo, t0, audio = 25 * 60)
        call(s, large, t0, audio = 60)
        val choice = GroqUsage.choose(s, 6 * 60, t0 + 10 * min)
        assertEquals(large, choice.model)
        assertTrue(choice.reason!!, choice.reason!!.contains("hourly"))
    }

    @Test
    fun aNoteThatWouldPassTurbosDayGoesToLarge() {
        val s = state()
        // 115 minutes spread over the morning, none of it in the last hour.
        repeat(5) { call(s, turbo, t0 + it * hour, audio = 23 * 60) }
        val choice = GroqUsage.choose(s, 6 * 60, t0 + 6 * hour)
        assertEquals(large, choice.model)
        assertTrue(choice.reason!!, choice.reason!!.contains("daily"))
    }

    @Test
    fun theTenSecondMinimumCountsTowardTheLimit() {
        val s = state()
        call(s, turbo, t0, audio = 30 * 60 - 5)
        assertEquals(large, GroqUsage.choose(s, 3, t0 + min).model)
    }

    @Test
    fun andTheOtherWayRoundWhenLargeIsOut() {
        val s = state()
        call(s, large, t0, audio = 29 * 60)
        assertEquals(turbo, GroqUsage.choose(s, 2 * 60, t0 + min, preferred = large).model)
    }

    @Test
    fun aModelGroqRefusedIsAvoidedUntilTheWaitRunsOut() {
        val s = state()
        refuse(s, turbo, t0, forMs = 5 * min)
        assertEquals(large, GroqUsage.choose(s, 60, t0 + min).model)
        assertEquals(turbo, GroqUsage.choose(s, 60, t0 + 6 * min).model)
    }

    @Test
    fun aSuccessClearsTheRefusal() {
        val s = state()
        refuse(s, turbo, t0, forMs = 10 * min)
        call(s, turbo, t0 + min, audio = 30)
        assertNull(s.getValue(turbo).refusedUntil)
        assertEquals(turbo, GroqUsage.choose(s, 60, t0 + 2 * min).model)
    }

    @Test
    fun whenBothAreOverByCountTurboStillGetsIt() {
        // Stow's count is not Groq's, so the note goes somewhere and Groq decides.
        val s = state()
        call(s, turbo, t0, audio = 28 * 60)
        call(s, large, t0, audio = 28 * 60)
        assertEquals(turbo, GroqUsage.choose(s, 5 * 60, t0 + min).model)
    }

    @Test
    fun whenBothAreOverAModelGroqHasNotRefusedGoesFirst() {
        val s = state()
        call(s, large, t0, audio = 28 * 60)
        refuse(s, turbo, t0, forMs = 10 * min)
        assertEquals(large, GroqUsage.choose(s, 5 * 60, t0 + min).model)
    }

    @Test
    fun whenGroqRefusedBothTheOneFreedFirstGetsIt() {
        val s = state()
        refuse(s, turbo, t0, forMs = 10 * min)
        refuse(s, large, t0, forMs = 3 * min)
        assertEquals(large, GroqUsage.choose(s, 60, t0 + min).model)
        assertEquals(120L, GroqUsage.untilAnyWhisperFree(s, t0 + min))
    }

    @Test
    fun theCountdownIsZeroWhileEitherModelIsFree() {
        val s = state()
        refuse(s, turbo, t0, forMs = 10 * min)
        assertEquals(0L, GroqUsage.untilAnyWhisperFree(s, t0 + min))
    }

    @Test
    fun otherWhisperSwapsTheTwo() {
        assertEquals(large, GroqUsage.otherWhisper(turbo))
        assertEquals(turbo, GroqUsage.otherWhisper(large))
    }

    // ---- showing a refusal ---------------------------------------------------------

    @Test
    fun aRefusedModelReadsOutUntilAndTurnsTheBlockRed() {
        val s = state()
        refuse(s, turbo, t0, forMs = 5 * min)
        val (text, level) = compact(s, t0 + min)
        assertTrue(text, text.startsWith("Turbo hour 0% · day 0% · out until +5m\nLarge hour 0% · day 0%"))
        assertEquals(GroqUsage.Level.OVER, level)
        val detail = GroqUsage.detail(s, t0 + min, clock)
        assertTrue(detail, detail.contains("Groq refused it. Notes go to Whisper large until +5m"))
    }

    @Test
    fun aRefusalSurvivesStorageAndExpires() {
        val s = state()
        refuse(s, large, t0, forMs = 5 * min)
        val back = GroqUsage.decode(GroqUsage.encode(s))
        assertEquals(t0 + 5 * min, back.getValue(large).refusedUntil)
        GroqUsage.prune(back, t0 + 6 * min)
        assertNull(back.getValue(large).refusedUntil)
    }

    @Test
    fun nothingSentSaysSo() {
        assertEquals("Groq: nothing used today", compact(state(), t0).first)
    }

    // ---- requests sent, not only requests answered -------------------------------------

    @Test
    fun aRequestThatNeverHearsBackIsStillCounted() {
        val s = state()
        // Sent, timed out after the upload, sent again by the automatic retry, answered.
        GroqUsage.noteSent(s, turbo, t0)
        GroqUsage.noteSent(s, turbo, t0 + min)
        call(s, turbo, t0 + 2 * min, audio = 30)

        val m = s.getValue(turbo)
        assertEquals(2, m.sent.size)
        assertEquals(1, m.calls.size)
        assertEquals(1, m.open.size)
        val detail = GroqUsage.detail(s, t0 + 3 * min, clock)
        assertTrue(detail, detail.contains("Stow sent 2 in 24 h: 1 ok, 1 no answer"))
    }

    @Test
    fun aRefusalIsSentAndAnsweredButNotCharged() {
        val s = state()
        GroqUsage.noteSent(s, turbo, t0)
        refuse(s, turbo, t0 + 1000, forMs = 5 * min)
        GroqUsage.noteSent(s, large, t0 + 2000)
        call(s, large, t0 + 3000, audio = 30)

        assertEquals(0, s.getValue(turbo).open.size)
        val detail = GroqUsage.detail(s, t0 + min, clock)
        assertTrue(detail, detail.contains("Stow sent 1 in 24 h: 0 ok, 1 refused or failed"))
        // The clean model's row would only repeat "1 of 100", so it is left out.
        assertTrue(detail, !detail.contains("Stow sent 1 in 24 h\n"))
    }

    @Test
    fun groqsCountAndStowsCountAreShownSideBySide() {
        val s = state()
        repeat(3) { i ->
            GroqUsage.noteSent(s, turbo, t0 + i * min)
            call(s, turbo, t0 + i * min + 1000, audio = 20, limit = "100", remaining = "${40 - i}", reset = "6h")
        }

        val detail = GroqUsage.detail(s, t0 + 5 * min, clock)

        // Groq says 62 used by every app on the key; this phone sent 3 of them.
        assertTrue(detail, detail.contains("Requests: 62 of 100 today, all apps (Groq)\n  Stow sent 3 in 24 h"))
    }

    @Test
    fun anAnswerWithNoRecordedSendStillCountsAsSent() {
        val s = state()
        call(s, chat, t0)
        assertEquals(1, s.getValue(chat).sent.size)
        assertEquals(0, s.getValue(chat).open.size)
    }

    @Test
    fun theWatchsOwnRequestsAreAddedWhenItsNoteSyncs() {
        val s = state()
        // Two tries on turbo, a 429, then large took it. Plus one blank note from earlier.
        GroqUsage.noteWatch(
            s,
            okModel = large,
            requests = mapOf(turbo to 3, large to 1),
            audioSeconds = 40,
            at = t0,
            now = t0 + min
        )

        assertEquals(3, s.getValue(turbo).sent.size)
        assertEquals(0, s.getValue(turbo).calls.size)
        assertEquals(1, s.getValue(large).calls.size)
        assertEquals(listOf(t0 to 40), s.getValue(large).audio)
        val detail = GroqUsage.detail(s, t0 + 2 * min, clock)
        assertTrue(detail, detail.contains("Stow sent 3 in 24 h: 0 ok, 3 refused or failed, 3 from the watch"))
        assertTrue(detail, detail.contains("Stow sent 1 in 24 h: 1 from the watch"))
        assertTrue(detail, detail.contains("Audio: 1 of 30 min this hour"))
    }

    @Test
    fun aWatchNoteWithNoReportStillCountsOneRequest() {
        val s = state()
        // A watch on the build before this one sends no count at all.
        GroqUsage.noteWatch(s, okModel = turbo, requests = emptyMap(), audioSeconds = 5, at = t0, now = t0)

        assertEquals(1, s.getValue(turbo).sent.size)
        assertEquals(1, s.getValue(turbo).calls.size)
        assertEquals(listOf(t0 to GroqUsage.MIN_BILLED_AUDIO_SECONDS), s.getValue(turbo).audio)
    }

    @Test
    fun aWatchTimeInTheFutureOrMissingIsCountedAsNow() {
        val s = state()
        GroqUsage.noteWatch(s, turbo, mapOf(turbo to 1), 10, at = 0L, now = t0)
        GroqUsage.noteWatch(s, turbo, mapOf(turbo to 1), 10, at = t0 + hour, now = t0)

        assertEquals(listOf(t0, t0), s.getValue(turbo).sent)
    }

    @Test
    fun sentAndWatchCountsAgeOutAndSurviveStorage() {
        val s = state()
        GroqUsage.noteSent(s, turbo, t0)
        GroqUsage.noteWatch(s, turbo, mapOf(turbo to 2), 10, at = t0, now = t0)

        val back = GroqUsage.decode(GroqUsage.encode(s))
        assertEquals(3, back.getValue(turbo).sent.size)
        assertEquals(1, back.getValue(turbo).open.size)
        assertEquals(2, back.getValue(turbo).watch.size)

        GroqUsage.prune(back, t0 + 24 * hour)
        assertEquals(0, back.getValue(turbo).sent.size)
        assertEquals(0, back.getValue(turbo).open.size)
        assertEquals(0, back.getValue(turbo).watch.size)
    }

    @Test
    fun stateSavedBeforeSendsWereCountedReadsItsSuccessesAsSent() {
        val old = """{"$turbo":{"calls":[$t0,${t0 + min}],"audio":[[$t0,30]]}}"""
        val s = GroqUsage.decode(old)

        assertEquals(2, s.getValue(turbo).sent.size)
        assertEquals(0, s.getValue(turbo).open.size)
    }
}
