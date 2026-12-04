package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.parseHexColor
import dev.southstar21.vectra.features.coursetracker.resolveCourseKey
import dev.southstar21.vectra.features.linking.FlowActions
import dev.southstar21.vectra.features.linking.FlowEyebrow
import dev.southstar21.vectra.features.linking.FlowHairline
import dev.southstar21.vectra.features.linking.FlowLabel
import dev.southstar21.vectra.features.linking.FlowNav
import dev.southstar21.vectra.features.linking.FlowRow
import dev.southstar21.vectra.features.linking.FlowTitle
import dev.southstar21.vectra.features.schedule.ScheduleEvent
import kotlinx.coroutines.launch

/** A timetable course as the picker lists it: a lecture and a seminar of one course are one entry. */
private data class TimetableCourse(val keys: List<String>, val name: String, val color: String) {
    val key: String get() = keys.first()
}

private fun timetableCourses(events: List<ScheduleEvent>): List<TimetableCourse> =
    events.filter { it.eventType != "exam" && it.courseName.isNotBlank() }
        .groupBy { moodleTitle(it.courseName) to it.semester }
        .map { (_, list) -> TimetableCourse(list.map(::resolveCourseKey).distinct(), moodleDisplayTitle(list.first().courseName), list.first().color) }
        .sortedBy { it.name.lowercase() }

@Composable
private fun CourseDot(hex: String?) {
    val color = hex?.ifEmpty { null }?.let { parseHexColor(it, opaque = true) } ?: Vectra.colors.textMuted
    Box(Modifier.size(10.dp).background(color, CircleShape))
}

/**
 * MO_04: the Moodle courses matched to the timetable, then the ones that need the user (no match,
 * or hidden). Flat rows on the sheet's surface; tapping one opens the picker.
 */
@Composable
internal fun MoodleCourseList(graph: AppGraph, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val c = Vectra.colors
        val scope = rememberCoroutineScope()
        val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
        val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
        val error by graph.moodleRepository.error.collectAsStateWithLifecycle()
        var picking by remember { mutableStateOf<List<MoodleCourse>>(emptyList()) }
        val snap = snapshot ?: run {
            // Nothing fetched and nothing under way: say why, and let the user try again.
            FlowRow(
                "Couldn't fetch your courses",
                error ?: "Check your connection and try again.",
                leading = { VIcon(RemixIcons.ErrorWarningLine, size = 18.dp, tint = c.tints.red.text) },
            ) { SettingsLink("Try again", { scope.launch { graph.moodleRepository.refresh(force = true) } }) }
            return@Column
        }
        val timetable = remember(events) { timetableCourses(events) }
        val byKey = timetable.flatMap { t -> t.keys.map { it to t } }.toMap()
        val rows = snap.courses.map { it to matchCourse(it, events, snap.overrides) }
        // Moodle often has a course for the lecture and one for the seminar: one row per timetable course.
        val matched = rows.filter { it.second != null }.groupBy { (_, key) -> byKey[key]?.key ?: key!! }.values.toList()
        val hidden = rows.filter { snap.overrides[it.first.id] == "" }
        val unmatched = rows.filter { it.second == null && snap.overrides[it.first.id] != "" }

        if (matched.isNotEmpty()) {
            FlowLabel("Matched", trailing = "${matched.sumOf { it.size }} of ${snap.courses.size}")
            matched.forEachIndexed { i, group ->
                if (i > 0) FlowHairline()
                val (course, key) = group.first()
                val t = byKey[key]
                FlowRow(
                    t?.name ?: moodleDisplayTitle(course.fullName),
                    if (group.size == 1) course.fullName else "${group.size} Moodle courses",
                    Modifier.tappable(role = Role.Button, onClick = { picking = group.map { it.first } }),
                    leading = { CourseDot(t?.color) },
                ) { VIcon(RemixIcons.ArrowRightSLine, size = 18.dp, tint = c.textMuted) }
            }
        }
        if (unmatched.isNotEmpty() || hidden.isNotEmpty()) {
            FlowLabel("Needs you", Modifier.padding(top = 10.dp))
            unmatched.forEachIndexed { i, (course, _) ->
                if (i > 0) FlowHairline()
                FlowRow(course.fullName, "Not in your timetable", subtitleColor = c.tints.amber.text, leading = { CourseDot(null) }) {
                    VButton("Choose", { picking = listOf(course) }, variant = ButtonVariant.Outline, size = ButtonSize.Sm)
                }
            }
            hidden.forEachIndexed { i, (course, _) ->
                if (i > 0 || unmatched.isNotEmpty()) FlowHairline()
                FlowRow(course.fullName, "Hidden, not shown anywhere", leading = { VIcon(RemixIcons.EyeOffLine, size = 18.dp, tint = c.textMuted) }) {
                    SettingsLink("Show", { scope.launch { graph.moodleRepository.setOverride(course.id, null) } })
                }
            }
        }
        if (snap.courses.isEmpty()) {
            FlowRow("No current courses", "Moodle lists no current courses for you.", leading = { VIcon(RemixIcons.BookOpenLine, size = 18.dp, tint = c.textSecondary) })
        }

        CoursePicker(picking, timetable, snap.overrides, current = picking.firstOrNull()?.let { matchCourse(it, events, snap.overrides) }, onDismiss = { picking = emptyList() }) { courses, key ->
            scope.launch { for (course in courses) graph.moodleRepository.setOverride(course.id, key) }
            picking = emptyList()
        }
    }
}

/** What the picker can set: a timetable course key, "" to hide, or null to match automatically. */
private const val Hide = ""

/** Which timetable course some Moodle courses (one, or a lecture and its seminar) are, or hide them. A floating sheet over the list. */
@Composable
private fun CoursePicker(
    courses: List<MoodleCourse>,
    timetable: List<TimetableCourse>,
    overrides: Map<Long, String>,
    current: String?,
    onDismiss: () -> Unit,
    onPick: (List<MoodleCourse>, String?) -> Unit,
) {
    var shown by remember { mutableStateOf<List<MoodleCourse>>(emptyList()) }
    if (courses.isNotEmpty()) shown = courses
    val m = shown.firstOrNull() ?: return
    val c = Vectra.colors
    var choice by remember(m.id) { mutableStateOf(if (overrides[m.id] == Hide) Hide else current) }
    VSheet(open = courses.isNotEmpty(), onDismiss = onDismiss, title = m.fullName, onExited = { shown = emptyList() }, floating = true, size = SheetSize.Fit) {
        FlowNav(null)
        FlowEyebrow("Moodle course")
        FlowTitle(moodleDisplayTitle(m.fullName), if (shown.size > 1) "Which course in your timetable are its ${shown.size} Moodle courses?" else "Which course in your timetable is it?")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            PickRow("Hide this course", "Not shown anywhere in Vectra", choice == Hide, { VIcon(RemixIcons.EyeOffLine, size = 18.dp, tint = c.textMuted) }) { choice = Hide }
            timetable.forEach { t ->
                FlowHairline()
                PickRow(t.name, null, choice in t.keys, { CourseDot(t.color) }) { if (choice !in t.keys) choice = t.key }
            }
            FlowHairline()
            PickRow("Match automatically", "By course code, then by name", choice == null, { VIcon(RemixIcons.RefreshLine, size = 18.dp, tint = c.textMuted) }) { choice = null }
        }
        FlowActions(secondary = { VButton("Cancel", onDismiss, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
            VButton("Save", { onPick(shown, if (choice == current && shown.none { overrides[it.id] != null }) null else choice) }, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg)
        }
    }
}

@Composable
private fun PickRow(title: String, subtitle: String?, selected: Boolean, leading: @Composable () -> Unit, onClick: () -> Unit) {
    FlowRow(
        title,
        subtitle,
        Modifier.semantics { this.selected = selected }.tappable(role = Role.RadioButton, onClick = onClick),
        leading = leading,
    ) { Radio(selected) }
}

@Composable
private fun Radio(on: Boolean) {
    val c = Vectra.colors
    Box(
        Modifier.size(22.dp).border(if (on) 6.dp else 1.5.dp, if (on) c.accentPrimary else c.borderSubtle, CircleShape)
            .background(if (on) Color.White else Color.Transparent, CircleShape),
        contentAlignment = Alignment.Center,
    ) {}
}
