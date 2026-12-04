package dev.southstar21.vectra.features.coursetracker

/*
 * What a student is likely to log next, read from the syllabus's parts: a part with nothing in it
 * yet ("Midterm exam"), or the next of a numbered series ("Quiz 3" logged, so "Quiz 4"). The add
 * sheet lists them so most results are a tap and a score, with no name to type.
 */

/** A result to log: its name, the part it counts in and the points it is likely out of. */
internal data class LogSuggestion(val name: String, val part: GradeComponent, val maxPoints: Double?)

private val TrailingNumber = Regex("^(.*?)(\\d+)\\s*$")

/** "Quiz 3" as "Quiz 4", "ZH2" as "ZH3"; null when the name ends in no number. */
internal fun nextInSeries(name: String): String? {
    val m = TrailingNumber.find(name.trim()) ?: return null
    val (prefix, digits) = m.destructured
    val n = digits.toIntOrNull() ?: return null
    return prefix + (n + 1)
}

/**
 * The parts still to log, in the syllabus's order. A part that stands in for others (a retake, a
 * comprehensive exam) is left out: it is only taken when needed. A part whose last item has no
 * number is done; one whose last item is numbered goes on with the next number.
 */
internal fun logSuggestions(assessments: List<AssessmentItem>, components: List<GradeComponent>): List<LogSuggestion> {
    val byPart = assessments.withIndex().groupBy { componentFor(it.value, components)?.id }
    return components.filter { it.replaces.isEmpty() }.mapNotNull { part ->
        val items = byPart[part.id].orEmpty()
        if (items.isEmpty()) return@mapNotNull LogSuggestion(part.name, part, part.maxPoints)
        // The latest by date; undated ones by the order they were added.
        val last = items.maxWith(compareBy({ it.value.date.orEmpty() }, { it.index })).value
        nextInSeries(last.name)?.let { LogSuggestion(it, part, last.maxPoints.takeIf { m -> m > 0 }) }
    }
}
