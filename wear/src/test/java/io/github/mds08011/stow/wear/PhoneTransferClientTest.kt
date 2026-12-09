package io.github.mds08011.stow.wear

import org.junit.Assert.assertFalse
import org.junit.Test

class PhoneTransferClientTest {

    @Test
    fun `unknown note is not awaiting fresh ack and clearing is idempotent`() {
        assertFalse(PhoneTransferClient.isAwaitingFreshAck("unknown_note", nowElapsed = 1000L))
        PhoneTransferClient.markAcknowledged("unknown_note")
        PhoneTransferClient.clearAwaitingAck("unknown_note")
        assertFalse(PhoneTransferClient.isAwaitingFreshAck("unknown_note", nowElapsed = 1000L))
    }
}
