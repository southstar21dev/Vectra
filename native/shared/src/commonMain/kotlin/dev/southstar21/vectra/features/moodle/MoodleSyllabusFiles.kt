package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.vault.Links

/** Names a syllabus goes by, in English and Hungarian; the first ones are the surest. */
private val SyllabusWords = listOf(
    "syllabus", "tematika", "tantárgyi program", "tantárgyleírás", "tárgyleírás", "course description",
    "course outline", "course information", "course guide", "kurzusleírás", "követelmény", "requirements", "adatlap",
)

/**
 * What a syllabus can be on Moodle: a PDF or Word (.docx) file, a Moodle page ([Html], its
 * HTML downloaded and sent as text) or text written on the course page itself ([Text]).
 */
internal enum class SyllabusFormat { Pdf, Docx, Html, Text }

private const val DocxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

/**
 * What kind of syllabus file [m] is, or null when it is no downloadable PDF or Word (.docx) file
 * or Moodle page.
 */
internal fun syllabusFormat(m: MoodleMaterial): SyllabusFormat? {
    if (m.fileUrl.isEmpty()) return null
    if (m.kind == "page") return SyllabusFormat.Html
    if (m.kind != "resource") return null
    val name = m.fileName.lowercase()
    return when {
        m.mimeType == "application/pdf" || name.endsWith(".pdf") -> SyllabusFormat.Pdf
        m.mimeType == DocxMime || name.endsWith(".docx") -> SyllabusFormat.Docx
        else -> null
    }
}

internal fun isPdf(m: MoodleMaterial): Boolean = syllabusFormat(m) == SyllabusFormat.Pdf

/** How surely [m] is the course's syllabus by its name: 0 when nothing hints at it. */
internal fun syllabusScore(m: MoodleMaterial): Int {
    val text = "${m.name} ${m.fileName}".lowercase().replace('_', ' ').replace('-', ' ')
    val i = SyllabusWords.indexOfFirst { it in text }
    return if (i < 0) 0 else SyllabusWords.size - i
}

/** Words a grading section uses, in English and Hungarian. */
private val GradingWords = listOf(
    "grade", "grading", "assessment", "evaluation", "exam", "midterm", "final", "points", "attendance", "absence",
    "értékelés", "érdemjegy", "jegy", "vizsga", "zárthelyi", "zh", "pont", "pontszám", "jelenlét", "hiányzás", "%",
)

/** Grading words that are the start of unrelated ones ("jegyzet" is notes, "pontosan" exactly): whole words only. */
private val WholeWords = setOf("zh", "jegy", "pont")

/** How many different grading words [text] uses. */
internal fun gradingHits(text: String): Int {
    val t = text.lowercase()
    val words = buildString { for (ch in t) append(if (ch.isLetter()) ch else ' ') }.split(' ').toSet()
    return GradingWords.count { w -> if (w in WholeWords) w in words else w in t }
}

/** Grading words a text on the course page needs to be offered as the syllabus. */
private const val MinGradingHits = 3

/**
 * Something that may be the syllabus, from one of the course's Moodle courses ([part]:
 * "Lecture", "Seminar" or ""): a file or page ([material]), or text written on the course page
 * ([text], with [material] holding its title).
 */
internal data class SyllabusFile(val material: MoodleMaterial, val courseId: Long, val part: String, val text: String? = null) {
    val format: SyllabusFormat get() = if (text != null) SyllabusFormat.Text else syllabusFormat(material) ?: SyllabusFormat.Pdf

    /** Tells candidates apart: a file by its link, a text by where it is and what it says. */
    val key: String get() = if (text != null) "text:$courseId:${material.name}:${text.hashCode()}" else material.fileUrl

    /**
     * How surely this is the syllabus. A file named like one always comes first; text on the
     * course page ranks below every such file, by how much it talks about grading, since a weekly
     * notice ("instead of the lecture, the midterm exam") or "see the syllabus" mentions the same words.
     */
    val score: Int get() = if (text == null) syllabusScore(material) * NameWeight else minOf(gradingHits(text), NameWeight - 1)

    /** Text on the course page, as a row in the list ("Text on the course page, General"). */
    val label: String get() = if (text != null) "Text on the course page" else material.name
}

private const val NameWeight = 10
private const val TextHead = 300

/** A text written on the course page, as a syllabus candidate when it reads like one. */
private fun textCandidate(t: MoodleText, courseId: Long, part: String): SyllabusFile? {
    val candidate = SyllabusFile(MoodleMaterial(0, t.title, "text", ""), courseId, part, t.text)
    val named = syllabusScore(MoodleMaterial(0, "${t.title} ${t.text.take(TextHead)}", "text", "")) > 0
    return candidate.takeIf { named || gradingHits(t.text) >= MinGradingHits }
}

private val LectureWords = listOf("előadás", "eloadas", "lecture")
private val SeminarWords = listOf("gyakorlat", "szeminárium", "szeminarium", "seminar", "practice", "practical", "tutorial")

/** "Lecture" or "Seminar" from a Moodle course's names ("Marketing (CODE) Előadás (E01)"), or "". */
internal fun coursePart(course: MoodleCourse?): String {
    val names = "${course?.fullName.orEmpty()} ${course?.shortName.orEmpty()}".lowercase()
    return when {
        LectureWords.any { it in names } -> "Lecture"
        SeminarWords.any { it in names } -> "Seminar"
        else -> ""
    }
}

/**
 * What may be the syllabus in all of [courseIds] (a course's lecture and seminar on Moodle),
 * likeliest first: PDF and Word files, Moodle pages named like a syllabus, and text on the course
 * page that reads like grading rules. The course pages are fetched fresh (the cached copy is the
 * fallback). Throws when one of the courses can't be had: reading only some would leave rules out.
 */
internal suspend fun MoodleRepository.syllabusCandidates(courseIds: List<Long>): List<SyllabusFile> {
    val snap = snapshot.value
    val found = courseIds.distinct().flatMap { id ->
        val sections = materials(id, force = true) ?: error("Couldn't fetch the course page of Moodle course $id")
        val part = coursePart(snap?.course(id))
        sections.flatMap { it.items }.map { SyllabusFile(it, id, part) }
            .filter { f -> syllabusFormat(f.material).let { it != null && (it != SyllabusFormat.Html || syllabusScore(f.material) > 0) } } +
            sections.flatMap { it.texts }.mapNotNull { textCandidate(it, id, part) }
    }
    return found.distinctBy { it.key }.sortedByDescending { it.score }
}

/** Most syllabus files read together; the server takes as many. */
internal const val MaxSyllabusFiles = 4

/**
 * What to read without asking: each Moodle course's file named most like a syllabus (or its
 * text on the course page that talks most about grading), the lecture's first. Empty when nothing
 * hints at a syllabus, or when one course has two that hint at it equally (the student chooses then).
 */
internal fun sureSyllabi(files: List<SyllabusFile>): List<SyllabusFile> {
    val picks = files.groupBy { it.courseId }.values.mapNotNull { course ->
        // A text counts when it talks about grading; a file only when its name says syllabus.
        val ranked = course.filter { it.score > 0 && (it.text != null || syllabusScore(it.material) > 0) }.sortedByDescending { it.score }
        val best = ranked.firstOrNull() ?: return@mapNotNull null
        if (ranked.size > 1 && ranked[1].score == best.score) return emptyList()
        best
    }
    return picks.sortedBy { if (it.part == "Lecture") 0 else 1 }.take(MaxSyllabusFiles)
}

/** A course file's bytes, with this device's Moodle key. */
internal suspend fun MoodleApi.download(file: MoodleMaterial, links: Links, maxBytes: Long): ByteArray {
    val link = links.moodle() ?: throw MoodleException("nolink", "Moodle isn't linked on this device.")
    return download(link.site, file.fileUrl, link.token, maxBytes)
}
