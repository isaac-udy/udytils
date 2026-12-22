package dev.isaacudy.udytils.buildreport

/**
 * GitHub Actions `::error` commands, which GitHub shows on the lines of the pull request diff: one per
 * compile error, architecture violation and failed snapshot that has a source line in the repository.
 */
fun gitHubAnnotations(report: BuildReport): List<String> {
    val compile = report.compileFailures.flatMap { it.errors }.mapNotNull { error ->
        error.location?.let { annotation(it, "Compile error", error.message) }
    }
    val rules = report.ruleFailures.flatMap { rule ->
        rule.violations.mapNotNull { violation ->
            violation.location?.let { annotation(it, rule.ruleId, "${violation.message}\n\n${rule.title}") }
        }
    }
    val snapshots = report.snapshotFailures.mapNotNull { snapshot ->
        snapshot.preview?.let { annotation(it, "Snapshot ${snapshot.shortName}", snapshot.summary) }
    }
    return (compile + rules + snapshots).filterNotNull().take(MAX_ANNOTATIONS)
}

private fun annotation(location: SourceLocation, title: String, message: String): String? {
    if (!location.inRepository || location.line == null) return null
    val properties = listOfNotNull(
        "file=${location.path.escapeProperty()}",
        "line=${location.line}",
        location.column?.let { "col=$it" },
        "title=${title.escapeProperty()}",
    )
    return "::error ${properties.joinToString(",")}::${message.escapeData()}"
}

private fun String.escapeData() = replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")

private fun String.escapeProperty() = escapeData().replace(":", "%3A").replace(",", "%2C")

/** GitHub shows at most 10 error annotations for each step. */
private const val MAX_ANNOTATIONS = 10
