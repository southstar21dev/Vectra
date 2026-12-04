package dev.southstar21.vectra.features.coursetracker

/*
 * Mock and practice exams ("Mock midterm", "próbaZH", "gyakorló teszt") don't count toward the grade
 * unless the syllabus says so (it lists them as a graded part) or the student says so. Until the
 * student answers, they are left out and asked about.
 */

/** Whole words that mark practice. "Practical" is not practice: whole words only. */
private val PracticeWords = setOf("mock", "practice", "practise", "sample", "trial", "rehearsal", "ungraded", "formative", "minta")

/** Starts of Hungarian words that mark practice; "gyakorló" (practice) but never "gyakorlat" (seminar). */
private val PracticePrefixes = listOf("próba", "proba", "gyakorló", "gyakorlo", "mintazh", "mintavizsga", "mintateszt", "önellenőr", "onellenor")
private val PracticePhrases = listOf("dry run", "warm up", "self test", "self check", "not graded", "nem számít")

private fun words(text: String): String = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

/** "Mock exam", "Practice quiz 2", "PróbaZH": named as practice. */
internal fun isPracticeName(name: String): Boolean {
    val n = words(name)
    val ws = n.split(' ')
    return ws.any { w -> w in PracticeWords || PracticePrefixes.any { w.startsWith(it) } } || PracticePhrases.any { " $n ".contains(" $it ") }
}

/** A graded part that is itself practice ("Mock exam, 5%"): the syllabus says practice counts. */
internal fun GradeComponent.isPractice(): Boolean = isPracticeName(name)

/** A practice item the syllabus grades: it belongs to a part that is practice itself. */
private fun AssessmentItem.gradedBySyllabus(components: List<GradeComponent>): Boolean =
    components.any { it.isPractice() } && componentFor(this, components)?.isPractice() == true

/**
 * Whether the item counts toward the grade: as the student said, else everything but practice
 * the syllabus doesn't grade.
 */
internal fun AssessmentItem.countsToward(components: List<GradeComponent>): Boolean =
    counts ?: (!isPracticeName(name) || gradedBySyllabus(components))

/** Practice nobody has said counts or not: the student is asked. */
internal fun AssessmentItem.needsCountAnswer(components: List<GradeComponent>): Boolean =
    counts == null && isPracticeName(name) && !gradedBySyllabus(components)

/** What an item named [name] does without an answer, and whether one must be stored for it. */
internal fun countsByDefault(name: String, components: List<GradeComponent>, part: String? = null): Boolean {
    val probe = AssessmentItem("probe", name, 0.0, 0.0, part = part)
    return !isPracticeName(name) || probe.gradedBySyllabus(components)
}

/**
 * The answer to store from the form's switch: null when it matches what the item would do anyway
 * (so an ordinary item stays ordinary), the answer itself for practice the syllabus doesn't settle.
 */
internal fun storedCounts(name: String, counts: Boolean, components: List<GradeComponent>, part: String? = null): Boolean? {
    val probe = AssessmentItem("probe", name, 0.0, 0.0, part = part)
    return if (!probe.needsCountAnswer(components) && counts == countsByDefault(name, components, part)) null else counts
}
