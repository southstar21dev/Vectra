package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.time.Budapest
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.features.coursetracker.CourseTrackerRepository
import dev.southstar21.vectra.features.coursetracker.ImportedGrade
import dev.southstar21.vectra.features.schedule.ScheduleEvent
import dev.southstar21.vectra.features.schedule.ScheduleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * The Moodle grades of each timetable course, as the course tracker takes them. A course whose
 * Moodle courses list no grades is left out, so a failed fetch never empties its points.
 */
internal fun MoodleSnapshot.gradesForTrackers(events: List<ScheduleEvent>): Map<String, List<ImportedGrade>> {
    if (MoodleFeature.Grades !in features) return emptyMap()
    val graded = grades.filter { g -> !g.isCourseTotal && !g.category && g.raw != null && (g.max ?: 0.0) > 0 }
    return courseIdsByKey(events).mapValues { (_, ids) ->
        graded.filter { it.courseId in ids }.map { g ->
            ImportedGrade(
                itemId = g.itemId,
                name = g.name,
                earned = g.raw!!.coerceAtLeast(0.0),
                max = g.max!!,
                date = g.gradedAt.takeIf { it > 0 }?.let { Instant.fromEpochSeconds(it).toLocalDateTime(Budapest).date.toString() },
            )
        }
    }.filterValues { it.isNotEmpty() }
}

/** Keeps the course tracker's points in step with Moodle's grades while the app runs. */
internal class MoodleGradeSync(
    private val moodle: MoodleRepository,
    private val schedule: ScheduleRepository,
    private val tracker: CourseTrackerRepository,
    private val scope: CoroutineScope,
) {
    private var started = false

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        scope.launch {
            // The tracker's own data is an input too: a cloud copy that arrives later gets the grades as well.
            combine(moodle.snapshot, schedule.events, tracker.data) { snap, events, _ -> snap to events }
                .debounce(1_000)
                .collect { (snap, events) ->
                    if (snap != null) runSuspendCatching { tracker.importMoodleGrades(snap.gradesForTrackers(events)) }
                }
        }
    }
}
