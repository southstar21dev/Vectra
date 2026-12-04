package dev.southstar21.vectra.features.coursetracker

/*
 * Moodle's grades in the course tracker's points: each graded Moodle item is an assessment with
 * a fixed id, kept in step with Moodle. The student's own items are never touched.
 */

private const val MoodleItemPrefix = "moodle-"

internal fun moodleAssessmentId(itemId: Long) = "$MoodleItemPrefix$itemId"

/** Whether this assessment came from Moodle (and the Moodle sync keeps it up to date). */
internal val AssessmentItem.isFromMoodle: Boolean get() = id.startsWith(MoodleItemPrefix)

internal val AssessmentItem.moodleItemId: Long? get() = if (isFromMoodle) id.removePrefix(MoodleItemPrefix).toLongOrNull() else null

/** One graded Moodle item, as the tracker takes it. */
internal data class ImportedGrade(
    val itemId: Long,
    val name: String,
    val earned: Double,
    val max: Double,
    /** `yyyy-MM-dd`, when it was graded. */
    val date: String?,
)

/** Every tracker in [byKey] with its Moodle grades applied; [data] itself when nothing changes. */
internal fun applyMoodleGrades(data: CourseTrackerData, byKey: Map<String, List<ImportedGrade>>): CourseTrackerData {
    var changed = false
    val next = data.trackers.mapValues { (key, tracker) ->
        val grades = byKey[key] ?: return@mapValues tracker
        withMoodleGrades(tracker, grades).also { if (it !== tracker) changed = true }
    }
    return if (changed) data.copy(trackers = next) else data
}

/**
 * [tracker] with [grades] as its Moodle items: new ones added, changed ones updated, ones Moodle
 * no longer lists removed, and ones the student deleted left out. Weights are never taken from
 * Moodle (teachers often set them up wrong there): an item counts by the weight the student gives
 * it from the syllabus. A course with no items of the student's own switches to weights, so
 * Moodle's raw points (often on their own scales) never add up past the course.
 */
internal fun withMoodleGrades(tracker: CourseTracker, grades: List<ImportedGrade>): CourseTracker {
    val points = tracker.points
    val dismissed = points.dismissedMoodleItems.toSet()
    val current = grades.filter { it.itemId !in dismissed }.associateBy { moodleAssessmentId(it.itemId) }
    val kept = points.assessments.mapNotNull { a ->
        if (!a.isFromMoodle) return@mapNotNull a
        val g = current[a.id] ?: return@mapNotNull null
        a.copy(
            name = g.name,
            earnedPoints = g.earned,
            maxPoints = g.max,
            isCompleted = true,
            date = a.date ?: g.date,
        )
    }
    val have = kept.map { it.id }.toSet()
    val added = current.filterKeys { it !in have }.values.sortedBy { it.date.orEmpty() }.map { g ->
        AssessmentItem(moodleAssessmentId(g.itemId), g.name, g.earned, g.max, isCompleted = true, date = g.date)
    }
    val assessments = kept + added
    val weighted = points.useWeightedCategories || (assessments.isNotEmpty() && assessments.all { it.isFromMoodle })
    val next = points.copy(assessments = assessments, useWeightedCategories = weighted).withSplitParts()
    return if (next == points) tracker else tracker.copy(points = next)
}
