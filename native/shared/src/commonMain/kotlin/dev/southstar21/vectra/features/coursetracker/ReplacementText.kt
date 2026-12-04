package dev.southstar21.vectra.features.coursetracker

import dev.southstar21.vectra.core.util.roundHalfUpToInt

/** "Midterm", "Midterm and Final", "Quiz, Midterm and Final". */
internal fun joinNames(names: List<String>, last: String = "and"): String = when (names.size) {
    0 -> ""
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " $last " + names.last()
}

/** When a replacement counts, before anything is known: "If you fail or miss the Midterm exam". */
internal fun replacementRuleText(rule: String?, instead: List<String>): String {
    val names = joinNames(instead)
    return when (rule) {
        ReplaceRule.IfBetter -> "Instead of $names, if it goes better"
        ReplaceRule.Always -> "Instead of $names, once you take it"
        else -> if (instead.size == 1) "Instead of $names, if you fail or miss it" else "Instead of $names, if you fail or miss one"
    }
}

/** Its caps, to follow a description: ", at most a 2" and ", counts up to 60%". */
internal fun replacementCapText(maxGrade: Int?, maxPercent: Double?): String = buildString {
    maxGrade?.let { append(", the grade is at most a $it") }
    maxPercent?.let { append(", counts up to ${formatNumber(it)}%") }
}

/** Where a replacement stands, as a part's status line. */
internal fun replacementStatusText(status: ReplacementStatus, rate: Double?): String {
    val r = status.component
    val names = joinNames(status.instead.map { it.name })
    val caps = replacementCapText(r.maxGrade, r.maxPercent)
    return when (status.state) {
        ReplacementState.Counted -> "${rate?.let { "${roundHalfUpToInt(it)}%, " }.orEmpty()}counts instead of $names$caps"
        ReplacementState.Needed -> "Needed, counts instead of $names$caps"
        ReplacementState.Possible -> "You can take it instead of $names$caps"
        ReplacementState.Waiting -> replacementRuleText(r.replaceRule, status.instead.map { it.name }) + caps
        ReplacementState.NotCounted -> when (r.replaceRule) {
            ReplaceRule.IfBetter -> "Not counted, $names went better"
            else -> "Not counted, you passed $names"
        }
    }
}
