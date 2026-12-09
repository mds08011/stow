package io.github.mds08011.stow.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearCompletedQueueTest {

    @Test
    fun `completed transcript queue round-trips, deduplicates, and removes cleanly`() {
        val first = WearProtocol.CompletedTranscript("w_1", "First note", 10, 1000L, GroqWhisperClient.MODEL_TURBO)
        val second = WearProtocol.CompletedTranscript("w_2", "Second note", 20, 2000L, GroqWhisperClient.MODEL_LARGE, -0.3, 0.1, 1.2)
        val queued = WearCompletedQueue.enqueue(listOf(first), second)
        assertEquals(listOf(first, second), WearCompletedQueue.parse(WearCompletedQueue.serialize(queued)))

        val updatedFirst = first.copy(rawText = "First updated")
        assertEquals(listOf(second, updatedFirst), WearCompletedQueue.enqueue(queued, updatedFirst))
        assertEquals(listOf(second), WearCompletedQueue.removeById(queued, "w_1"))
    }

    @Test
    fun `corrupt json and null fields yield safe empty list`() {
        assertEquals(emptyList<WearProtocol.CompletedTranscript>(), WearCompletedQueue.parse("{{{"))
        assertEquals(
            emptyList<WearProtocol.CompletedTranscript>(),
            WearCompletedQueue.parse("""[{"id":null,"rawText":null}]""")
        )
    }

    @Test
    fun `GroqWhisperClient parses verbose_json metrics and handles empty or malformed bodies`() {
        val body = """
            {
              "text": "Test dictation from watch.",
              "segments": [
                {"avg_logprob": -0.2, "no_speech_prob": 0.05, "compression_ratio": 1.1},
                {"avg_logprob": -0.4, "no_speech_prob": 0.15, "compression_ratio": 1.5}
              ]
            }
        """.trimIndent()
        val parsed = GroqWhisperClient.parseVerboseJson(body)!!
        assertEquals("Test dictation from watch.", parsed.text)
        assertEquals(-0.3, parsed.avgLogprob!!, 0.0001)
        assertEquals(0.15, parsed.maxNoSpeechProb!!, 0.0001)
        assertEquals(1.5, parsed.maxCompressionRatio!!, 0.0001)

        assertNull(GroqWhisperClient.parseVerboseJson("""{"text":null}"""))
        assertNull(GroqWhisperClient.parseVerboseJson("""{"text":"   "}"""))
        assertNull(GroqWhisperClient.parseVerboseJson("not json"))
    }
}
