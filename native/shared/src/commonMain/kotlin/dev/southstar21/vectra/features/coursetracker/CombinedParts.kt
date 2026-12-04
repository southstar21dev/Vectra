package dev.southstar21.vectra.features.coursetracker

/*
 * A syllabus part that is really several graded items read as one: "Midterm exams (2 x 45 points)"
 * or "Homeworks (Bloomberg Certificate 5 points, StockTrak 5 points)". Each is graded on its own, so
 * each is a part of its own: "Midterm exam 1" and "Midterm exam 2" at 45 points, "Bloomberg
 * Certificate" and "StockTrak" at 5. Only split when the numbers add up to what the part is worth.
 */

internal const val MaxCopies = 6
internal const val PartTolerance = 0.01

/** "(2 x 45 points)", "2×45 pts", "2 * 20%": how many, and what each is worth. */
private val TimesPattern = Regex("""(\d+)\s*[x×*]\s*(\d+(?:[.,]\d+)?)\s*(points?|pts?|pont|%)?""", RegexOption.IGNORE_CASE)

/** One named item in a list: "Bloomberg Certificate 5 points", "StockTrak: 5 pts", "Essay 10%". */
private val NamedPattern = Regex("""^(.*?\p{L}.*?)[\s:–-]*(\d+(?:[.,]\d+)?)\s*(points?|pts?|pont|%)$""", RegexOption.IGNORE_CASE)

private fun number(text: String) = text.replace(',', '.').toDoubleOrNull()

internal fun closeTo(a: Double, b: Double) = kotlin.math.abs(a - b) <= PartTolerance * maxOf(1.0, b)

/** "Midterm exams (2 x 45 points)" as "Midterm exams". */
internal fun withoutBrackets(name: String) = name.replace(Regex("""\s*[(\[].*?[)\]]"""), "").trim()

/** "Midterm exams" as "Midterm exam", "Quizzes" as "Quiz", "Homeworks" as "Homework". */
internal fun singular(name: String): String {
    val words = name.split(' ').toMutableList()
    val last = words.lastOrNull() ?: return name
    words[words.lastIndex] = when {
        last.length <= 3 -> last
        last.endsWith("zzes", true) -> last.dropLast(3)
        last.endsWith("ies", true) -> last.dropLast(3) + "y"
        last.endsWith("ss", true) -> last
        last.endsWith("s", true) -> last.dropLast(1)
        else -> last
    }
    return words.joinToString(" ")
}

/**
 * Each part split into the items it was read as, and a part that is only the total of the parts
 * beside it left out; ids and replacements follow. [assessments] tell how many midterms a plain
 * "Midterm exams, 90 points" holds (one logged out of 45: two), [totalPoints] what the course is out of.
 */
internal fun splitCombinedParts(
    components: List<GradeComponent>,
    assessments: List<AssessmentItem> = emptyList(),
    totalPoints: Double? = null,
): List<GradeComponent> {
    val kept = withoutGroupTotals(components, totalPoints)
    val owned = assessments.groupBy { componentFor(it, kept)?.id }
    val splits = kept.associate { it.id to splitPart(it, owned[it.id].orEmpty()) }
    if (kept.size == components.size && splits.values.all { it == null }) return components
    return kept.flatMap { c ->
        val parts = splits[c.id] ?: listOf(c)
        // A replacement for a split part names every piece of it; GradeReplacements.kt settles which it takes over.
        parts.map { p -> p.copy(replaces = p.replaces.flatMap { id -> splits[id]?.map { it.id } ?: listOf(id) }) }
    }
}

private fun splitPart(c: GradeComponent, items: List<AssessmentItem>): List<GradeComponent>? {
    if (c.replaces.isNotEmpty()) return null
    return splitTimes(c) ?: splitNamed(c) ?: splitByItems(c, items)
}

/** [count] numbered parts out of [c] ("Midterm exam 1", "Midterm exam 2"), each worth [weight] or [points]. */
internal fun numbered(c: GradeComponent, count: Int, weight: Double?, points: Double?): List<GradeComponent>? {
    val base = singular(withoutBrackets(c.name)).ifEmpty { return null }
    val words = (c.keywords + base.lowercase()).distinct()
    return (1..count).map { i ->
        c.copy(
            id = "${c.id}-$i",
            name = "$base $i",
            weightPercent = weight,
            maxPoints = points,
            // "Midterm 2" to the second one: each keyword with the number, spaced and not.
            keywords = words.flatMap { listOf("$it $i", "$it$i") } + words,
        )
    }
}

/** What a piece worth [value] in [unit] is, when it adds up with [count] pieces to the part; else null. */
private fun piece(c: GradeComponent, unit: String?, value: Double, count: Int): Pair<Double?, Double?>? {
    val percent = unit == "%"
    val total = if (percent) c.weightPercent else c.maxPoints ?: c.weightPercent
    if (total == null || !closeTo(value * count, total)) return null
    // The share follows the part's own unit; the other one is split evenly.
    return when {
        percent -> value to c.maxPoints?.div(count)
        c.maxPoints != null -> c.weightPercent?.div(count) to value
        else -> value to null
    }
}

private fun splitTimes(c: GradeComponent): List<GradeComponent>? {
    val m = TimesPattern.find(c.name) ?: return null
    val count = m.groupValues[1].toInt().takeIf { it in 2..MaxCopies } ?: return null
    val each = number(m.groupValues[2]) ?: return null
    val unit = m.groupValues[3].lowercase().let { if (it.isEmpty()) null else if (it == "%") "%" else "pts" }
    val (weight, points) = piece(c, unit, each, count) ?: return null
    return numbered(c, count, weight, points)
}

/** The named items listed in the part's brackets, with their worth, all in one unit; else null. */
private class Listed(val names: List<String>, val values: List<Double>, val percent: Boolean)

private fun listedItems(name: String): Listed? {
    val inside = Regex("""[(\[](.*)[)\]]""").find(name)?.groupValues?.get(1) ?: return null
    val entries = inside.split(Regex("""\s*(?:[,;+]|\band\b|\bés\b)\s*""")).filter { it.isNotBlank() }
    if (entries.size !in 2..MaxCopies) return null
    val parsed = entries.map { e -> NamedPattern.find(e.trim()) ?: return null }
    val units = parsed.map { m -> m.groupValues[3] == "%" }.distinct()
    if (units.size != 1) return null
    val values = parsed.map { number(it.groupValues[2]) ?: return null }
    return Listed(parsed.map { it.groupValues[1].trim().trimEnd(':', '-', '–').trim() }, values, units[0])
}

private fun splitNamed(c: GradeComponent): List<GradeComponent>? {
    val listed = listedItems(c.name) ?: return null
    val sum = listed.values.sum()
    val total = if (listed.percent) c.weightPercent else c.maxPoints ?: c.weightPercent
    if (total == null || !closeTo(sum, total)) return null
    return listed.names.mapIndexed { i, name ->
        val value = listed.values[i]
        c.copy(
            id = "${c.id}-${i + 1}",
            name = name,
            weightPercent = if (listed.percent || c.maxPoints == null) value else c.weightPercent?.times(value / sum),
            maxPoints = if (listed.percent) c.maxPoints?.times(value / sum) else c.maxPoints?.let { value },
            keywords = (listOf(name.lowercase()) + c.keywords).distinct(),
        )
    }
}
