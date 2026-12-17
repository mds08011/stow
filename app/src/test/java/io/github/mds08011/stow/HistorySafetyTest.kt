package io.github.mds08011.stow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The ways History could lose everything at once, and the backup that moves it between
 * installs. Until 2.9.0 a history file that failed to read once loaded as an empty list,
 * and the next note was written over it.
 */
class HistorySafetyTest {

    private fun entry(id: String, at: Long = 1_700_000_000_000L, text: String = "note $id", noteId: String? = null) =
        TranscriptionHistory.Entry(
            id = id,
            timestampMillis = at,
            durationSeconds = 5,
            rawText = text,
            polishedText = null,
            sourceNoteId = noteId
        )

    private fun json(vararg entries: TranscriptionHistory.Entry) =
        TranscriptionHistory.serializeEntries(entries.toList())

    private fun withDir(block: (dir: File, history: File) -> Unit) {
        val dir = kotlin.io.path.createTempDirectory("stow-history-safety").toFile()
        try {
            block(dir, File(dir, "stow_history.json"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun setAside(dir: File): List<File> =
        dir.listFiles { f -> f.name.startsWith("stow_history.unreadable-") }.orEmpty().toList()

    // region Loading

    @Test
    fun `a clean file loads and nothing is set aside`() = withDir { dir, history ->
        history.writeText(json(entry("a"), entry("b")))

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("a", "b"), load.entries.map { it.id })
        assertTrue(load.safeToOverwrite)
        assertTrue(load.fileExisted)
        assertNull(load.notice)
        assertTrue(setAside(dir).isEmpty())
    }

    @Test
    fun `no file at all is an empty history that may be written`() = withDir { _, history ->
        val load = TranscriptionHistory.loadFromDisk(history)

        assertTrue(load.entries.isEmpty())
        assertTrue(load.safeToOverwrite)
        assertFalse(load.fileExisted)
    }

    @Test
    fun `one entry that will not parse is left out and the rest are kept`() = withDir { dir, history ->
        val array = JSONArray(json(entry("a"), entry("b"), entry("c")))
        array.getJSONObject(1).remove("rawText")
        val original = array.toString(2)
        history.writeText(original)

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("a", "c"), load.entries.map { it.id })
        assertTrue(load.safeToOverwrite)
        // The file as it was, bad entry included, is kept beside it.
        assertEquals(original, setAside(dir).single().readText())
        assertTrue(load.notice!!, load.notice!!.contains("1 note could not be read"))
        assertTrue(load.notice!!.contains(setAside(dir).single().name))
        // The readable entries are to be written back at once, so the next start does
        // not find the same bad entry and set the same file aside again.
        assertTrue(load.needsRewrite)

        TranscriptionHistory.writeAtomically(history, TranscriptionHistory.serializeEntries(load.entries))
        val next = TranscriptionHistory.loadFromDisk(history)
        assertNull(next.notice)
        assertFalse(next.needsRewrite)
        assertEquals(1, setAside(dir).size)
    }

    @Test
    fun `a file that can be neither read nor set aside is never marked safe to write over`() = withDir { dir, history ->
        history.writeText("not json at all")
        // Nothing can be renamed or created in a folder that cannot be written.
        org.junit.Assume.assumeTrue(dir.setWritable(false))
        org.junit.Assume.assumeFalse("running as a user the permission does not bind", dir.canWrite())
        try {
            val load = TranscriptionHistory.loadFromDisk(history)

            assertFalse(load.safeToOverwrite)
            assertFalse(load.needsRewrite)
            assertTrue(load.fileExisted)
            assertEquals("not json at all", history.readText())
            assertTrue(load.notice!!, load.notice!!.contains("not being saved to History yet"))
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun `a file that is not json is set aside whole and never read as empty`() = withDir { dir, history ->
        history.writeText("[{\"id\":\"a\",\"timestampMillis\":17000")

        val load = TranscriptionHistory.loadFromDisk(history)

        assertTrue(load.entries.isEmpty())
        assertTrue(load.fileExisted)
        assertTrue(load.safeToOverwrite)
        assertFalse("the unreadable file must be moved out of the way", history.exists())
        assertEquals("[{\"id\":\"a\",\"timestampMillis\":17000", setAside(dir).single().readText())
        assertTrue(load.notice!!.contains("starts empty"))
    }

    @Test
    fun `a file that is not json falls back to the previous copy`() = withDir { dir, history ->
        TranscriptionHistory.backupFile(history).writeText(json(entry("a"), entry("b")))
        history.writeText("not json at all")

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("a", "b"), load.entries.map { it.id })
        assertTrue(load.safeToOverwrite)
        assertEquals("not json at all", setAside(dir).single().readText())
        assertTrue(load.notice!!.contains("last good copy"))
    }

    @Test
    fun `a blank file is treated as cut short, not as an empty history`() = withDir { dir, history ->
        TranscriptionHistory.backupFile(history).writeText(json(entry("a")))
        history.writeText("")

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("a"), load.entries.map { it.id })
        assertEquals(1, setAside(dir).size)
    }

    @Test
    fun `a kill between the two renames of a write loses nothing`() = withDir { _, history ->
        // The old file is already the backup and the new one still has its temp name.
        TranscriptionHistory.backupFile(history).writeText(json(entry("old")))
        File(history.parentFile, "stow_history.json.tmp").writeText(json(entry("new"), entry("old")))

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("new", "old"), load.entries.map { it.id })
        assertTrue(load.fileExisted)
        assertNull(load.notice)
    }

    @Test
    fun `a missing file with only a backup loads the backup`() = withDir { _, history ->
        TranscriptionHistory.backupFile(history).writeText(json(entry("old")))

        val load = TranscriptionHistory.loadFromDisk(history)

        assertEquals(listOf("old"), load.entries.map { it.id })
        assertTrue(load.fileExisted)
    }

    @Test
    fun `only the newest three set-aside files are kept`() = withDir { dir, history ->
        repeat(5) { i ->
            history.writeText("broken $i")
            TranscriptionHistory.loadFromDisk(history, now = 1_700_000_000_000L + i * 60_000L)
        }

        assertEquals(3, setAside(dir).size)
        // The last one set aside is always among them.
        assertTrue(setAside(dir).any { it.readText() == "broken 4" })
    }

    @Test
    fun `tolerant parse counts what it skips and strict parse still throws`() {
        val array = JSONArray(json(entry("a"), entry("b")))
        array.getJSONObject(0).remove("id")
        array.put("not an object")

        val parsed = TranscriptionHistory.parseJsonTolerant(array.toString())

        assertEquals(listOf("b"), parsed.entries.map { it.id })
        assertEquals(2, parsed.skipped)
        try {
            TranscriptionHistory.parseJson(array.toString())
            fail("strict parse should throw on a bad entry")
        } catch (expected: Exception) {
        }
    }

    // endregion

    // region Writing

    @Test
    fun `each write keeps the file it replaced as the one previous copy`() = withDir { _, history ->
        val backup = TranscriptionHistory.backupFile(history)

        TranscriptionHistory.writeAtomically(history, json(entry("a")))
        assertFalse(backup.exists())

        TranscriptionHistory.writeAtomically(history, json(entry("b"), entry("a")))
        assertEquals(json(entry("a")), backup.readText())

        TranscriptionHistory.writeAtomically(history, json(entry("c"), entry("b"), entry("a")))
        assertEquals(json(entry("b"), entry("a")), backup.readText())
        assertEquals(json(entry("c"), entry("b"), entry("a")), history.readText())
    }

    @Test
    fun `a blank file never replaces a good previous copy`() = withDir { _, history ->
        val backup = TranscriptionHistory.backupFile(history)
        backup.writeText(json(entry("a")))
        history.writeText("")

        TranscriptionHistory.writeAtomically(history, json(entry("b")))

        assertEquals(json(entry("a")), backup.readText())
        assertEquals(json(entry("b")), history.readText())
    }

    // endregion

    // region Merge, backup and import

    @Test
    fun `merge adds what is new, newest first, and changes nothing already here`() {
        val here = listOf(entry("b", at = 200, text = "mine"), entry("a", at = 100))
        val incoming = listOf(entry("c", at = 150), entry("b", at = 200, text = "theirs"), entry("d", at = 300))

        val merged = TranscriptionHistory.mergeEntries(here, incoming)

        assertEquals(listOf("d", "b", "c", "a"), merged.entries.map { it.id })
        assertEquals("mine", merged.entries.first { it.id == "b" }.rawText)
        assertEquals(2, merged.added)
        assertEquals(1, merged.alreadyHere)
    }

    @Test
    fun `merge treats the same watch note as already here even under another id`() {
        val here = listOf(entry("phone-id", noteId = "w_42"))
        val incoming = listOf(entry("other-id", noteId = "w_42"), entry("other-id-2", noteId = "w_43"))

        val merged = TranscriptionHistory.mergeEntries(here, incoming)

        assertEquals(1, merged.added)
        assertEquals(1, merged.alreadyHere)
        assertEquals(setOf("phone-id", "other-id-2"), merged.entries.map { it.id }.toSet())
    }

    @Test
    fun `importing the same backup twice adds nothing the second time`() {
        val backup = listOf(entry("a", at = 100), entry("b", at = 200))
        val once = TranscriptionHistory.mergeEntries(emptyList(), backup)
        val twice = TranscriptionHistory.mergeEntries(once.entries, backup)

        assertEquals(2, once.added)
        assertEquals(0, twice.added)
        assertEquals(2, twice.alreadyHere)
        assertEquals(once.entries, twice.entries)
    }

    @Test
    fun `a backup round-trips notes, jargon and custom presets`() {
        val entries = listOf(
            entry("a", at = 200, noteId = "w_1").copy(polishedText = "Polished", model = "whisper-large-v3"),
            entry("b", at = 100)
        )
        val presets = JSONArray().put(JSONObject().put("id", "p1").put("name", "Mine").put("prompt", "Do it"))

        val text = TranscriptionHistory.buildBackup(entries, "2.9.0", "rebar, RFI", presets, now = 5L)
        val parsed = TranscriptionHistory.parseBackup(text)

        assertEquals(entries, parsed.entries)
        assertEquals(0, parsed.unreadable)
        assertEquals("rebar, RFI", parsed.jargon)
        assertEquals("Mine", parsed.customPresets!!.getJSONObject(0).getString("name"))
    }

    @Test
    fun `a backup holds notes, jargon and presets and no other field`() {
        val presets = JSONArray().put(JSONObject().put("id", "p1").put("name", "Mine").put("prompt", "Do it"))
        val text = TranscriptionHistory.buildBackup(
            listOf(entry("a", noteId = "w_1").copy(model = "whisper-large-v3", audioPath = "/x/a.m4a")),
            "2.9.0", "rebar", presets, now = 5L
        )
        val root = JSONObject(text)

        // A key, a token or a server address would have to arrive as a field. The set of
        // fields is closed, here and inside each note.
        assertEquals(
            setOf("format", "version", "exportedAtMillis", "app", "entries", "jargon", "customPresets"),
            root.keys().asSequence().toSet()
        )
        assertEquals(
            setOf("id", "timestampMillis", "durationSeconds", "rawText", "polishedText", "audioPath", "model", "sourceNoteId"),
            root.getJSONArray("entries").getJSONObject(0).keys().asSequence().toSet()
        )
        assertEquals(
            setOf("id", "name", "prompt"),
            root.getJSONArray("customPresets").getJSONObject(0).keys().asSequence().toSet()
        )
    }

    @Test
    fun `a bare history file imports like a backup`() {
        val parsed = TranscriptionHistory.parseBackup(json(entry("a"), entry("b")))

        assertEquals(listOf("a", "b"), parsed.entries.map { it.id })
        assertNull(parsed.jargon)
        assertNull(parsed.customPresets)
    }

    @Test
    fun `a backup with one bad entry imports the rest and says how many were left out`() {
        val root = JSONObject(TranscriptionHistory.buildBackup(listOf(entry("a"), entry("b")), "2.9.0", null, null, 5L))
        root.getJSONArray("entries").getJSONObject(0).remove("timestampMillis")

        val parsed = TranscriptionHistory.parseBackup(root.toString())

        assertEquals(listOf("b"), parsed.entries.map { it.id })
        assertEquals(1, parsed.unreadable)
    }

    @Test
    fun `other files are refused in plain words`() {
        for (text in listOf("hello", "{}", "{\"format\":\"something-else\",\"entries\":[]}", "[1, 2")) {
            try {
                TranscriptionHistory.parseBackup(text)
                fail("should refuse: $text")
            } catch (e: IllegalArgumentException) {
                assertEquals("This file is not a Stow backup.", e.message)
            }
        }
    }

    @Test
    fun `a backup from a newer Stow is refused, not half read`() {
        val root = JSONObject(TranscriptionHistory.buildBackup(listOf(entry("a")), "9.0", null, null, 5L))
        root.put("version", 99)
        try {
            TranscriptionHistory.parseBackup(root.toString())
            fail("should refuse a newer format")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
            assertTrue(e.message!!.contains("newer Stow"))
        }
    }

    // endregion
}
