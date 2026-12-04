package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.features.coursetracker.SyllabusDocument
import dev.southstar21.vectra.features.coursetracker.SyllabusRules
import dev.southstar21.vectra.features.coursetracker.formatNumber

/** "Syllabus.docx" or "Syllabus.docx and Seminar rules.pdf". */
internal fun fileNames(files: List<SyllabusFile>): String {
    val names = files.map { if (it.text != null) "the text on the course page" else it.material.name }
    return if (names.size <= 1) names.firstOrNull().orEmpty() else names.dropLast(1).joinToString(", ") + " and " + names.last()
}

/** What the server gets for [f]: a file as it is, a Moodle page or course page text as its text. */
internal fun syllabusDocument(f: SyllabusFile, bytes: ByteArray): SyllabusDocument {
    val name = when (f.format) {
        SyllabusFormat.Text -> "Text on the Moodle course page${f.material.name.ifBlank { null }?.let { ", $it" }.orEmpty()}"
        SyllabusFormat.Html -> "Moodle page: ${f.material.name}"
        else -> f.material.fileName.ifEmpty { f.material.name }
    }
    return when (f.format) {
        SyllabusFormat.Text -> SyllabusDocument(name, bytes, text = f.text)
        SyllabusFormat.Html -> SyllabusDocument(name, bytes, text = pageText(bytes.decodeToString()))
        SyllabusFormat.Docx -> SyllabusDocument(name, bytes, isWord = true)
        SyllabusFormat.Pdf -> SyllabusDocument(name, bytes)
    }
}

/** A row's line under the name: lecture or seminar, then the file name, or where the text is and how it starts. */
internal fun pickDetail(f: SyllabusFile): String? {
    val where = when (f.format) {
        SyllabusFormat.Text -> listOfNotNull(f.material.name.ifBlank { null }, f.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(PreviewChars))
            .joinToString(": ")
        SyllabusFormat.Html -> "Moodle page"
        else -> f.material.fileName.takeIf { it.isNotEmpty() && it != f.material.name }
    }
    return listOfNotNull(f.part.ifEmpty { null }, where?.ifEmpty { null }).joinToString(", ").ifEmpty { null }
}

private const val PreviewChars = 80

/** The cutoffs as the syllabus gives them: "5 from 88%, 4 from 76%, ..." or "5 from 87, 4 from 77, ... points". */
internal fun cutoffsText(rules: SyllabusRules): String? {
    if (!rules.hasScale) return null
    val tiers = rules.gradingScale.sortedByDescending { it.grade }
    return if (rules.scaleInPoints) {
        tiers.joinToString(", ") { "${it.grade} from ${formatNumber(it.minPoints!!)}" } + " points"
    } else {
        tiers.joinToString(", ") { "${it.grade} from ${formatNumber(it.minPercent!!)}%" }
    }
}

/** Grade 5's cutoff alone: "5 from 88%" or "5 from 87 points". */
internal fun topCutoffText(rules: SyllabusRules): String? {
    val top = rules.gradingScale.firstOrNull { it.grade == 5 }?.takeIf { rules.hasScale } ?: return null
    return if (rules.scaleInPoints) "5 from ${formatNumber(top.minPoints!!)} points" else "5 from ${formatNumber(top.minPercent!!)}%"
}
