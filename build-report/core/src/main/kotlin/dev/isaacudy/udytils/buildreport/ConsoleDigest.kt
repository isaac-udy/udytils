package dev.isaacudy.udytils.buildreport

/** The report as plain text for the end of the build output. */
fun consoleDigest(report: BuildReport, reportUrl: String?): String = buildString {
    fun <T> limited(entries: List<T>, indent: String, entry: (T) -> Unit) {
        entries.take(MAX_ENTRIES).forEach(entry)
        if (entries.size > MAX_ENTRIES) appendLine("$indent… and ${entries.size - MAX_ENTRIES} more")
    }
    fun <T> section(type: FailureType, entries: List<T>, entry: (T) -> Unit) {
        if (entries.isEmpty()) return
        appendLine()
        appendLine("${type.heading} [${report.counts[type]}]")
        limited(entries, "  ") {
            appendLine()
            entry(it)
        }
    }
    fun detail(text: String, indent: String) = text.limitLines(MAX_LINES).lines().forEach { appendLine(indent + it.trimEnd()) }
    fun fields(vararg fields: Pair<String, String?>) {
        val present = fields.filter { it.second != null }
        val width = present.maxOf { it.first.length } + 2
        present.forEach { (label, value) -> appendLine("  " + label.padEnd(width) + value) }
    }
    fun located(location: SourceLocation?, message: String) {
        location?.let { appendLine("    $it") }
        detail(message, if (location == null) "    " else "      ")
    }

    appendLine(report.title)
    appendLine(report.command)
    appendLine()
    report.counts.forEach { (type, count) -> appendLine(plural(count, type.noun)) }
    section(FailureType.BUILD, report.buildFailures) { detail(it.message, "  ") }
    section(FailureType.COMPILER, report.compileFailures) { failure ->
        fields("Module" to failure.module, taskLabel(failure.tasks) to failure.tasks.joinToString())
        limited(failure.errors, "    ") { located(it.location, it.message) }
    }
    section(FailureType.RULE, report.ruleFailures) { rule ->
        appendLine("  ${rule.ruleId}")
        limited(rule.violations, "    ") { located(it.location, it.message) }
    }
    section(FailureType.TEST, report.testFailures) { test ->
        fields(
            "Test" to test.testName,
            "Class" to test.className,
            "Module" to test.module,
            taskLabel(test.tasks) to test.tasks.joinToString(),
            "File" to test.location?.toString(),
        )
        detail(test.message, "    ")
    }
    section(FailureType.SNAPSHOT, report.snapshotFailures) { snapshot ->
        fields(
            "Snapshot" to snapshot.shortName,
            "Result" to snapshot.summary,
            "Module" to snapshot.module,
            taskLabel(snapshot.tasks) to snapshot.tasks.joinToString(),
            "Preview" to snapshot.preview?.toString(),
        )
    }
    section(FailureType.TASK, report.taskFailures) { task ->
        fields("Module" to task.module, "Task" to task.name)
        detail(task.message, "    ")
    }
    if (reportUrl != null) {
        appendLine()
        appendLine("Report: $reportUrl")
    }
}.trimEnd()

private const val MAX_ENTRIES = 10
private const val MAX_LINES = 5
