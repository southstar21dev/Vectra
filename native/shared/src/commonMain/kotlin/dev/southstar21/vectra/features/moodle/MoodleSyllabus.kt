package dev.southstar21.vectra.features.moodle

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.Spinner
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VInput
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.components.beamBorder
import dev.southstar21.vectra.core.designsystem.components.rememberBeam
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.plannerCard
import dev.southstar21.vectra.core.designsystem.theme.tappable
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.network.PocketBaseException
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.features.coursetracker.SyllabusClient
import dev.southstar21.vectra.features.coursetracker.SyllabusComponent
import dev.southstar21.vectra.features.coursetracker.SyllabusRules
import dev.southstar21.vectra.features.coursetracker.formatNumber
import dev.southstar21.vectra.features.coursetracker.parseFiniteNumber
import dev.southstar21.vectra.features.coursetracker.replacementCapText
import dev.southstar21.vectra.features.coursetracker.replacementRuleText
import dev.southstar21.vectra.features.linking.FlowActions
import dev.southstar21.vectra.features.linking.FlowEyebrow
import dev.southstar21.vectra.features.linking.FlowHairline
import dev.southstar21.vectra.features.linking.FlowIcon
import dev.southstar21.vectra.features.linking.FlowLabel
import dev.southstar21.vectra.features.linking.FlowNav
import dev.southstar21.vectra.features.linking.FlowRow
import dev.southstar21.vectra.features.linking.FlowTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Radius.Card's corner, for the beam to follow. */
private val CardCorner = 22.dp

/** The server reads files up to 8 MiB each, 16 MiB together. */
private const val MaxSyllabusBytes = 8L shl 20
private const val MaxSyllabusTotalBytes = 16L shl 20

private sealed interface SyllabusStep {
    data object Finding : SyllabusStep
    data class Pick(val files: List<SyllabusFile>) : SyllabusStep
    class Reading(val progress: SyllabusProgress) : SyllabusStep
    data class Review(val files: List<SyllabusFile>, val rules: SyllabusRules) : SyllabusStep
    data class Failed(val title: String, val body: String, val files: List<SyllabusFile>) : SyllabusStep
}


/**
 * The card that offers to read the course's grading rules from its syllabus on Moodle, and the
 * sheet that does it. [applied]: the rules came from a syllabus before (the card then offers to
 * read it again).
 */
@Composable
internal fun MoodleSyllabusCard(graph: AppGraph, courseIds: List<Long>, courseName: String, applied: Boolean, onApply: (SyllabusRules) -> Unit) {
    val c = Vectra.colors
    var open by remember { mutableStateOf(false) }
    // The beam marks the card as an AI feature.
    val beam = rememberBeam(periodMs = 3400)
    Column(Modifier.fillMaxWidth().plannerCard().beamBorder(beam, CardCorner, c.isDark, strength = 0.85f).padding(18.dp)) {
        VText(
            if (applied) "Rules from the syllabus" else "Grading rules from the syllabus",
            style = vtext(TypeScale.BodyLarge, Weight.Extrabold),
            color = c.textPrimary,
        )
        VText(
            if (applied) "The weights, cutoffs and absence limit here came from the course's syllabus. Read it again if it changed."
            else "Vectra can read the weights, grade cutoffs and absence limit from the syllabus on Moodle. You check them before anything changes.",
            Modifier.padding(top = 4.dp),
            vtext(TypeScale.Caption),
            c.textSecondary,
        )
        VButton(
            if (applied) "Read it again" else "Read the syllabus",
            { open = true },
            Modifier.padding(top = 14.dp).fillMaxWidth(),
            ButtonVariant.Outline,
            icon = RemixIcons.FileTextLine,
        )
    }
    SyllabusSheet(graph, open, courseIds, courseName, onDismiss = { open = false }) { rules ->
        onApply(rules)
        open = false
    }
}

@Composable
private fun SyllabusSheet(
    graph: AppGraph,
    open: Boolean,
    courseIds: List<Long>,
    courseName: String,
    onDismiss: () -> Unit,
    onApply: (SyllabusRules) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client = remember(graph) { SyllabusClient(graph.pb) }
    var step by remember { mutableStateOf<SyllabusStep>(SyllabusStep.Finding) }
    val reduceMotion = Vectra.reduceMotion

    fun read(chosen: List<SyllabusFile>, files: List<SyllabusFile>) {
        step = SyllabusStep.Reading(SyllabusProgress(chosen))
        scope.launch {
            val result = runSuspendCatching {
                val got = mutableListOf<ByteArray>()
                for (file in chosen) {
                    got += file.text?.encodeToByteArray() ?: graph.moodleApi.download(file.material, graph.links, MaxSyllabusBytes)
                    if (got.sumOf { it.size.toLong() } > MaxSyllabusTotalBytes) throw SyllabusTooLarge()
                    step = SyllabusStep.Reading(SyllabusProgress(chosen, got.toList()))
                }
                val documents = chosen.zip(got) { f, bytes -> syllabusDocument(f, bytes) }
                client.read(documents, courseName).also { rules ->
                    // What was found ticks off on the page before the rules show.
                    if (rules.isSyllabus && rules.hasRules) {
                        step = SyllabusStep.Reading(SyllabusProgress(chosen, got.toList(), rules))
                        delay(syllabusRevealMs(reduceMotion))
                    }
                }
            }
            if (step !is SyllabusStep.Reading) return@launch
            val rules = result.getOrNull()
            step = when {
                rules != null && rules.isSyllabus && rules.hasRules -> SyllabusStep.Review(chosen, rules)
                rules != null -> SyllabusStep.Failed(
                    "No grading rules in it",
                    "${fileNames(chosen).replaceFirstChar { it.uppercase() }} ${if (chosen.size == 1) "doesn't" else "don't"} say how the course is graded. If other files are the syllabus, choose them.",
                    files,
                )
                else -> failure(result.exceptionOrNull(), files)
            }
        }
    }

    fun start() {
        step = SyllabusStep.Finding
        scope.launch {
            val files = runSuspendCatching { graph.moodleRepository.syllabusCandidates(courseIds) }.getOrNull()
            // Each Moodle course's file named like a syllabus is read straight away, together; otherwise the student chooses.
            val sure = files?.let(::sureSyllabi).orEmpty()
            when {
                files == null -> step = SyllabusStep.Failed("Couldn't reach Moodle", "Vectra couldn't get the files of all of this course's Moodle pages. Check your connection and try again.", emptyList())
                files.isEmpty() -> step = SyllabusStep.Failed("No syllabus on Moodle", "Vectra found no syllabus file, page or grading text on the course's Moodle pages. You can still set the rules by hand on the Rules tab.", emptyList())
                sure.isNotEmpty() -> read(sure, files)
                else -> step = SyllabusStep.Pick(files)
            }
        }
    }

    LaunchedEffect(open) { if (open) start() }

    VSheet(open = open, onDismiss = onDismiss, title = "Syllabus", floating = true, size = SheetSize.Fit) {
        FlowNav(null)
        FlowEyebrow("From the syllabus")
        when (val s = step) {
            SyllabusStep.Finding -> Waiting("Looking for the syllabus", "Checking the course's files on Moodle.")
            is SyllabusStep.Reading -> SyllabusReadingView(s.progress)
            is SyllabusStep.Pick -> {
                FlowTitle(
                    "Which files are the syllabus?",
                    "Vectra couldn't tell from the names. Choose the ones that say how the course is graded; the lecture's and the seminar's are read together.",
                )
                FilePicker(s.files, onCancel = onDismiss) { read(it, s.files) }
            }
            is SyllabusStep.Failed -> {
                FlowTitle(s.title, s.body)
                if (s.files.isNotEmpty()) {
                    FilePicker(s.files, onCancel = onDismiss) { read(it, s.files) }
                } else {
                    FlowActions(secondary = { VButton("Close", onDismiss, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
                        VButton("Try again", ::start, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg)
                    }
                }
            }
            is SyllabusStep.Review -> Review(s.files, s.rules, onDismiss, onApply)
        }
    }
}

private class SyllabusTooLarge : Exception("The files are too large to read together.")

private fun failure(e: Throwable?, files: List<SyllabusFile>): SyllabusStep.Failed = when {
    e is SyllabusTooLarge -> SyllabusStep.Failed("Too large to read together", "Choose fewer files, up to 16 MB in all.", files)
    e is PocketBaseException && e.status == 429 -> SyllabusStep.Failed("That's enough for today", "You've read a lot of syllabi today. Try again tomorrow.", emptyList())
    e is PocketBaseException && e.status == 422 -> SyllabusStep.Failed("Couldn't read the files", "They may be scans or not a syllabus. If other files are the syllabus, choose them.", files)
    e is PocketBaseException && (e.status == 503 || e.status == 404) -> SyllabusStep.Failed("Not available yet", "Reading syllabi isn't switched on for this server.", emptyList())
    e is MoodleException -> SyllabusStep.Failed("Couldn't get the file", e.message ?: "Moodle didn't hand over the file.", files)
    else -> SyllabusStep.Failed("Couldn't read the syllabus", "Check your connection and try again.", files)
}

@Composable
private fun Waiting(title: String, body: String) {
    FlowTitle(title, body)
    Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) { Spinner() }
}

/** The course's files to tick (the lecture's and the seminar's together), and "Read" for the ticked ones. */
@Composable
private fun ColumnScope.FilePicker(files: List<SyllabusFile>, onCancel: () -> Unit, onRead: (List<SyllabusFile>) -> Unit) {
    val c = Vectra.colors
    val ticked = remember(files) { mutableStateListOf<SyllabusFile>() }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        files.take(MaxFiles).forEachIndexed { i, f ->
            if (i > 0) FlowHairline()
            val on = f in ticked
            val full = !on && ticked.size >= MaxSyllabusFiles
            FlowRow(
                f.label,
                pickDetail(f),
                Modifier.semantics { selected = on }.tappable(role = Role.Checkbox, enabled = !full, onClick = { if (on) ticked.remove(f) else ticked.add(f) }),
                leading = { FlowIcon(if (f.format == SyllabusFormat.Pdf) RemixIcons.FilePdf2Line else RemixIcons.FileTextLine) },
            ) { Tick(on, c.accentPrimary, c.borderSubtle) }
        }
    }
    FlowActions(secondary = { VButton("Cancel", onCancel, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
        VButton(
            when (ticked.size) {
                0 -> "Read"
                1 -> "Read 1 file"
                else -> "Read ${ticked.size} files"
            },
            { onRead(files.filter { it in ticked }) },
            Modifier.weight(1f),
            ButtonVariant.Primary,
            ButtonSize.Lg,
            enabled = ticked.isNotEmpty(),
        )
    }
}

@Composable
private fun Tick(on: Boolean, accent: Color, border: Color) {
    Box(
        Modifier.size(22.dp).clip(CircleShape).then(if (on) Modifier.background(accent) else Modifier.border(1.5.dp, border, CircleShape)),
        contentAlignment = Alignment.Center,
    ) { if (on) VIcon(RemixIcons.CheckLine, size = 14.dp, tint = Color.White) }
}

private const val MaxFiles = 30

/** The most points a part can be worth here; anything above is a typo. */
private const val MaxComponentPoints = 10_000.0

private fun kindLine(kind: String, byPoints: Boolean): String = when (kind) {
    "exam" -> if (byPoints) "Exam" else "Exam, counts by its share"
    "quiz" -> "Quizzes, pooled by points"
    "homework" -> "Homework, pooled by points"
    "project" -> "Project"
    "presentation" -> "Presentation"
    "participation" -> "Participation"
    else -> "Pooled by points"
}

/** What was read, with each weight open to a fix; nothing is saved until "Use these rules". */
@Composable
private fun ColumnScope.Review(files: List<SyllabusFile>, rules: SyllabusRules, onDismiss: () -> Unit, onApply: (SyllabusRules) -> Unit) {
    val c = Vectra.colors
    // A course graded by points is checked in points, a weighted one in shares; never converted.
    val byPoints = rules.byPoints
    val values = remember(rules) {
        mutableStateListOf(*rules.components.map { (if (byPoints) it.points else it.weightPercent)?.let(::formatNumber).orEmpty() }.toTypedArray())
    }
    val edited = rules.copy(
        components = rules.components.mapIndexed { i, comp ->
            val v = parseFiniteNumber(values[i])
            if (byPoints) comp.copy(points = v?.coerceIn(0.0, MaxComponentPoints)) else comp.copy(weightPercent = v?.coerceIn(0.0, 100.0))
        },
    )
    // Retakes and other replacements stand in for parts, so they never add to the totals.
    val total = edited.ordinary.mapNotNull { it.weightPercent }.sum()
    val pointsTotal = edited.ordinary.mapNotNull { it.points }.sum()

    FlowTitle("Check these rules", "Read from ${fileNames(files)}. Fix anything that's off; your grade is worked out from them.")
    var order = 0
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        if (rules.components.isNotEmpty()) {
            Revealed(order++) {
                FlowLabel(
                    "Graded parts",
                    trailing = when {
                        byPoints -> "${formatNumber(roundTo1(pointsTotal))} points"
                        edited.weightsAddUp -> "100%"
                        else -> "${formatNumber(roundTo1(total))}% of 100"
                    },
                )
            }
            rules.components.forEachIndexed { i, comp ->
                Revealed(order++) {
                    Column {
                        if (i > 0) FlowHairline()
                        if (comp.isReplacement) ReplacementRow(comp) else ComponentRow(comp, byPoints, values[i]) { values[i] = it }
                    }
                }
            }
            if (!byPoints && !edited.weightsAddUp && total > 0) {
                VText(
                    "The parts add up to ${formatNumber(roundTo1(total))}%. Check the syllabus; parts without a share don't count.",
                    Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                    vtext(TypeScale.Caption),
                    c.tints.amber.text,
                )
            }
        }
        Revealed(order++) {
            Column {
                FlowLabel("Grade cutoffs", Modifier.padding(top = 10.dp))
                val base = edited.pointsBase
                FlowRow(
                    cutoffsText(rules) ?: "Not in the syllabus",
                    when {
                        !rules.hasScale || (rules.scaleInPoints && base == null) -> "Your cutoffs stay as they are."
                        base != null -> "Your points are counted out of ${formatNumber(base)}${if (pointsTotal > base) ", the rest are bonus points" else ""}."
                        else -> null
                    },
                    leading = { FlowIcon(RemixIcons.AwardLine) },
                )
            }
        }
        Revealed(order++) {
            Column {
                FlowLabel("Attendance", Modifier.padding(top = 10.dp))
                FlowRow(
                    listOfNotNull(
                        rules.maxAbsences?.let { if (it == 1) "At most 1 absence" else "At most $it absences" },
                        rules.minAttendancePercent?.let { "At least ${formatNumber(it)}% attendance" },
                    ).joinToString(", ").ifEmpty { "Not in the syllabus" },
                    if (rules.maxAbsences == null && rules.minAttendancePercent == null) "Your absence limit stays as it is." else null,
                    leading = { FlowIcon(RemixIcons.CalendarCheckLine) },
                )
            }
        }
        if (rules.notes.isNotBlank()) {
            Revealed(order++) {
                Column {
                    FlowLabel("Also in the syllabus", Modifier.padding(top = 10.dp))
                    FlowRow(rules.notes, null, leading = { FlowIcon(RemixIcons.InformationLine) })
                }
            }
        }
    }
    FlowActions(secondary = { VButton("Cancel", onDismiss, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
        VButton("Use these rules", { onApply(edited) }, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg)
    }
}

/** A retake or comprehensive exam: what it replaces and when, with no share of its own to fix. */
@Composable
private fun ReplacementRow(comp: SyllabusComponent) {
    val sub = replacementRuleText(comp.replaceRule, comp.replaces) + replacementCapText(comp.maxGrade, comp.maxPercent)
    FlowRow(comp.name, sub, leading = { FlowIcon(RemixIcons.RepeatLine) }) {
        VIcon(RemixIcons.ArrowLeftRightLine, size = 18.dp, tint = Vectra.colors.textMuted)
    }
}

@Composable
private fun ComponentRow(comp: SyllabusComponent, byPoints: Boolean, value: String, onValue: (String) -> Unit) {
    val c = Vectra.colors
    val sub = buildList {
        add(kindLine(comp.kind, byPoints))
        if (comp.mustPass) add(comp.minPassPercent?.let { "must reach ${formatNumber(it)}%" } ?: "must pass")
    }.joinToString(", ")
    FlowRow(comp.name, sub, leading = { FlowIcon(if (comp.kind == "exam") RemixIcons.FileTextLine else RemixIcons.CheckboxCircleLine) }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            VInput(
                value,
                onValue,
                Modifier.width(64.dp),
                placeholder = "-",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
            VText(if (byPoints) "pts" else "%", style = vtext(TypeScale.Body, Weight.Semibold), color = c.textSecondary)
        }
    }
}

private fun roundTo1(v: Double): Double = kotlin.math.round(v * 10) / 10
