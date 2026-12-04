package dev.southstar21.vectra.features.coursetracker

/*
 * Parts read as groups that CombinedParts.kt can't take apart by their names alone: a total listed
 * next to the parts it is made of, and a plural part whose logged items tell how many it holds.
 */

/**
 * A plural part with no count in its name ("Midterm exams, 90 points") whose items are each out of
 * a share of it ("Midterm 1", out of 45): as many parts as fit.
 */
internal fun splitByItems(c: GradeComponent, items: List<AssessmentItem>): List<GradeComponent>? {
    val total = c.maxPoints ?: return null
    val name = withoutBrackets(c.name)
    if (singular(name) == name) return null
    val each = items.map { it.maxPoints }.filter { it > 0 }.distinct().singleOrNull() ?: return null
    val count = kotlin.math.round(total / each).toInt()
    if (count !in 2..MaxCopies || !closeTo(count * each, total) || items.size > count) return null
    return numbered(c, count, c.weightPercent?.div(count), each)
}

/**
 * Without a part that is only the total of the parts right after or before it ("Homeworks, 10
 * points" over "Bloomberg Certificate, 5" and "StockTrak, 5"), when counting it would take the
 * parts past what the course is out of.
 */
internal fun withoutGroupTotals(components: List<GradeComponent>, totalPoints: Double?): List<GradeComponent> {
    for (byPoints in listOf(true, false)) {
        val limit = if (byPoints) totalPoints ?: continue else 100.0
        val value = { c: GradeComponent -> if (c.replaces.isNotEmpty()) null else if (byPoints) c.maxPoints else c.weightPercent }
        val sum = components.sumOf { value(it) ?: 0.0 }
        val group = components.indices.firstOrNull { i ->
            val v = value(components[i])
            v != null && sum > limit + PartTolerance && closeTo(sum - v, limit) && runAddsUp(components, i, v, value)
        }
        if (group != null) return components.filterIndexed { i, _ -> i != group }
    }
    return components
}

/** Two or more parts right after (or right before) part [i] add up to [v]. */
private fun runAddsUp(components: List<GradeComponent>, i: Int, v: Double, value: (GradeComponent) -> Double?): Boolean =
    listOf(1, -1).any { step ->
        var sum = 0.0
        var n = 0
        var j = i + step
        var found = false
        while (j in components.indices && !found) {
            val w = value(components[j]) ?: break
            sum += w
            n++
            found = n >= 2 && closeTo(sum, v)
            if (sum > v + PartTolerance) break
            j += step
        }
        found
    }

