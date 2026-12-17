package io.github.mds08011.stow.wear

import io.github.mds08011.stow.wearcommon.WearPendingQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTransferClientTest {

    @Test
    fun `unknown note is not awaiting fresh ack and clearing is idempotent`() {
        assertFalse(PhoneTransferClient.isAwaitingFreshAck("unknown_note", nowElapsed = 1000L))
        PhoneTransferClient.markAcknowledged("unknown_note")
        PhoneTransferClient.clearAwaitingAck("unknown_note")
        assertFalse(PhoneTransferClient.isAwaitingFreshAck("unknown_note", nowElapsed = 1000L))
    }

    @Test
    fun `a recording Groq turned down for good is not sent to Groq again`() {
        val fine = WearPendingQueue.Item("n1", "/audio/1.m4a", 12, 1000L)
        val parked = WearPendingQueue.Item("n2", "/audio/2.m4a", 34, 2000L, directRejected = true)

        assertEquals(listOf(fine), PhoneTransferClient.directCandidates(listOf(fine, parked)))
        assertEquals(emptyList<WearPendingQueue.Item>(), PhoneTransferClient.directCandidates(listOf(parked)))
    }

    @Test
    fun `only a few seconds of nothing is deleted on the watch`() {
        assertTrue(PhoneTransferClient.dropOnNoSpeech(0))
        assertTrue(PhoneTransferClient.dropOnNoSpeech(PhoneTransferClient.NO_SPEECH_DROP_MAX_SECONDS))
        // Longer than that could be speech too quiet to transcribe. It is kept for the phone.
        assertFalse(PhoneTransferClient.dropOnNoSpeech(PhoneTransferClient.NO_SPEECH_DROP_MAX_SECONDS + 1))
        assertFalse(PhoneTransferClient.dropOnNoSpeech(180))
    }

    @Test
    fun `a run with blank recordings among real notes still says so`() {
        assertEquals("", PhoneTransferClient.noSpeechSuffix(0))
        assertEquals(" · 1 had no speech", PhoneTransferClient.noSpeechSuffix(1))
        assertEquals(" · 3 had no speech", PhoneTransferClient.noSpeechSuffix(3))
    }
}
