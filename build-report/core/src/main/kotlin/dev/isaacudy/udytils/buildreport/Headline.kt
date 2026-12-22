package dev.isaacudy.udytils.buildreport

import java.util.Locale

internal enum class FailureType(val heading: String, val noun: String) {
    BUILD("Build errors", "build error"),
    COMPILER("Compiler errors", "compiler error"),
    RULE("Broken architecture rules", "broken architecture rule"),
    TEST("Failed tests", "failed test"),
    SNAPSHOT("Failed snapshots", "failed snapshot"),
    TASK("Other failed tasks", "other failed task"),
}

/** The number of failures of each type, without the types that have none. */
internal val BuildReport.counts: Map<FailureType, Int>
    get() = mapOf(
        FailureType.BUILD to buildFailures.size,
        FailureType.COMPILER to compileFailures.sumOf { it.errors.size },
        FailureType.RULE to ruleFailures.size,
        FailureType.TEST to testFailures.size,
        FailureType.SNAPSHOT to snapshotFailures.size,
        FailureType.TASK to taskFailures.size,
    ).filterValues { it > 0 }

internal fun plural(count: Int, noun: String): String = "$count $noun" + if (count == 1) "" else "s"

/** The label for a list of task names. */
internal fun taskLabel(tasks: List<String>): String = if (tasks.size == 1) "Task" else "Tasks"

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
