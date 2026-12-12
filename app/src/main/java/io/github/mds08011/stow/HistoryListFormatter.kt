package io.github.mds08011.stow

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure formatting, day-grouping, filtering, and chronological merge helpers for
 * Phone Stow's History browser so recent watch and phone notes are easy to skim.
 */
object HistoryListFormatter {

    sealed class Row {
        data class Header(val label: String) : Row()
        data class Note(val entry: TranscriptionHistory.Entry) : Row()
    }

    private val WHITESPACE = Regex("""\s+""")

    fun isWatchEntry(entry: TranscriptionHistory.Entry): Boolean =
        entry.routeLabel?.startsWith("Watch", ignoreCase = true) == true

    fun hasWatchEntries(entries: List<TranscriptionHistory.Entry>): Boolean =
        entries.any { isWatchEntry(it) }

    fun dayBucketLabel(
        timestampMillis: Long,
        nowMillis: Long,
        zone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault()
    ): String {
        val now = Calendar.getInstance(zone, locale).apply { timeInMillis = nowMillis }
        val target = Calendar.getInstance(zone, locale).apply { timeInMillis = timestampMillis }

        val sameYear = now.get(Calendar.YEAR) == target.get(Calendar.YEAR)
        if (sameYear && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)) {
            return "Today"
        }

        val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (yesterday.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            yesterday.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
        ) {
            return "Yesterday"
        }

        val pattern = if (sameYear) "EEE, MMM d" else "MMM d, yyyy"
        return SimpleDateFormat(pattern, locale).apply { timeZone = zone }
            .format(Date(timestampMillis))
    }

    fun buildRows(
        entries: List<TranscriptionHistory.Entry>,
        watchOnly: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault()
    ): List<Row> {
        val filtered = if (watchOnly) entries.filter { isWatchEntry(it) } else entries
        val rows = ArrayList<Row>(filtered.size + 4)
        var lastHeader: String? = null
        for (entry in filtered) {
            val header = dayBucketLabel(entry.timestampMillis, nowMillis, zone, locale)
            if (header != lastHeader) {
                rows.add(Row.Header(header))
                lastHeader = header
            }
            rows.add(Row.Note(entry))
        }
        return rows
    }

    fun previewText(entry: TranscriptionHistory.Entry, maxLen: Int = 150): String {
        val clean = entry.displayText().replace(WHITESPACE, " ").trim()
        if (clean.length <= maxLen) return clean
        return clean.take(maxLen).trimEnd() + "…"
    }

    fun formatMetaLine(
        entry: TranscriptionHistory.Entry,
        zone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault()
    ): String {
        val parts = ArrayList<String>(5)
        val time = SimpleDateFormat("HH:mm", locale).apply { timeZone = zone }
            .format(Date(entry.timestampMillis))
        parts.add(time)
        entry.formattedDuration()?.let { parts.add(it) }
        if (isWatchEntry(entry)) {
            val standalone = entry.routeLabel?.contains("LTE", ignoreCase = true) == true
            parts.add(if (standalone) "Watch LTE" else "Watch")
        }
        if (!entry.polishedText.isNullOrBlank()) {
            parts.add("Polished")
        }
        entry.qualityWarning()?.let { parts.add("⚠ $it") }
        return parts.joinToString(" · ")
    }

    /**
     * Joins selected notes in chronological spoken order (oldest to newest) so a burst
     * of successive watch dictations pastes in the order it was spoken.
     */
    fun combineSelected(
        entries: List<TranscriptionHistory.Entry>,
        selectedIds: Set<String>
    ): String {
        if (selectedIds.isEmpty()) return ""
        return entries.withIndex()
            .filter { it.value.id in selectedIds }
            .sortedWith(compareBy<IndexedValue<TranscriptionHistory.Entry>> { it.value.timestampMillis }
                .thenByDescending { it.index })
            .map { it.value.displayText().trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }
}
