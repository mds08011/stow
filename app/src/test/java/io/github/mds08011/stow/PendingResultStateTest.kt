package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit checks for pending-result handoff and explicit transcript selection restoration
 * used to prevent Android's post-onStart onRestoreInstanceState from reverting the front screen.
 */
class PendingResultStateTest {

    @Test
    fun `clampSelection defaults to end of text when selection was unset`() {
        assertEquals(12 to 12, MainActivity.clampSelection(12, -1, -1))
        assertEquals(0 to 0, MainActivity.clampSelection(0, -1, -1))
    }

    @Test
    fun `clampSelection preserves valid cursor and range selections`() {
        assertEquals(4 to 4, MainActivity.clampSelection(12, 4, 4))
        assertEquals(2 to 9, MainActivity.clampSelection(12, 2, 9))
        assertEquals(9 to 2, MainActivity.clampSelection(12, 9, 2))
    }

    @Test
    fun `clampSelection clamps out-of-range offsets safely`() {
        assertEquals(5 to 5, MainActivity.clampSelection(5, 20, 40))
        assertEquals(0 to 0, MainActivity.clampSelection(-3, 2, 4))
    }

    @Test
    fun `pendingResultToastMessage drops copied suffix when already copied`() {
        assertEquals("Transcription ready", MainActivity.pendingResultToastMessage(alreadyCopied = true))
        assertEquals("Transcription ready — copied", MainActivity.pendingResultToastMessage(alreadyCopied = false))
    }

    @Test
    fun `QuickCopyActivity marks pending result copied only when ids match`() {
        assertTrue(QuickCopyActivity.shouldMarkPendingResultCopied("entry-2", "entry-2"))
        assertFalse(QuickCopyActivity.shouldMarkPendingResultCopied("entry-3", "entry-2"))
        assertFalse(QuickCopyActivity.shouldMarkPendingResultCopied(null, "entry-2"))
        assertFalse(QuickCopyActivity.shouldMarkPendingResultCopied("", ""))
    }

    @Test
    fun `shouldAutoPolishPendingResult skips watch notes and notification-copied notes`() {
        assertTrue(
            MainActivity.shouldAutoPolishPendingResult(
                rawOnly = false,
                alreadyCopied = false,
                autoPolishEnabled = true,
                hasPolishedText = false,
                hasRawText = true
            )
        )
        assertFalse(
            MainActivity.shouldAutoPolishPendingResult(
                rawOnly = false,
                alreadyCopied = true,
                autoPolishEnabled = true,
                hasPolishedText = false,
                hasRawText = true
            )
        )
        assertFalse(
            MainActivity.shouldAutoPolishPendingResult(
                rawOnly = true,
                alreadyCopied = false,
                autoPolishEnabled = true,
                hasPolishedText = false,
                hasRawText = true
            )
        )
        assertFalse(
            MainActivity.shouldAutoPolishPendingResult(
                rawOnly = false,
                alreadyCopied = false,
                autoPolishEnabled = true,
                hasPolishedText = true,
                hasRawText = true
            )
        )
    }
}
