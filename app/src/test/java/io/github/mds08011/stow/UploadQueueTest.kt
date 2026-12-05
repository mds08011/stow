package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** More than one recording can wait for signal, and none of them loses its place. */
class UploadQueueTest {

    private val first = UploadQueue.Item("/audio/audio_1.m4a", 60, 1_000)
    private val second = UploadQueue.Item("/audio/audio_2.m4a", 90, 2_000)

    @Test
    fun `a second failure keeps the first`() {
        val queue = UploadQueue.addOrMoveToBack(UploadQueue.addOrMoveToBack(emptyList(), first), second)

        assertEquals(listOf(first, second), queue)
    }

    @Test
    fun `a recording that fails again moves to the back and is not duplicated`() {
        val queue = UploadQueue.addOrMoveToBack(listOf(first, second), first)

        assertEquals(listOf(second, first), queue)
    }

    @Test
    fun `a transcribed recording leaves and the rest stay in order`() {
        assertEquals(listOf(second), UploadQueue.remove(listOf(first, second), first.path))
    }

    @Test
    fun `the list survives being written and read back`() {
        val queue = listOf(first, second)

        assertEquals(queue, UploadQueue.parse(UploadQueue.serialize(queue)))
    }

    @Test
    fun `missing or damaged storage reads as an empty list`() {
        assertTrue(UploadQueue.parse(null).isEmpty())
        assertTrue(UploadQueue.parse("").isEmpty())
        assertTrue(UploadQueue.parse("{ not a list").isEmpty())
        assertTrue(UploadQueue.parse("""[{"duration":5}]""").isEmpty())
    }

    @Test
    fun `a retry left by an older version goes to the front`() {
        val queue = UploadQueue.withLegacy(listOf(second), first.path, first.durationSeconds)

        assertEquals(listOf(first.path, second.path), queue.map { it.path })
        assertEquals(60, queue.first().durationSeconds)
    }

    @Test
    fun `the old retry is not added twice or when there is none`() {
        assertEquals(listOf(first), UploadQueue.withLegacy(listOf(first), first.path, 60))
        assertEquals(listOf(second), UploadQueue.withLegacy(listOf(second), null, 0))
        assertEquals(listOf(second), UploadQueue.withLegacy(listOf(second), "", 0))
    }

    // ---- sending without a tap, 2.8.9 ----

    private val now = 10_000_000L

    private fun auto(
        waiting: Int = 1,
        retryable: Boolean = true,
        busy: Boolean = false,
        retryAt: Long = 0L,
        lastAutoAt: Long = 0L,
        online: Boolean = true,
        hasKey: Boolean = true,
        failures: Int = 0
    ) = UploadQueue.shouldAutoSend(waiting, retryable, busy, retryAt, lastAutoAt, online, hasKey, now, failures)

    @Test
    fun `signal back with a note waiting sends it`() {
        assertTrue(auto())
    }

    @Test
    fun `nothing waiting sends nothing`() {
        assertFalse(auto(waiting = 0))
    }

    @Test
    fun `a rejected key or a file too large is left for a tap`() {
        assertFalse(auto(retryable = false))
    }

    @Test
    fun `never while recording, uploading or polishing`() {
        assertFalse(auto(busy = true))
    }

    @Test
    fun `not before Groq's wait has passed`() {
        assertFalse(auto(retryAt = now + 1))
        assertTrue(auto(retryAt = now))
    }

    @Test
    fun `a flapping connection gets one send a minute`() {
        assertFalse(auto(lastAutoAt = now - UploadQueue.AUTO_SEND_GAP_MILLIS + 1))
        assertTrue(auto(lastAutoAt = now - UploadQueue.AUTO_SEND_GAP_MILLIS))
    }

    @Test
    fun `three failed automatic sends in a row leave it to a tap`() {
        assertTrue(auto(failures = UploadQueue.AUTO_SEND_MAX_FAILURES - 1))
        assertFalse(auto(failures = UploadQueue.AUTO_SEND_MAX_FAILURES))
    }

    @Test
    fun `offline or without a key it waits`() {
        assertFalse(auto(online = false))
        assertFalse(auto(hasKey = false))
    }
}
