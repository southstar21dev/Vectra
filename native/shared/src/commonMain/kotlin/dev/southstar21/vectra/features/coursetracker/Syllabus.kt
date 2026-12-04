package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.network.PocketBaseClient
import dev.southstar21.vectra.core.network.VectraJson
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** A graded part of the course as a syllabus states it (the server's syllabus.Component). */
@Serializable
internal data class SyllabusComponent(
    val name: String,
    val kind: String = "other",
    val weightPercent: Double? = null,
    /** What it is worth, when the syllabus gives points (never converted from [weightPercent]). */
    val points: Double? = null,
    val mustPass: Boolean = false,
    val minPassPercent: Double? = null,
    val keywords: List<String> = emptyList(),
    /** Names of the components it stands in for (a retake, a comprehensive exam); empty for an ordinary part. */
    val replaces: List<String> = emptyList(),
    /** When it counts instead of them: none, ifFailed, ifBetter or always. */
    val replaceRule: String = "none",
    /** The best course grade once it counts, when the syllabus caps it. */
    val maxGrade: Int? = null,
    /** The most its result counts for, in percent of its own points, when capped. */
    val maxPercent: Double? = null,
) {
    /** A retake, make-up or comprehensive exam: never counted in the totals. */
    val isReplacement: Boolean get() = replaces.isNotEmpty()
}

/** The least that earns [grade]: a percentage of the course, or points, as the syllabus gives it. */
@Serializable
internal data class SyllabusCutoff(val grade: Int, val minPercent: Double? = null, val minPoints: Double? = null)

/** What a syllabus says about grading; anything it doesn't state is null or empty. */
@Serializable
internal data class SyllabusRules(
    val isSyllabus: Boolean = true,
    val courseName: String = "",
    val components: List<SyllabusComponent> = emptyList(),
    val gradingScale: List<SyllabusCutoff> = emptyList(),
    /** What a points-graded course is out of, without bonus points. */
    val totalPoints: Double? = null,
    val maxAbsences: Int? = null,
    val minAttendancePercent: Double? = null,
    val notes: String = "",
) {
    /** The parts that add up to the grade: all but retakes and other replacements. */
    val ordinary: List<SyllabusComponent> get() = components.filter { !it.isReplacement }

    /** Whether there is anything to apply. */
    val hasRules: Boolean
        get() = components.isNotEmpty() || gradingScale.size == 4 || maxAbsences != null || minAttendancePercent != null

    /** The weights add up to the whole grade (within rounding). */
    val weightsAddUp: Boolean
        get() = ordinary.mapNotNull { it.weightPercent }.sum().let { it in 99.5..100.5 }

    /** All four cutoffs, in one unit. */
    val hasScale: Boolean
        get() = gradingScale.size == 4 && gradingScale.map { it.grade }.toSet() == setOf(2, 3, 4, 5) &&
            (gradingScale.all { it.minPercent != null } || gradingScale.all { it.minPoints != null })

    val scaleInPoints: Boolean get() = hasScale && gradingScale.all { it.minPoints != null }

    /**
     * Graded by the total of points rather than by weighted shares: no part has a share, and the
     * parts or the cutoffs are in points.
     */
    val byPoints: Boolean
        get() = ordinary.none { it.weightPercent != null } && (scaleInPoints || ordinary.any { it.points != null })

    /**
     * What the tracker counts a points course out of. Cutoffs given in points up to 100 keep the
     * syllabus's own numbers (87 points is 87%), even when bonus points make more available; the
     * grade is the same whatever the base, since cutoffs are turned into percent of it.
     */
    val pointsBase: Double?
        get() {
            if (!byPoints) return null
            val stated = totalPoints?.takeIf { it > 0 } ?: ordinary.mapNotNull { it.points }.sum().takeIf { it > 0 }
            val highest = gradingScale.mapNotNull { it.minPoints }.maxOrNull()
            return when {
                highest == null -> stated
                highest <= DefaultCourseTotalPoints && (stated == null || stated >= DefaultCourseTotalPoints) -> DefaultCourseTotalPoints
                stated != null && stated >= highest -> stated
                else -> null
            }
        }
}

@Serializable
private data class SyllabusAnswer(val rules: SyllabusRules, val cached: Boolean = false)

/** Reads a syllabus with Vectra's server (POST /api/vectra/syllabus); only the document is sent. */
/** A syllabus to read: a PDF, a Word (.docx) file when [isWord], or plain [text]. */
internal class SyllabusDocument(val name: String, val bytes: ByteArray, val isWord: Boolean = false, val text: String? = null)

internal class SyllabusClient(private val pb: PocketBaseClient) {
    /**
     * Reads [documents] (one course's syllabus files, such as the lecture's and the seminar's)
     * together, in one go on the server.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun read(documents: List<SyllabusDocument>, courseName: String): SyllabusRules {
        val body = buildJsonObject {
            put(
                "documents",
                JsonArray(
                    documents.map { d ->
                        buildJsonObject {
                            put("name", JsonPrimitive(d.name))
                            when {
                                d.text != null -> put("text", JsonPrimitive(d.text))
                                d.isWord -> put("docx", JsonPrimitive(Base64.encode(d.bytes)))
                                else -> put("pdf", JsonPrimitive(Base64.encode(d.bytes)))
                            }
                        }
                    },
                ),
            )
            put("course", JsonPrimitive(courseName))
        }
        val answer = pb.send("/api/vectra/syllabus", HttpMethod.Post, body) as? JsonObject ?: error("Empty answer")
        return VectraJson.decodeFromJsonElement(SyllabusAnswer.serializer(), answer).rules
    }
}

/** The syllabus's rules on [identity]'s tracker, as the student confirmed them. */
internal fun applySyllabusRules(data: CourseTrackerData, identity: CourseIdentity, rules: SyllabusRules, now: String = nowIso()) =
    data.withTracker(identity, now) { t ->
        val base = rules.pointsBase
        val components = splitCombinedParts(syllabusComponents(rules), t.points.assessments, base ?: t.points.totalPoints)
        // Cutoffs in points become percent of what the course is counted out of.
        val scale = rules.gradingScale.takeIf { rules.hasScale && (!rules.scaleInPoints || base != null) }
            ?.map { GradingScaleTier(it.grade, (it.minPercent ?: (it.minPoints!! * 100 / base!!)).coerceIn(0.0, 100.0)) }
            ?.sortedByDescending { it.grade }?.plus(GradingScaleTier(1, 0.0))
            ?.takeIf { validateScaleOrder(it) == null }
        t.copy(
            settingsConfirmed = true,
            attendance = t.attendance.copy(
                maxAbsencesAllowed = rules.maxAbsences?.coerceAtLeast(0) ?: t.attendance.maxAbsencesAllowed,
                minAttendancePercent = rules.minAttendancePercent?.coerceIn(0.0, 100.0) ?: t.attendance.minAttendancePercent,
            ),
            points = t.points.copy(
                components = components,
                // A points course counts its items' points out of the base; a weighted one by shares.
                useWeightedCategories = if (rules.byPoints) false else t.points.useWeightedCategories || components.any { it.weightPercent != null },
                totalPoints = base ?: t.points.totalPoints,
                gradingScale = scale ?: t.points.gradingScale,
            ),
        )
    }

/** The syllabus's parts as the tracker keeps them, replacements by id ("syllabus-2"). */
private fun syllabusComponents(rules: SyllabusRules): List<GradeComponent> {
    // Replacements name their parts; the tracker refers to them by id.
    val ids = rules.components.withIndex().reversed().associate { (i, c) -> nameKey(c.name) to "syllabus-${i + 1}" }
    return rules.components.mapIndexed { i, c ->
        val replaces = c.replaces.mapNotNull { ids[nameKey(it)] }.filter { it != "syllabus-${i + 1}" }.distinct()
        GradeComponent(
            id = "syllabus-${i + 1}",
            name = c.name.trim(),
            kind = c.kind,
            weightPercent = c.weightPercent?.coerceIn(0.0, 100.0),
            maxPoints = c.points?.takeIf { it > 0 },
            isMustPass = c.mustPass.takeIf { it },
            minPassPercent = c.minPassPercent?.coerceIn(0.0, 100.0)?.takeIf { c.mustPass },
            keywords = c.keywords,
            replaces = replaces,
            replaceRule = c.replaceRule.takeIf { replaces.isNotEmpty() && it in ReplaceRule.All } ?: ReplaceRule.IfFailed.takeIf { replaces.isNotEmpty() },
            maxGrade = c.maxGrade?.takeIf { replaces.isNotEmpty() && it in 2..4 },
            maxPercent = c.maxPercent?.takeIf { replaces.isNotEmpty() && it in 0.0..100.0 },
        )
    }.filter { it.name.isNotEmpty() }
}

private fun nameKey(name: String): String = name.trim().lowercase().split(Regex("\\s+")).joinToString(" ")
