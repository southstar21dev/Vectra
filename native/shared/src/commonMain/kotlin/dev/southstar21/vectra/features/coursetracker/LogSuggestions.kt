package dev.southstar21.vectra.features.coursetracker

/*
 * What a student is likely to log next, read from the syllabus's parts: a part with nothing in it
 * yet ("Midterm exam"), or the next of a numbered series ("Quiz 3" logged, so "Quiz 4"). The add
 * sheet lists them so most results are a tap and a score, with no name to type.
 */

/** A result to log: its name, the part it counts in and the points it is likely out of. */
internal data class LogSuggestion(val name: String, val part: GradeComponent, val maxPoints: Double?)

/**
 * A name that numbers a series: "Quiz 3", "ZH2". One number only, of at most two digits, so
 * "Quiz 1: Chapter 3" and "Midterm 2026" are names, not series.
 */
private val TrailingNumber = Regex("^(\\D*?)(\\d{1,2})\\s*$")

/** "Quiz 3" as "Quiz" and 3; null when the name is not numbered. */
private fun seriesOf(name: String): Pair<String, Int>? {
    val m = TrailingNumber.find(name.trim()) ?: return null
    val (prefix, digits) = m.destructured
    return prefix to (digits.toIntOrNull() ?: return null)
}

/** "Quiz 3" as "Quiz 4", "ZH2" as "ZH3"; null when the name ends in no number. */
internal fun nextInSeries(name: String): String? = seriesOf(name)?.let { (prefix, n) -> prefix + (n + 1) }

/**
 * The parts still to log, in the syllabus's order. A part that stands in for others (a retake, a
 * comprehensive exam) is left out: it is only taken when needed. A part whose last item has no
 * number is done; one whose last item is numbered goes on after the highest number logged. A part
 * that is itself one numbered piece ("Midterm exam 1" of "2 x 45 points") is done once logged.
 */
internal fun logSuggestions(assessments: List<AssessmentItem>, components: List<GradeComponent>): List<LogSuggestion> {
    val byPart = assessments.withIndex().groupBy { componentFor(it.value, components)?.id }
    val partNames = components.map { it.name.trim().lowercase() }.toSet()
    return components.filter { it.replaces.isEmpty() }.mapNotNull { part ->
        val items = byPart[part.id].orEmpty()
        if (items.isEmpty()) return@mapNotNull LogSuggestion(part.name, part, part.maxPoints)
        if (seriesOf(part.name) != null) return@mapNotNull null
        // The latest by date; undated ones by the order they were added.
        val last = items.maxWith(compareBy({ it.value.date.orEmpty() }, { it.index })).value
        val (prefix, _) = seriesOf(last.name) ?: return@mapNotNull null
        // After the highest of the series, so a number already logged is never offered again.
        val highest = items.mapNotNull { i -> seriesOf(i.value.name)?.takeIf { it.first == prefix }?.second }.max()
        val next = prefix + (highest + 1)
        // Another part's own name ("Midterm exam 2") is that part's to offer.
        if (next.lowercase() in partNames) null else LogSuggestion(next, part, last.maxPoints.takeIf { m -> m > 0 })
    }
}
