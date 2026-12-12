package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the parts of [TranscriptionHistory] that can silently lose user data: JSON
 * serialisation, the legacy plain-text migration, and search matching.
 */
class TranscriptionHistoryTest {

    private fun entry(
        id: String = "id-1",
        timestampMillis: Long = 1_700_000_000_000L,
        durationSeconds: Int? = 42,
        rawText: String = "raw text",
        polishedText: String? = "polished text",
        routeLabel: String? = null,
        routeSampleRate: Int? = null,
        avgLogprob: Double? = null,
        maxNoSpeechProb: Double? = null,
        maxCompressionRatio: Double? = null,
        audioPath: String? = null,
        model: String? = null
    ) = TranscriptionHistory.Entry(
        id, timestampMillis, durationSeconds, rawText, polishedText, routeLabel, routeSampleRate,
        avgLogprob, maxNoSpeechProb, maxCompressionRatio, audioPath, model
    )

    // region JSON round-trip

    @Test
    fun `round trip preserves all fields`() {
        val original = listOf(
            entry(id = "a", rawText = "first raw", polishedText = "first polished"),
            entry(id = "b", timestampMillis = 1L, durationSeconds = 7, rawText = "second", polishedText = null)
        )

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(original, restored)
    }

    @Test
    fun `sourceNoteId round-trips and deduplicates dual-transport replays`() {
        val btEntry = entry(id = "bt-1", rawText = "Inspect vault lid", routeLabel = "Watch mic")
            .copy(sourceNoteId = "w_shared_42")
        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(listOf(btEntry)))
        assertEquals("w_shared_42", restored.single().sourceNoteId)

        val lteReplay = entry(id = "lte-2", rawText = "Inspect vault lid", routeLabel = "Watch mic (LTE/Wi-Fi)")
            .copy(sourceNoteId = "w_shared_42")
        val res = TranscriptionHistory.addOrReuseEntry(restored, lteReplay)
        assertFalse(res.inserted)
        assertEquals(1, res.entries.size)
        assertEquals("bt-1", res.entry.id)

        val distinct = entry(id = "phone-3", rawText = "Separate phone note")
        val res2 = TranscriptionHistory.addOrReuseEntry(res.entries, distinct)
        assertTrue(res2.inserted)
        assertEquals(2, res2.entries.size)
    }

    @Test
    fun `round trip preserves null duration and null polished text`() {
        val original = listOf(entry(durationSeconds = null, polishedText = null))

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(1, restored.size)
        assertNull(restored[0].durationSeconds)
        assertNull(restored[0].polishedText)
        assertEquals("raw text", restored[0].rawText)
    }

    @Test
    fun `round trip preserves multi-line text`() {
        val multiline = "line one\nline two\n\nline four"
        val restored = TranscriptionHistory.parseJson(
            TranscriptionHistory.serializeEntries(listOf(entry(rawText = multiline, polishedText = null)))
        )

        assertEquals(multiline, restored[0].rawText)
    }

    @Test
    fun `blank polished text is normalised to null`() {
        val restored = TranscriptionHistory.parseJson(
            """[{"id":"a","timestampMillis":1,"durationSeconds":null,"rawText":"x","polishedText":"   "}]"""
        )

        assertNull(restored[0].polishedText)
    }

    @Test
    fun `empty and blank json parse to empty list`() {
        assertTrue(TranscriptionHistory.parseJson("").isEmpty())
        assertTrue(TranscriptionHistory.parseJson("   ").isEmpty())
        assertTrue(TranscriptionHistory.parseJson("[]").isEmpty())
    }

    @Test
    fun `round trip preserves the recorded audio route`() {
        val original = listOf(
            entry(id = "a", routeLabel = "Phone mic", routeSampleRate = 16000),
            entry(id = "b", routeLabel = "Bluetooth (SCO) · Pixel Buds", routeSampleRate = 8000)
        )

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(original, restored)
    }

    @Test
    fun `entries written before route capture parse with null route`() {
        // Exactly the shape older installs already have on disk.
        val legacyJson = """
            [{"id":"a","timestampMillis":1,"durationSeconds":30,
              "rawText":"old note","polishedText":null}]
        """.trimIndent()

        val restored = TranscriptionHistory.parseJson(legacyJson)

        assertEquals(1, restored.size)
        assertNull(restored[0].routeLabel)
        assertNull(restored[0].routeSampleRate)
        assertNull(restored[0].formattedRoute())
        assertEquals("old note", restored[0].rawText)
    }

    @Test
    fun `blank or non-positive route values normalise to null`() {
        val restored = TranscriptionHistory.parseJson(
            """[{"id":"a","timestampMillis":1,"durationSeconds":null,"rawText":"x",
                 "polishedText":null,"routeLabel":"  ","routeSampleRate":0}]"""
        )

        assertNull(restored[0].routeLabel)
        assertNull(restored[0].routeSampleRate)
    }

    @Test
    fun `formatted route renders label and rate`() {
        assertEquals(
            "Phone mic · 16 kHz",
            entry(routeLabel = "Phone mic", routeSampleRate = 16000).formattedRoute()
        )
        assertEquals("Phone mic", entry(routeLabel = "Phone mic").formattedRoute())
        assertEquals("Unknown mic · 16 kHz", entry(routeSampleRate = 16000).formattedRoute())
        assertNull(entry().formattedRoute())
    }

    @Test
    fun `export includes the mic line only when known`() {
        val withRoute = entry(
            polishedText = null,
            routeLabel = "Bluetooth (SCO)",
            routeSampleRate = 8000
        ).toExportBlock()
        assertTrue(withRoute.contains("[Mic] Bluetooth (SCO) · 8 kHz"))

        assertFalse(entry(polishedText = null).toExportBlock().contains("[Mic]"))
    }

    @Test
    fun `round trip preserves decode statistics`() {
        val original = listOf(
            entry(id = "a", avgLogprob = -0.31, maxNoSpeechProb = 0.02, maxCompressionRatio = 1.4)
        )

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(original, restored)
    }

    @Test
    fun `absent decode statistics stay null rather than becoming zero`() {
        // Zero is a meaningful value for these metrics, so "missing" must not collapse to it.
        val restored = TranscriptionHistory.parseJson(
            """[{"id":"a","timestampMillis":1,"durationSeconds":null,
                 "rawText":"x","polishedText":null}]"""
        )

        assertNull(restored[0].avgLogprob)
        assertNull(restored[0].maxNoSpeechProb)
        assertNull(restored[0].maxCompressionRatio)
        assertNull(restored[0].qualityWarning())
    }

    @Test
    fun `round trip preserves the audio path`() {
        val original = listOf(entry(audioPath = "/data/cache/audio_123.m4a"))

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(original, restored)
        assertEquals("/data/cache/audio_123.m4a", restored[0].audioPath)
    }

    @Test
    fun `missing or blank audio path parses as null`() {
        val restored = TranscriptionHistory.parseJson(
            """[{"id":"a","timestampMillis":1,"durationSeconds":null,"rawText":"x",
                 "polishedText":null,"audioPath":"  "},
                {"id":"b","timestampMillis":2,"durationSeconds":null,"rawText":"y",
                 "polishedText":null}]"""
        )

        assertNull(restored[0].audioPath)
        assertNull(restored[1].audioPath)
    }

    @Test
    fun `round trip preserves the model`() {
        val original = listOf(entry(model = AudioTranscriber.MODEL_LARGE))

        val restored = TranscriptionHistory.parseJson(TranscriptionHistory.serializeEntries(original))

        assertEquals(original, restored)
        assertEquals("Whisper large", restored[0].modelLabel())
    }

    @Test
    fun `entries written before 2_8_8 have no model and no model label`() {
        val restored = TranscriptionHistory.parseJson(
            """[{"id":"a","timestampMillis":1,"durationSeconds":null,"rawText":"x",
                 "polishedText":null},
                {"id":"b","timestampMillis":2,"durationSeconds":null,"rawText":"y",
                 "polishedText":null,"model":" "}]"""
        )

        assertNull(restored[0].model)
        assertNull(restored[0].modelLabel())
        assertNull(restored[1].model)
        assertFalse(restored[0].toExportBlock().contains("[Model]"))
    }

    @Test
    fun `export names the model when known`() {
        val block = entry(model = AudioTranscriber.MODEL_TURBO).toExportBlock()

        assertTrue(block, block.contains("[Model] Whisper turbo\n"))
    }

    // endregion

    // region Quality warnings

    @Test
    fun `each threshold produces its own warning`() {
        assertEquals(
            "repetitive output",
            entry(maxCompressionRatio = 2.5).qualityWarning()
        )
        assertEquals(
            "mostly silence or noise",
            entry(maxNoSpeechProb = 0.7).qualityWarning()
        )
        assertEquals(
            "low confidence",
            entry(avgLogprob = -1.2).qualityWarning()
        )
    }

    @Test
    fun `healthy statistics produce no warning`() {
        assertNull(
            entry(avgLogprob = -0.3, maxNoSpeechProb = 0.05, maxCompressionRatio = 1.4)
                .qualityWarning()
        )
    }

    @Test
    fun `values exactly on the threshold do not warn`() {
        assertNull(entry(maxCompressionRatio = 2.4).qualityWarning())
        assertNull(entry(maxNoSpeechProb = 0.6).qualityWarning())
        assertNull(entry(avgLogprob = -1.0).qualityWarning())
    }

    @Test
    fun `repetition is reported ahead of other symptoms`() {
        val allBad = entry(avgLogprob = -1.5, maxNoSpeechProb = 0.9, maxCompressionRatio = 3.0)

        assertEquals("repetitive output", allBad.qualityWarning())
    }

    // endregion

    // region Legacy migration

    @Test
    fun `legacy log migrates entries newest first`() {
        val log = """
            --- 2024-01-01 09:00:00 ---
            oldest note
            --- 2024-03-15 14:30:00 (polished) ---
            newest note
            --- 2024-02-10 11:15:00 ---
            middle note
        """.trimIndent()

        val entries = TranscriptionHistory.parseLegacyLog(log)

        assertEquals(3, entries.size)
        assertEquals(listOf("newest note", "middle note", "oldest note"), entries.map { it.rawText })
        assertTrue(entries[0].timestampMillis > entries[1].timestampMillis)
        assertTrue(entries[1].timestampMillis > entries[2].timestampMillis)
    }

    @Test
    fun `legacy polished marker sets polished text`() {
        val entries = TranscriptionHistory.parseLegacyLog(
            "--- 2024-03-15 14:30:00 (polished) ---\ncleaned up note"
        )

        assertEquals(1, entries.size)
        assertEquals("cleaned up note", entries[0].polishedText)
        assertEquals("cleaned up note", entries[0].rawText)
    }

    @Test
    fun `legacy entry without marker has no polished text`() {
        val entries = TranscriptionHistory.parseLegacyLog("--- 2024-03-15 14:30:00 ---\nplain note")

        assertNull(entries[0].polishedText)
    }

    @Test
    fun `legacy multi-line bodies are kept intact`() {
        val entries = TranscriptionHistory.parseLegacyLog(
            "--- 2024-03-15 14:30:00 ---\nfirst line\nsecond line"
        )

        assertEquals("first line\nsecond line", entries[0].rawText)
    }

    @Test
    fun `blank legacy log migrates to nothing`() {
        assertTrue(TranscriptionHistory.parseLegacyLog("").isEmpty())
        assertTrue(TranscriptionHistory.parseLegacyLog("   \n  ").isEmpty())
    }

    // endregion

    // region Search

    @Test
    fun `search is case insensitive across raw and polished`() {
        val entries = listOf(
            entry(id = "a", rawText = "Clarifier weir needs cleaning", polishedText = null),
            entry(id = "b", rawText = "unrelated", polishedText = "Influent CHANNEL blocked"),
            entry(id = "c", rawText = "nothing relevant", polishedText = null)
        )

        assertEquals(listOf("a"), TranscriptionHistory.filterEntries(entries, "CLARIFIER").map { it.id })
        assertEquals(listOf("b"), TranscriptionHistory.filterEntries(entries, "channel").map { it.id })
    }

    @Test
    fun `empty query returns everything`() {
        val entries = listOf(entry(id = "a"), entry(id = "b"))

        assertEquals(entries, TranscriptionHistory.filterEntries(entries, ""))
        assertEquals(entries, TranscriptionHistory.filterEntries(entries, "   "))
    }

    @Test
    fun `search with no matches returns empty`() {
        val entries = listOf(entry(rawText = "valve", polishedText = null))

        assertTrue(TranscriptionHistory.filterEntries(entries, "zzz").isEmpty())
    }

    // endregion

    // region Entry helpers

    @Test
    fun `display text prefers polished when present`() {
        assertEquals("polished text", entry().displayText())
        assertEquals("raw text", entry(polishedText = null).displayText())
        assertEquals("raw text", entry(polishedText = "  ").displayText())
    }

    @Test
    fun `preview collapses newlines and truncates`() {
        val long = entry(polishedText = null, rawText = "a".repeat(200))
        assertEquals(81, long.preview(80).length) // 80 chars + the ellipsis character

        val wrapped = entry(polishedText = null, rawText = "one\ntwo")
        assertEquals("one two", wrapped.preview(80))
    }

    @Test
    fun `formatted duration renders minutes and seconds`() {
        assertEquals("45s", entry(durationSeconds = 45).formattedDuration())
        assertEquals("2m 5s", entry(durationSeconds = 125).formattedDuration())
        assertNull(entry(durationSeconds = null).formattedDuration())
        assertNull(entry(durationSeconds = -1).formattedDuration())
    }

    @Test
    fun `atomic write creates and replaces the history file without leaving a temp file`() {
        val dir = kotlin.io.path.createTempDirectory("stow-history-test").toFile()
        try {
            val target = java.io.File(dir, "stow_history.json")
            val tmp = java.io.File(dir, "stow_history.json.tmp")

            TranscriptionHistory.writeAtomically(target, "[{\"id\":\"1\"}]")
            assertEquals("[{\"id\":\"1\"}]", target.readText())
            assertFalse(tmp.exists())

            TranscriptionHistory.writeAtomically(target, "[{\"id\":\"2\"}]")
            assertEquals("[{\"id\":\"2\"}]", target.readText())
            assertFalse(tmp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion
}
