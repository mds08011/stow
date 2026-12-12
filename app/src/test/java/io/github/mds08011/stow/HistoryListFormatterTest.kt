package io.github.mds08011.stow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class HistoryListFormatterTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(utc, Locale.US).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis

    private fun entry(
        id: String,
        ts: Long,
        raw: String,
        duration: Int? = 5,
        polished: String? = null,
        route: String? = "Phone mic",
        model: String? = "whisper-large-v3-turbo"
    ) = TranscriptionHistory.Entry(
        id = id,
        timestampMillis = ts,
        durationSeconds = duration,
        rawText = raw,
        polishedText = polished,
        routeLabel = route,
        model = model
    )

    @Test
    fun `dayBucketLabel classifies today yesterday same year and prior year`() {
        val now = millis(2026, 12, 12, 9, 0)
        assertEquals("Today", HistoryListFormatter.dayBucketLabel(millis(2026, 12, 12, 8, 33), now, utc, Locale.US))
        assertEquals("Yesterday", HistoryListFormatter.dayBucketLabel(millis(2026, 12, 11, 21, 16), now, utc, Locale.US))
        assertEquals("Thu, Dec 10", HistoryListFormatter.dayBucketLabel(millis(2026, 12, 10, 14, 0), now, utc, Locale.US))
        assertEquals("Dec 10, 2025", HistoryListFormatter.dayBucketLabel(millis(2025, 12, 10, 14, 0), now, utc, Locale.US))
    }

    @Test
    fun `buildRows inserts day headers and supports watchOnly filter`() {
        val now = millis(2026, 12, 12, 9, 0)
        val entries = listOf(
            entry("a", millis(2026, 12, 12, 8, 33), "First watch note", route = "Watch mic"),
            entry("b", millis(2026, 12, 12, 8, 10), "Phone note", route = "Phone mic"),
            entry("c", millis(2026, 12, 11, 19, 37), "Standalone note", route = "Watch mic (LTE/Wi-Fi)")
        )

        val allRows = HistoryListFormatter.buildRows(entries, watchOnly = false, nowMillis = now, zone = utc, locale = Locale.US)
        assertEquals(5, allRows.size)
        assertEquals(HistoryListFormatter.Row.Header("Today"), allRows[0])
        assertEquals("a", (allRows[1] as HistoryListFormatter.Row.Note).entry.id)
        assertEquals("b", (allRows[2] as HistoryListFormatter.Row.Note).entry.id)
        assertEquals(HistoryListFormatter.Row.Header("Yesterday"), allRows[3])
        assertEquals("c", (allRows[4] as HistoryListFormatter.Row.Note).entry.id)

        val watchRows = HistoryListFormatter.buildRows(entries, watchOnly = true, nowMillis = now, zone = utc, locale = Locale.US)
        assertEquals(4, watchRows.size)
        assertEquals("a", (watchRows[1] as HistoryListFormatter.Row.Note).entry.id)
        assertEquals("c", (watchRows[3] as HistoryListFormatter.Row.Note).entry.id)
    }

    @Test
    fun `formatMetaLine omits model noise and highlights watch and polished states`() {
        val phone = entry("p", millis(2026, 12, 12, 8, 33), "hi", duration = 5, route = "Phone mic")
        assertEquals("08:33 · 5s", HistoryListFormatter.formatMetaLine(phone, utc, Locale.US))
        assertFalse(HistoryListFormatter.formatMetaLine(phone, utc, Locale.US).contains("turbo"))

        val watch = entry("w", millis(2026, 12, 12, 8, 34), "hi", duration = 7, route = "Watch mic")
        assertEquals("08:34 · 7s · Watch", HistoryListFormatter.formatMetaLine(watch, utc, Locale.US))

        val lte = entry("l", millis(2026, 12, 12, 8, 35), "hi", duration = 12, polished = "Hi.", route = "Watch mic (LTE/Wi-Fi)")
        assertEquals("08:35 · 12s · Watch LTE · Polished", HistoryListFormatter.formatMetaLine(lte, utc, Locale.US))
    }

    @Test
    fun `combineSelected joins burst notes in chronological spoken order`() {
        val newest = entry("3", millis(2026, 12, 12, 8, 35), "Third part.")
        val middle = entry("2", millis(2026, 12, 12, 8, 34), "Second part.")
        val oldest = entry("1", millis(2026, 12, 12, 8, 33), "First part.")
        val combined = HistoryListFormatter.combineSelected(listOf(newest, middle, oldest), setOf("3", "1"))
        assertEquals("First part.\n\nThird part.", combined)
        assertTrue(HistoryListFormatter.hasWatchEntries(listOf(entry("w", 1L, "x", route = "Watch mic"))))
    }
}
