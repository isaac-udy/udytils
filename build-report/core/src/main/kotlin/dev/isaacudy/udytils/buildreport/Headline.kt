package dev.isaacudy.udytils.buildreport

import java.util.Locale

/** The failure counts, such as `2 compile errors, 1 failed test`. */
val BuildReport.headline: String
    get() = listOf(
        buildFailures.size to "build error",
        compileFailures.sumOf { it.errors.size } to "compile error",
        ruleFailures.size to "broken architecture rule",
        testFailures.size to "failed test",
        snapshotFailures.size to "failed snapshot",
        taskFailures.size to "failed task",
    ).filter { it.first > 0 }
        .joinToString { (count, noun) -> plural(count, noun) }
        .ifEmpty { "No failures were recorded" }

internal fun plural(count: Int, noun: String): String = "$count $noun" + if (count == 1) "" else "s"

internal val SnapshotFailure.summary: String
    get() = percentDifference?.let { percent ->
        val digits = if (percent >= 0.1) 1 else 4
        "%.${digits}f%% different".format(Locale.ROOT, percent)
    } ?: reason

/** At most [maxLines] lines, with the number of lines left out. */
internal fun String.limitLines(maxLines: Int): String {
    val lines = lines()
    if (lines.size <= maxLines) return this
    return (lines.take(maxLines) + "… ${plural(lines.size - maxLines, "more line")}").joinToString("\n")
}
