package io.github.mds08011.stow.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A blank recording used to stay in the watch's queue as a retryable failure. It blocked
 * every note behind it and was sent to Groq again on every flush. These cover the rule
 * that ends that, and the request count the watch now reports to Phone Stow.
 */
class NoSpeechAndRequestCountTest {

    private val turbo = GroqWhisperClient.MODEL_TURBO
    private val large = GroqWhisperClient.MODEL_LARGE

    // region What Groq's answer means

    @Test
    fun `a 200 with an empty transcript is no speech, not a failure to retry`() {
        assertEquals(GroqWhisperClient.ModelOutcome.NoSpeech, GroqWhisperClient.outcomeFor(200, """{"text":""}"""))
        assertEquals(GroqWhisperClient.ModelOutcome.NoSpeech, GroqWhisperClient.outcomeFor(200, """{"text":"   "}"""))
    }

    @Test
    fun `a 200 that does not parse is still a retryable failure and keeps the audio`() {
        for (body in listOf("", "not json", """{"text":null}""", """{"segments":[]}""")) {
            val outcome = GroqWhisperClient.outcomeFor(200, body) as GroqWhisperClient.ModelOutcome.Fail
            assertTrue(body, outcome.retryable)
            assertFalse(body, outcome.itemSpecific)
            assertFalse(body, GroqWhisperClient.isNoSpeech(body))
        }
    }

    @Test
    fun `a 200 with words is a transcript`() {
        val outcome = GroqWhisperClient.outcomeFor(200, """{"text":"Check the valve box."}""")
        assertEquals("Check the valve box.", (outcome as GroqWhisperClient.ModelOutcome.Ok).parsed.text)
    }

    @Test
    fun `a rejected key stops the run and is not blamed on the recording`() {
        for (status in listOf(401, 403)) {
            val outcome = GroqWhisperClient.outcomeFor(status, "{}") as GroqWhisperClient.ModelOutcome.Fail
            assertFalse(outcome.retryable)
            assertFalse("a bad key must never park a recording", outcome.itemSpecific)
        }
    }

    @Test
    fun `a recording too short to hold any audio is parked for the phone and never deleted here`() {
        val tooShort = """{"error":{"message":"Audio file is too short. Minimum audio length is 0.01 seconds.",""" +
            """"type":"invalid_request_error","code":"audio_too_short"}}"""

        assertTrue(GroqWhisperClient.isAudioTooShort(tooShort))
        val result = GroqWhisperClient.resultFor(GroqWhisperClient.outcomeFor(400, tooShort), turbo, mapOf(turbo to 1))
        // Not NoSpeech: the watch deletes a short recording with that result.
        val failure = result as GroqWhisperClient.Result.Failure
        assertEquals("No speech recorded", failure.message)
        assertFalse(failure.retryable)
        assertTrue(failure.itemSpecific)
        assertEquals(mapOf(turbo to 1), failure.requests)
    }

    @Test
    fun `only a 400 with that code counts as too short`() {
        val tooShort = """{"error":{"code":"audio_too_short"}}"""
        // The same words under another status are that status's answer.
        assertEquals(GroqWhisperClient.ModelOutcome.RateLimited, GroqWhisperClient.outcomeFor(429, tooShort))
        assertTrue(GroqWhisperClient.outcomeFor(500, tooShort) is GroqWhisperClient.ModelOutcome.Fail)
        for (body in listOf("{}", "", "not json", """{"error":{"code":"invalid_file"}}""", """{"error":"audio_too_short"}""")) {
            assertFalse(body, GroqWhisperClient.isAudioTooShort(body))
            val outcome = GroqWhisperClient.outcomeFor(400, body) as GroqWhisperClient.ModelOutcome.Fail
            assertTrue(body, outcome.itemSpecific)
        }
        assertFalse(GroqWhisperClient.isAudioTooShort(null))
    }

    @Test
    fun `a recording Groq turns down for good is the recording's own problem`() {
        for (status in listOf(400, 413, 422)) {
            val outcome = GroqWhisperClient.outcomeFor(status, "{}") as GroqWhisperClient.ModelOutcome.Fail
            assertFalse(outcome.retryable)
            assertTrue(outcome.itemSpecific)
        }
    }

    @Test
    fun `a timeout on Groq's side is tried again and never parks the recording`() {
        for (status in listOf(408, 409, 425)) {
            val outcome = GroqWhisperClient.outcomeFor(status, "{}") as GroqWhisperClient.ModelOutcome.Fail
            assertTrue(outcome.retryable)
            assertFalse(outcome.itemSpecific)
        }
    }

    @Test
    fun `a model that is gone stops the run and parks nothing`() {
        val outcome = GroqWhisperClient.outcomeFor(404, "{}") as GroqWhisperClient.ModelOutcome.Fail
        assertFalse(outcome.retryable)
        assertFalse(outcome.itemSpecific)
    }

    @Test
    fun `a rate limit and a server error can be tried again`() {
        assertEquals(GroqWhisperClient.ModelOutcome.RateLimited, GroqWhisperClient.outcomeFor(429, "{}"))
        val outcome = GroqWhisperClient.outcomeFor(503, "") as GroqWhisperClient.ModelOutcome.Fail
        assertTrue(outcome.retryable)
        assertFalse(outcome.itemSpecific)
    }

    @Test
    fun `every result carries the requests it cost`() {
        val spent = mapOf(turbo to 2, large to 1)

        val noSpeech = GroqWhisperClient.resultFor(GroqWhisperClient.ModelOutcome.NoSpeech, large, spent)
        assertEquals(GroqWhisperClient.Result.NoSpeech(large, spent), noSpeech)

        val limited = GroqWhisperClient.resultFor(GroqWhisperClient.ModelOutcome.RateLimited, large, spent)
        assertEquals(spent, limited.requests)
        assertTrue((limited as GroqWhisperClient.Result.Failure).retryable)

        val tooLarge = GroqWhisperClient.resultFor(GroqWhisperClient.outcomeFor(413, ""), turbo, mapOf(turbo to 1))
        assertTrue((tooLarge as GroqWhisperClient.Result.Failure).itemSpecific)
        assertEquals(mapOf(turbo to 1), tooLarge.requests)
    }

    // endregion

    // region The count the watch reports

    @Test
    fun `request counts round-trip in a synced transcript`() {
        val original = WearProtocol.CompletedTranscript(
            noteId = "w_7",
            rawText = "Inspect the lid",
            durationSeconds = 9,
            timestampMillis = 1_700_000_000_000L,
            model = large,
            groqRequests = mapOf(turbo to 3, large to 1)
        )

        val decoded = WearProtocol.decodeTranscript(WearProtocol.encodeTranscript(original))

        assertEquals(original, decoded)
    }

    @Test
    fun `a transcript from a watch that reports no count decodes with none`() {
        val old = """{"id":"w_7","rawText":"Inspect the lid","duration":9,"timestamp":17,"model":"$turbo"}"""
        val decoded = WearProtocol.decodeTranscript(old.toByteArray())!!

        assertTrue(decoded.groqRequests.isEmpty())
    }

    @Test
    fun `request counts survive the watch's own queue`() {
        val item = WearProtocol.CompletedTranscript("w_1", "First", 10, 1000L, turbo, groqRequests = mapOf(turbo to 2))
        val plain = WearProtocol.CompletedTranscript("w_2", "Second", 10, 2000L, turbo)

        val back = WearCompletedQueue.parse(WearCompletedQueue.serialize(listOf(item, plain)))

        assertEquals(listOf(item, plain), back)
    }

    @Test
    fun `counts add up model by model and drop zeros and junk`() {
        val sum = WearProtocol.addRequests(mapOf(turbo to 1), mapOf(turbo to 2, large to 1, "x" to 0))
        assertEquals(mapOf(turbo to 3, large to 1), sum)

        assertEquals(mapOf(turbo to 3), WearProtocol.requestsFromJson("""{"$turbo":3,"":4,"$large":0,"bad":"x"}"""))
        assertTrue(WearProtocol.requestsFromJson("not json").isEmpty())
        assertTrue(WearProtocol.requestsFromJson(null as String?).isEmpty())
        assertEquals(sum, WearProtocol.requestsFromJson(WearProtocol.requestsToJson(sum).toString()))
    }

    // endregion

    // region Recordings Groq turned down for good

    @Test
    fun `a parked recording stays queued and stays parked through storage`() {
        val items = listOf(
            WearPendingQueue.Item("n1", "/audio/1.m4a", 12, 1000L),
            WearPendingQueue.Item("n2", "/audio/2.m4a", 34, 2000L)
        )

        val marked = WearPendingQueue.markDirectRejected(items, "n1")
        val back = WearPendingQueue.parse(WearPendingQueue.serialize(marked))

        assertEquals(2, back.size)
        assertTrue(back[0].directRejected)
        assertFalse(back[1].directRejected)
    }

    @Test
    fun `a queue saved before parking existed reads as not parked`() {
        val old = """[{"noteId":"n1","path":"/audio/1.m4a","duration":12,"recordedAt":1000,"target":"note"}]"""
        assertFalse(WearPendingQueue.parse(old).single().directRejected)
    }

    // endregion
}
