package dev.southstar21.vectra.features.coursetracker

/*
 * Parts that replace others instead of adding to them: a retake of the midterm, a make-up exam, a
 * comprehensive exam for students who failed the midterm. A replacement never adds to the grade.
 * When it counts, its result stands in for the parts it replaces, with their share of the grade
 * (or their points); when it doesn't, it is left out. A retake "if you fail" of a part Vectra split
 * into pieces (Midterm exam 1 and 2 of "Midterm exams (2 x 45 points)") stands in for the pieces
 * failed, or else the ones missed: a midterm passed keeps counting. A must-pass part that was failed doesn't fail
 * the course while a replacement for it is still ahead: the grade waits on the replacement.
 *
 * The grade itself is then worked out as for any course, from the parts and items left after the
 * replacements: see [resolveReplacements] and calculatePointsSummary.
 */

/** When a replacement counts instead of the parts it replaces. */
internal object ReplaceRule {
    /** Only for students who failed or missed them; once taken, it counts. */
    const val IfFailed = "ifFailed"

    /** Open to everyone: the better result counts. */
    const val IfBetter = "ifBetter"

    /** Open to everyone: once taken, it counts, even when it is lower. */
    const val Always = "always"

    val All = setOf(IfFailed, IfBetter, Always)
}

/** Where a replacement stands. */
internal enum class ReplacementState {
    /** Taken, and its result counts instead of the parts it replaces. */
    Counted,

    /** A must-pass part it replaces was failed: the course now depends on it. */
    Needed,

    /** A part it replaces went below a pass; taking it would count instead. */
    Possible,

    /** Nothing calls for it yet. */
    Waiting,

    /** Taken, but it doesn't count: what it replaces was passed, or went better. */
    NotCounted,
}

internal data class ReplacementStatus(
    val component: GradeComponent,
    val state: ReplacementState,
    /** The parts it counts (or would count) instead of, as the syllabus names them. */
    val instead: List<GradeComponent>,
)

/** What the replacements came to, for showing next to the parts. */
internal data class ReplacementOutcome(
    val statuses: List<ReplacementStatus>,
    /** Parts whose result a counted replacement took over: part id to the replacement. */
    val replacedBy: Map<String, GradeComponent>,
    /** Must-pass parts failed whose result waits on a replacement: part id to the ones that can fix it. */
    val waitingOn: Map<String, List<GradeComponent>>,
    /** The best grade possible after the replacements that count or are needed, when one caps it. */
    val gradeCap: Int?,
    /** The replacement whose maxGrade is [gradeCap]. */
    val capBy: GradeComponent? = null,
    /** Counted replacements whose result their maxPercent held down. */
    val heldDown: List<GradeComponent> = emptyList(),
) {
    val needed: List<ReplacementStatus> get() = statuses.filter { it.state == ReplacementState.Needed }

    fun statusOf(id: String): ReplacementStatus? = statuses.firstOrNull { it.component.id == id }
}

/** The course with its replacements settled: what the grade is worked out from. */
internal class ResolvedParts(
    val assessments: List<AssessmentItem>,
    /** Ordinary parts, and replacements that count (with the share or points of what they replaced). */
    val components: List<GradeComponent>,
    val assign: (AssessmentItem) -> GradeComponent?,
    val outcome: ReplacementOutcome,
)

/** Must-pass without a stated minimum, and the line a retake "if you fail" is measured by: half. */
private const val PassDefaultPercent = 50.0
private const val Epsilon = 1e-9

/** A piece of a split part: the part's id and a number ("syllabus-2-1", see CombinedParts.kt). */
private val PieceId = Regex("""^(.+-\d+)-\d+$""")

/** One part of the grade as it stands: an ordinary part, or a replacement with what it absorbed. */
private class Slot(
    /** The ids it covers: its own and, for a counted replacement, every part it took over. */
    val members: Set<String>,
    val source: GradeComponent,
    val rate: Double?,
    val failed: Boolean,
    val belowPass: Boolean,
    val mustPass: Boolean,
    val minPass: Double?,
    val weight: Double?,
    val points: Double?,
    /** Items' points scale and earned-points cap, for a counted replacement worth what it replaced. */
    val scale: Double = 1.0,
    val cap: Double = 1.0,
) {
    /** Replacements this failed must-pass part waits on. */
    val waitingOn = mutableListOf<GradeComponent>()
}

/**
 * Which replacements count, in the syllabus's order (a replacement may replace an earlier one: a
 * retake of the comprehensive exam), and the parts and items the grade is worked out from.
 *
 * - [ReplaceRule.IfFailed]: counts once taken, when a part it replaces is below a pass or missing.
 *   Taken while they were passed, it doesn't count.
 * - [ReplaceRule.IfBetter]: counts when its result beats theirs (or one of them is missing).
 * - [ReplaceRule.Always]: counts once taken.
 * - It inherits the must-pass minimum of what it replaces, and its own caps (maxPercent on its
 *   result, maxGrade on the course grade).
 * - Not taken yet while a must-pass part it replaces is failed: needed, and that part waits on it
 *   rather than failing the course; its grade is capped by the replacement's maxGrade already.
 */
internal fun resolveReplacements(assessments: List<AssessmentItem>, components: List<GradeComponent>): ResolvedParts =
    Resolver(assessments, components).run()

/** One pass over the parts in the syllabus's order; see [resolveReplacements]. */
private class Resolver(private val assessments: List<AssessmentItem>, private val components: List<GradeComponent>) {
    private val owner = assessments.associateWith { componentFor(it, components) }
    private val scores = componentScores(assessments, components) { owner[it] }.associateBy { it.component.id }
    private val index = components.withIndex().associate { (i, c) -> c.id to i }

    /** A replacement's valid targets: known parts other than itself, earlier replacements only (no loops). */
    private val targets: List<List<String>> = run {
        val claims = components.map { c -> c.replaces.any { it in index && it != c.id } }
        components.mapIndexed { i, c ->
            c.replaces.filter { t -> index[t].let { j -> j != null && j != i && (!claims[j] || j < i) } }.distinct()
        }
    }
    private val slots = mutableListOf<Slot>()
    private val statuses = mutableListOf<ReplacementStatus>()
    private val replacedBy = mutableMapOf<String, GradeComponent>()
    private var cap: Int? = null
    private var capBy: GradeComponent? = null
    private val heldDown = mutableListOf<GradeComponent>()

    fun run(): ResolvedParts {
        components.forEachIndexed { i, c -> if (targets[i].isEmpty()) slots += ordinarySlot(c) }
        components.forEachIndexed { i, r -> if (targets[i].isNotEmpty()) settle(r, targets[i]) }
        return result()
    }

    private fun ordinarySlot(c: GradeComponent): Slot {
        val s = scores.getValue(c.id)
        val must = c.isMustPass == true
        val min = c.minPassPercent ?: PassDefaultPercent
        return Slot(
            setOf(c.id), c, s.rate, s.failed,
            belowPass = s.failed || (!must && s.rate != null && s.rate < min - Epsilon),
            mustPass = must, minPass = c.minPassPercent, weight = c.weightPercent, points = c.maxPoints,
        )
    }

    private fun capAt(r: GradeComponent) {
        val grade = r.maxGrade ?: return
        val current = cap
        if (current == null || grade < current) {
            cap = grade
            capBy = r
        }
    }

    /** Where replacement [r] stands, and when it counts, the slot it makes of what it replaces. */
    private fun settle(r: GradeComponent, ids: List<String>) {
        val all = slots.filter { s -> s.members.any { it in ids } }
        val hit = if (r.replaceRule == ReplaceRule.IfBetter || r.replaceRule == ReplaceRule.Always) all else failedPieces(all, ids)
        val named = if (hit.size == all.size) ids else ids.filter { id -> hit.any { id in it.members } }
        val instead = named.map { components[index.getValue(it)] }
        val own = scores.getValue(r.id)
        val limit = r.maxPercent?.takeIf { it in 0.0..100.0 }
        val rate = own.rate?.let { if (limit != null) minOf(it, limit) else it }
        val state = when {
            // What it replaces isn't counted itself (an earlier retake that didn't count).
            hit.isEmpty() -> ReplacementState.Waiting
            rate == null -> untaken(r, hit)
            counts(r, rate, hit) -> ReplacementState.Counted
            else -> ReplacementState.NotCounted
        }
        if (state == ReplacementState.Counted) apply(r, own, rate!!, limit, hit)
        statuses += ReplacementStatus(r, state, instead)
    }

    /** Not taken: needed when a must-pass part it replaces failed (that part then waits on it). */
    private fun untaken(r: GradeComponent, hit: List<Slot>): ReplacementState {
        val failed = hit.filter { it.failed }
        if (failed.isEmpty()) return if (hit.any { it.belowPass }) ReplacementState.Possible else ReplacementState.Waiting
        failed.forEach { it.waitingOn += r }
        capAt(r)
        return ReplacementState.Needed
    }

    private fun counts(r: GradeComponent, rate: Double, hit: List<Slot>): Boolean {
        val anyMissing = hit.any { it.rate == null }
        return when (r.replaceRule) {
            ReplaceRule.Always -> true
            ReplaceRule.IfBetter -> anyMissing || rate > combinedRate(hit) + Epsilon
            else -> anyMissing || hit.any { it.belowPass }
        }
    }

    private fun apply(r: GradeComponent, own: ComponentScore, rate: Double, limit: Double?, hit: List<Slot>) {
        val mustPass = r.isMustPass == true || hit.any { it.mustPass }
        val minPass = r.minPassPercent ?: hit.firstNotNullOfOrNull { it.minPass } ?: PassDefaultPercent
        // Its own failure, measured like the parts': by its rate, or (points known) once out of reach.
        val judged = r.copy(isMustPass = mustPass, minPassPercent = minPass)
        val failed = mustPass && componentScores(own.items, listOf(judged)) { judged }.single().failed
        val points = hit.mapNotNull { it.points }.takeIf { it.isNotEmpty() }?.sum()
        val ownMax = r.maxPoints ?: own.items.filter { it.isScored && it.maxPoints > 0 }.sumOf { it.maxPoints }.takeIf { it > 0 }
        val ownRate = own.rate ?: rate
        // How much of its result counts, when its maxPercent holds it down.
        val held = limit?.takeIf { ownRate > it }?.let { it / ownRate }
        slots.removeAll(hit)
        slots += Slot(
            members = hit.flatMap { it.members }.toSet() + r.id,
            source = r,
            rate = rate,
            failed = failed,
            belowPass = failed || rate < minPass - Epsilon,
            mustPass = mustPass,
            minPass = minPass,
            weight = hit.mapNotNull { it.weight }.takeIf { it.isNotEmpty() }?.sum(),
            points = points,
            scale = if (points != null && ownMax != null) points / ownMax else 1.0,
            cap = held ?: 1.0,
        )
        record(r, hit, held != null)
    }

    /** What a counted replacement took over, whether its maxPercent held it down, and its cap. */
    private fun record(r: GradeComponent, hit: List<Slot>, held: Boolean) {
        hit.flatMap { it.members }.forEach { replacedBy[it] = r }
        if (held) heldDown += r
        capAt(r)
    }

    /**
     * Of the slots a retake "if you fail" would take over, the pieces of a split part that call for
     * it: those below a pass, else those missed, else (all passed) all of them, so it doesn't count.
     * Whole parts are left as they are: the syllabus named each one it replaces.
     */
    private fun failedPieces(hit: List<Slot>, ids: List<String>): List<Slot> {
        val parents = ids.groupBy { pieceOf(it) }.filter { (p, pieces) -> p != null && p !in index && pieces.size >= 2 }.keys
        if (parents.isEmpty()) return hit
        val pieces = hit.filter { s -> s.members.size == 1 && pieceOf(s.members.single()) in parents }
        val kept = pieces.groupBy { pieceOf(it.members.single()) }.values.flatMap { group ->
            group.filter { it.belowPass }.ifEmpty { group.filter { it.rate == null } }.ifEmpty { group }
        }.toSet()
        return hit.filter { it !in pieces || it in kept }
    }

    private fun pieceOf(id: String): String? = PieceId.find(id)?.groupValues?.get(1)

    /** The parts and items the grade is worked out from; a failed part waiting on a retake is left out. */
    private fun result(): ResolvedParts {
        val standing = slots.filter { it.waitingOn.isEmpty() }
        val effective = standing.associate { it.source.id to it.effectivePart() }
        val bySource = standing.associateBy { it.source.id }
        val assigned = mutableMapOf<AssessmentItem, GradeComponent?>()
        val items = assessments.mapNotNull { item ->
            val part = owner[item]
            val slot = part?.let { bySource[it.id] }
            when {
                part == null -> item.also { assigned[it] = null }
                slot == null -> null
                else -> slot.moved(item).also { assigned[it] = effective.getValue(part.id) }
            }
        }
        return ResolvedParts(
            assessments = items,
            components = components.mapNotNull { effective[it.id] },
            assign = { assigned[it] },
            outcome = ReplacementOutcome(
                statuses = statuses,
                replacedBy = replacedBy,
                waitingOn = slots.filter { it.waitingOn.isNotEmpty() }.associate { it.source.id to it.waitingOn.toList() },
                gradeCap = cap,
                capBy = capBy,
                heldDown = heldDown.toList(),
            ),
        )
    }
}

/** The part as the grade sees it: a counted replacement with the share and points of what it replaced. */
private fun Slot.effectivePart(): GradeComponent =
    if (members.size == 1 && source.replaces.isEmpty()) {
        source
    } else {
        source.copy(
            weightPercent = weight,
            maxPoints = points,
            isMustPass = mustPass.takeIf { it },
            minPassPercent = minPass.takeIf { mustPass },
            replaces = emptyList(),
            replaceRule = null,
            maxGrade = null,
            maxPercent = null,
        )
    }

/** An item of this slot, its points scaled to what the slot is worth and capped. */
private fun Slot.moved(item: AssessmentItem): AssessmentItem =
    if (scale == 1.0 && cap == 1.0) {
        item
    } else {
        item.copy(
            earnedPoints = item.earnedPoints * scale * cap,
            maxPoints = item.maxPoints * scale,
            minPassPoints = item.minPassPoints?.times(scale),
        )
    }

/** How the graded parts went together: by their shares, else their points, else evenly. */
private fun combinedRate(slots: List<Slot>): Double {
    val graded = slots.filter { it.rate != null }
    if (graded.isEmpty()) return 0.0
    val weights = graded.map { it.weight ?: it.points ?: 1.0 }
    val total = weights.sum()
    return if (total <= 0) graded.sumOf { it.rate!! } / graded.size else graded.indices.sumOf { graded[it].rate!! * weights[it] } / total
}
