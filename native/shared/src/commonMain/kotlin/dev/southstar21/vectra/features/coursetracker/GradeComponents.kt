package dev.southstar21.vectra.features.coursetracker

/*
 * Grading by the syllabus's components: quizzes and homework are pooled by points within their
 * share of the grade, an exam counts by its own share. Which component an item belongs to is read
 * from its name, so items Moodle adds later fall into place without anyone sorting them.
 */

/** Words that are too general to tie an item to a component on their own. */
private val WeakKeywords = setOf("test", "exam", "task", "assignment", "points", "grade")

private fun normalize(text: String): String = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

private fun matches(name: String, keyword: String): Boolean {
    val k = normalize(keyword)
    if (k.isEmpty()) return false
    // Whole words for short keywords ("zh" must not match "zhang"), a prefix for longer ones
    // ("quiz" matches "quizzes", "házi" matches "házifeladat").
    val words = name.split(' ')
    return if (' ' in k) " $name ".contains(" $k") else words.any { w -> w == k || (k.length >= 4 && w.startsWith(k)) }
}

/** Words naming a second try at an exam, whole or as the start of a word ("pótzh", "javítóvizsga"). */
private val RetakeWords = listOf("retake", "resit", "makeup", "pzh", "ismétlő")
private val RetakePrefixes = listOf("pót", "javító", "javíto", "javito")
private val RetakePhrases = listOf("make up", "re take", "re sit", "second attempt", "second chance")

/** "Midterm retake", "pótZH 2", "Make-up exam": a second try, whatever it is a second try at. */
internal fun isRetakeName(name: String): Boolean {
    val n = normalize(name)
    val words = n.split(' ')
    return words.any { w -> w in RetakeWords || RetakePrefixes.any { w.startsWith(it) } } || RetakePhrases.any { " $n ".contains(" $it ") }
}

/**
 * The component [item] belongs to: the one whose name or keyword matches the item's name best
 * (a longer match wins, a general word like "exam" loses to a specific one, an ordinary part wins
 * a tie over a retake), or null. An item named as a retake ("Midterm retake") that matches a part
 * goes to the part's retake, when the syllabus has one.
 */
internal fun componentFor(item: AssessmentItem, components: List<GradeComponent>): GradeComponent? {
    // The part the student chose, while the syllabus still has it (a re-read may rename or drop it).
    chosenPart(item, components)?.let { return it }
    // Practice goes to a practice part (the syllabus's "Mock exam") first; nothing else ever does. Practice
    // the student says counts, with no such part, falls into the part it is practice for.
    val ordinary = components.filter { !isPracticeName(it.name) }
    if (!isPracticeName(item.name)) return ordinaryComponentFor(item, ordinary)
    return bestMatch(normalize(item.name), components.filter { isPracticeName(it.name) }) ?: ordinaryComponentFor(item, ordinary)
}

/** The part [item] was put in by hand, when the syllabus still has one by that name. */
internal fun chosenPart(item: AssessmentItem, components: List<GradeComponent>): GradeComponent? {
    val key = item.part?.let(::normalize)?.takeIf { it.isNotEmpty() } ?: return null
    return components.firstOrNull { normalize(it.name) == key }
}

private fun ordinaryComponentFor(item: AssessmentItem, components: List<GradeComponent>): GradeComponent? {
    val retake = isRetakeName(item.name)
    val part = bestMatch(normalize(item.name), components)
        // "PótZH" in one word: the part is in the rest of it ("zh").
        ?: (if (retake) bestMatch(withoutRetakePrefix(normalize(item.name)), components) else null)
        ?: return null
    if (part.replaces.isNotEmpty() || !retake) return part
    // The part's retake: the one whose own words the item uses, else the first that replaces it.
    val name = normalize(item.name)
    val retakes = components.filter { part.id in it.replaces }
    return retakes.firstOrNull { r -> (r.keywords + r.name).any { matches(name, it) } } ?: retakes.firstOrNull() ?: part
}

/** "pótzh 2" as "zh 2": a retake prefix written together with the part's name. */
private fun withoutRetakePrefix(name: String): String = name.split(' ').joinToString(" ") { w ->
    RetakePrefixes.firstOrNull { w.startsWith(it) && w.length > it.length }?.let { w.removePrefix(it) } ?: w
}

private fun bestMatch(name: String, components: List<GradeComponent>): GradeComponent? {
    var best: GradeComponent? = null
    var bestScore = 0
    for (c in components) {
        for (k in c.keywords + c.name) {
            if (!matches(name, k)) continue
            val n = normalize(k)
            val score = (n.length + (if (n in WeakKeywords) 0 else 100) + (if (n == normalize(c.name)) 50 else 0)) * 2 +
                (if (c.replaces.isEmpty()) 1 else 0)
            if (score > bestScore) {
                best = c
                bestScore = score
            }
        }
    }
    return best
}

/** One component and how it went so far. */
internal data class ComponentScore(
    val component: GradeComponent,
    val items: List<AssessmentItem>,
    /** Earned / max over its graded items, in percent; null before any is graded. */
    val rate: Double?,
    val failed: Boolean,
)

internal fun componentScores(
    assessments: List<AssessmentItem>,
    components: List<GradeComponent>,
    assign: (AssessmentItem) -> GradeComponent? = { componentFor(it, components) },
): List<ComponentScore> {
    val byComponent = assessments.groupBy { assign(it)?.id }
    return components.map { c ->
        val items = byComponent[c.id].orEmpty()
        val graded = items.filter { it.isScored && it.maxPoints > 0 }
        val max = graded.sumOf { it.maxPoints }
        val rate = if (max > 0) graded.sumOf { it.earnedPoints } * 100 / max else null
        val minimum = c.minPassPercent ?: MustPassDefaultPercent
        val failed = c.isMustPass == true && rate != null && if (c.maxPoints != null && c.maxPoints > 0) {
            // The part's points are known ("2 midterms, 90 points"): failed only once the rest can't reach the minimum.
            graded.sumOf { it.earnedPoints } + maxOf(0.0, c.maxPoints - max) < c.maxPoints * minimum / 100 - MinimumEpsilon
        } else {
            rate < minimum
        }
        ComponentScore(c, items, rate, failed)
    }
}

/** Must-pass without a stated minimum: half of the component, as for items. */
private const val MustPassDefaultPercent = 50.0

/** Exactly at the minimum counts as reaching it, whatever the division left behind. */
private const val MinimumEpsilon = 1e-9

/** A points course's component minimums on top of its points: a part below its minimum fails the course. */
internal fun componentMinimums(
    assessments: List<AssessmentItem>,
    components: List<GradeComponent>,
    base: PointsSummary,
    assign: (AssessmentItem) -> GradeComponent? = { componentFor(it, components) },
): PointsSummary {
    val failedParts = componentScores(assessments, components, assign).filter { it.failed }
    if (failedParts.isEmpty()) return base
    val failedItems = (base.failedMustPassItems + failedParts.flatMap { it.items.filter { i -> i.isScored } }).distinct()
    return base.copy(estimatedGrade = 1, hasFailedMustPass = true, failedMustPassItems = failedItems, trackGrade = 1)
}

/**
 * The grade so far counted per component: each graded component's rate, weighted by its share.
 * Items that fit no component count with their own weight, when they have one.
 */
internal fun componentSummary(
    assessments: List<AssessmentItem>,
    components: List<GradeComponent>,
    scale: List<GradingScaleTier>,
    base: PointsSummary,
    assign: (AssessmentItem) -> GradeComponent? = { componentFor(it, components) },
): PointsSummary {
    val scores = componentScores(assessments, components, assign)
    val loose = assessments.filter { assign(it) == null && it.weightPercent != null && it.isScored && it.maxPoints > 0 }
    // (share of the grade, rate in percent) of everything graded so far.
    val parts = scores.mapNotNull { s -> s.rate?.let { r -> s.component.weightPercent?.let { it to r } } } +
        loose.map { it.weightPercent!! to it.earnedPoints * 100 / it.maxPoints }
    val gradedShare = parts.sumOf { it.first }
    val failedItems = base.failedMustPassItems + scores.filter { it.failed }.flatMap { it.items.filter { i -> i.isScored } }
    val hasFailed = failedItems.isNotEmpty() || scores.any { it.failed }
    if (gradedShare <= 0) {
        return base.copy(hasFailedMustPass = hasFailed, failedMustPassItems = failedItems.distinct(), trackGrade = if (hasFailed) 1 else base.trackGrade)
    }
    val rate = parts.sumOf { it.first * it.second } / gradedShare
    val secured = parts.sumOf { it.first * it.second } / 100
    return base.copy(
        overallPercentage = secured,
        estimatedGrade = if (hasFailed) 1 else estimateGrade(secured, scale),
        hasFailedMustPass = hasFailed,
        failedMustPassItems = failedItems.distinct(),
        gradedPercentage = rate,
        gradedShare = gradedShare.coerceIn(0.0, 100.0),
        trackGrade = if (hasFailed) 1 else estimateGrade(rate, scale),
    )
}
