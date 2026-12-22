package dev.isaacudy.udytils.buildreport

/** The report as plain text for the end of the build output. */
fun consoleDigest(report: BuildReport, reportUrl: String?): String = buildString {
    fun <T> limited(entries: List<T>, indent: String, entry: (T) -> Unit) {
        entries.take(MAX_ENTRIES).forEach(entry)
        if (entries.size > MAX_ENTRIES) appendLine("$indent… and ${entries.size - MAX_ENTRIES} more")
    }
    fun detail(text: String, indent: String) = text.limitLines(MAX_LINES).lines().forEach { appendLine(indent + it.trimEnd()) }

    appendLine("Build report: ${report.headline}")
    limited(report.buildFailures, "") {
        appendLine()
        appendLine("Build error")
        detail(it.message, "  ")
    }
    limited(report.compileFailures, "") { failure ->
        appendLine()
        appendLine("Compile ${failure.module} (${failure.tasks.joinToString()})")
        limited(failure.errors, "  ") { error ->
            error.location?.let { appendLine("  $it") }
            detail(error.message, if (error.location == null) "  " else "    ")
        }
    }
    limited(report.ruleFailures, "") { rule ->
        appendLine()
        appendLine("Rule ${rule.ruleId}")
        limited(rule.violations, "  ") { violation ->
            violation.location?.let { appendLine("  $it") }
            detail(violation.message, if (violation.location == null) "  " else "    ")
        }
    }
    limited(report.testFailures, "") { test ->
        appendLine()
        appendLine("Test ${test.simpleClassName} › ${test.testName}")
        appendLine("  ${test.location ?: test.className} (${test.module} ${test.tasks.joinToString()})")
        detail(test.message, "    ")
    }
    if (report.snapshotFailures.isNotEmpty()) appendLine()
    limited(report.snapshotFailures, "") { snapshot ->
        appendLine("Snapshot ${snapshot.shortName}: ${snapshot.summary}")
        appendLine("  ${snapshot.preview ?: snapshot.name} (${snapshot.module})")
    }
    limited(report.taskFailures, "") { task ->
        appendLine()
        appendLine("Task ${task.task}")
        detail(task.message, "  ")
    }
    if (reportUrl != null) {
        appendLine()
        appendLine("Report: $reportUrl")
    }
}.trimEnd()

private const val MAX_ENTRIES = 10
private const val MAX_LINES = 5
