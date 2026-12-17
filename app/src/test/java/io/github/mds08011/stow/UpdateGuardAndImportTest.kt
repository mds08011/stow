package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A release carries three APKs. The watch app has the phone app's id and signing key, so
 * Android would install it over the phone app. These cover the check before an install,
 * and the words the Import dialog shows.
 */
class UpdateGuardAndImportTest {

    private val own = "io.github.mds08011.stow"
    private val watch = "android.hardware.type.watch"

    @Test
    fun `the phone apk may be installed`() {
        assertNull(MainActivity.apkRefusal(own, listOf("android.hardware.microphone"), own))
        assertNull(MainActivity.apkRefusal(own, emptyList(), own))
    }

    @Test
    fun `the watch app is refused even though it has this app's id`() {
        val refusal = MainActivity.apkRefusal(own, listOf("android.hardware.microphone", watch), own)
        assertTrue(refusal!!, refusal.contains("watch app"))
        assertTrue(refusal.contains("Nothing was installed"))
    }

    @Test
    fun `the watch face is refused`() {
        assertTrue(MainActivity.apkRefusal("$own.watchface", listOf(watch), own)!!.contains("watch app"))
    }

    @Test
    fun `another app is refused by name`() {
        val refusal = MainActivity.apkRefusal("com.example.other", emptyList(), own)
        assertTrue(refusal!!, refusal.contains("com.example.other"))
    }

    @Test
    fun `an apk whose package could not be read is left to Android`() {
        assertNull(MainActivity.apkRefusal(null, emptyList(), own))
    }

    private fun result(added: Int, here: Int = 0, unreadable: Int = 0) =
        TranscriptionHistory.ImportResult(added, here, unreadable, jargon = null, customPresets = null)

    @Test
    fun `import summary counts what was added and what was already here`() {
        val text = MainActivity.importSummary(result(212, here = 3), tookJargon = false, presetsAdded = 0, saved = true)
        assertTrue(text, text.startsWith("Added 212 notes.\n3 were already here."))
        assertTrue(text.endsWith("A backup holds no API key. Enter the key in Settings."))
    }

    @Test
    fun `import summary uses the singular`() {
        val text = MainActivity.importSummary(result(1, here = 1, unreadable = 1), true, 1, saved = true)
        assertEquals(
            "Added 1 note.\n1 was already here.\n1 entry in the file could not be read and was left out.\n" +
                "Jargon Dictionary taken from the file.\n1 custom preset added.\n" +
                "A backup holds no API key. Enter the key in Settings.",
            text
        )
    }

    @Test
    fun `import summary says when nothing was new`() {
        val text = MainActivity.importSummary(result(0, here = 40), false, 0, saved = true)
        assertTrue(text, text.startsWith("No new notes. Everything in the file is already in History."))
        assertFalse(text.contains("were already here"))
    }

    @Test
    fun `import summary says when the notes did not reach storage`() {
        val text = MainActivity.importSummary(result(5), false, 0, saved = false)
        assertTrue(text, text.contains("could not be written to storage"))
    }
}
