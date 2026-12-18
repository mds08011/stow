package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A recording Groq refuses for what it is, such as a damaged file, used to end the run:
 * every tap of Retry sent it first, got the same refusal and stopped, so nothing behind
 * it was ever sent. These cover which refusals count as the recording's own, and what
 * the end of the run says about a recording that stepped aside.
 */
class RefusedRecordingTest {

    @Test
    fun `a refusal of the file itself lets the run carry on`() {
        for (status in listOf(400, 402, 413, 415, 422, 499)) {
            assertTrue("$status", RecordingService.refusalIsTheRecordings(status))
        }
    }

    @Test
    fun `a rejected key, a missing model, a limit or a passing fault stops the run`() {
        // The recordings behind would only meet the same answer.
        for (status in listOf(401, 403, 404, 408, 409, 425, 429)) {
            assertFalse("$status", RecordingService.refusalIsTheRecordings(status))
        }
    }

    @Test
    fun `a retired or unknown model is not the recording's fault, whatever the status`() {
        // Groq's answer for a retired model, as seen when the Llama chat models went.
        val retired = """{"error":{"message":"The model `x` has been decommissioned and is no longer supported.",""" +
            """"type":"invalid_request_error","code":"model_decommissioned"}}"""
        assertFalse(RecordingService.refusalIsTheRecordings(400, retired))
        assertFalse(RecordingService.refusalIsTheRecordings(400, """{"error":{"code":"model_not_found"}}"""))

        // Any other body leaves a 400 as the file's own problem.
        for (body in listOf(
            null,
            "",
            "not json",
            "{}",
            """{"error":{"message":"could not process file","type":"invalid_request_error"}}""",
            """{"error":{"message":"the model could not read it","code":"invalid_file"}}""",
            """{"error":{"code":null}}""",
            """{"error":"model_decommissioned"}"""
        )) {
            assertTrue("$body", RecordingService.refusalIsTheRecordings(400, body))
        }
        // The body never turns a key or limit answer into the recording's fault.
        assertFalse(RecordingService.refusalIsTheRecordings(401, "{}"))
        assertFalse(RecordingService.refusalIsTheRecordings(429, "{}"))
    }

    @Test
    fun `a server error or a success is never the recording's fault`() {
        for (status in listOf(200, 204, 301, 399, 500, 502, 503, 504)) {
            assertFalse("$status", RecordingService.refusalIsTheRecordings(status))
        }
    }

    @Test
    fun `a refused recording goes to the back and the ones behind keep their order`() {
        val bad = UploadQueue.Item("/audio/bad.m4a", 12, 1L)
        val short = UploadQueue.Item("/audio/short.m4a", 30, 2L)
        val long = UploadQueue.Item("/audio/long.m4a", 2_400, 3L)

        // Refused: it stays in the queue, behind the others.
        val afterRefusal = UploadQueue.addOrMoveToBack(listOf(bad, short, long), bad.copy(addedAtMillis = 9L))
        assertEquals(listOf(short.path, long.path, bad.path), afterRefusal.map { it.path })

        // The next one lands and leaves. The refused one is still there to share or retry.
        val afterNote = UploadQueue.remove(afterRefusal, short.path)
        assertEquals(listOf(long.path, bad.path), afterNote.map { it.path })
    }

    @Test
    fun `the end of the run says how many stepped aside`() {
        assertEquals("", RecordingService.setAsideNote(0, others = false))
        assertEquals("", RecordingService.setAsideNote(0, others = true))
        assertEquals("", RecordingService.setAsideNote(-1, others = true))
        assertEquals(
            "Groq refused 1 recording. It stays under Retry.\n",
            RecordingService.setAsideNote(1, others = false)
        )
        assertEquals(
            "Groq refused 3 recordings. They stay under Retry.\n",
            RecordingService.setAsideNote(3, others = false)
        )
        assertEquals(
            "Groq also refused 1 other recording. It stays under Retry.\n",
            RecordingService.setAsideNote(1, others = true)
        )
        assertEquals(
            "Groq also refused 2 other recordings. They stay under Retry.\n",
            RecordingService.setAsideNote(2, others = true)
        )
    }
}
