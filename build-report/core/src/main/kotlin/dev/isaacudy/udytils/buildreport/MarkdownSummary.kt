package dev.isaacudy.udytils.buildreport

/** Builds links to source lines on GitHub. */
class SourceLinks(private val repositoryUrl: String, private val commit: String) {
    internal fun url(location: SourceLocation): String? {
        if (!location.inRepository) return null
        val path = location.path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") }
        return "$repositoryUrl/blob/$commit/$path" + location.line?.let { "#L$it" }.orEmpty()
    }
}

/** The report as GitHub Flavored Markdown. Each section has an entry limit, because GitHub rejects a summary above 1 MiB. */
fun markdownSummary(report: BuildReport, links: SourceLinks? = null): String = MarkdownSummary(report, links).render()

private class MarkdownSummary(private val report: BuildReport, private val links: SourceLinks?) {
    private val out = StringBuilder()

    fun render(): String {
        line("## ❌ ${report.headline}")
        line()
        line("`${report.command.replace("`", "'")}`")
        section("Build errors", report.buildFailures) { block(it.message) }
        section("Compile errors", report.compileFailures) { failure ->
            line("**`${failure.module}`** · ${failure.tasks.joinToString { "`$it`" }}")
            line()
            limited(failure.errors, "error") { error ->
                val message = error.message.limitLines(MAX_LINES).lines().joinToString("<br>") { inline(it.trim()) }
                line("- " + listOfNotNull(error.location?.let(::link), message).joinToString(" "))
            }
        }
        section("Architecture rules", report.ruleFailures) { rule ->
            line("**`${rule.ruleId}`**<br>${inline(rule.title)}")
            line()
            limited(rule.violations, "violation") { violation ->
                line("- " + listOfNotNull(violation.location?.let(::link), inline(violation.message.lineSequence().first())).joinToString(" "))
            }
        }
        section("Failed tests", report.testFailures) { test ->
            val location = test.location?.let { " · ${link(it)}" }.orEmpty()
            val tasks = test.tasks.joinToString { "`$it`" }
            line("**${inline(test.simpleClassName)}** › ${inline(test.testName)}$location<br>`${test.module}` · $tasks")
            block(test.message)
        }
        if (report.snapshotFailures.isNotEmpty()) {
            heading("Snapshots")
            line("The HTML report shows the images.")
            line()
            limited(report.snapshotFailures, "snapshot", MAX_ENTRIES) { snapshot ->
                val preview = snapshot.preview?.let { " · ${link(it)}" }.orEmpty()
                line("- **${inline(snapshot.shortName)}** · ${inline(snapshot.summary)} · `${snapshot.module}`$preview")
            }
        }
        section("Other failed tasks", report.taskFailures) { task ->
            line("**`${task.task}`**")
            block(task.message)
        }
        return out.toString().trimEnd() + "\n"
    }

    private fun <T> section(title: String, entries: List<T>, entry: (T) -> Unit) {
        if (entries.isEmpty()) return
        heading(title)
        entries.take(MAX_ENTRIES).forEachIndexed { index, item ->
            if (index > 0) line()
            entry(item)
        }
        if (entries.size > MAX_ENTRIES) {
            line()
            line("… and ${entries.size - MAX_ENTRIES} more in the HTML report.")
        }
    }

    private fun <T> limited(entries: List<T>, noun: String, limit: Int = MAX_ITEMS, entry: (T) -> Unit) {
        entries.take(limit).forEach(entry)
        if (entries.size > limit) line("- … ${plural(entries.size - limit, "more $noun")} in the HTML report")
    }

    private fun heading(title: String) {
        line()
        line("### $title")
        line()
    }

    private fun block(text: String) {
        val content = text.limitLines(MAX_LINES).lines().joinToString("\n") { it.take(MAX_LINE_LENGTH) }
        val fence = "`".repeat(maxOf(3, (Regex("`+").findAll(content).maxOfOrNull { it.value.length } ?: 0) + 1))
        line()
        line(fence)
        line(content)
        line(fence)
    }

    private fun link(location: SourceLocation): String {
        val label = "`${location.shortName()}`"
        return links?.url(location)?.let { "[$label]($it)" } ?: label
    }

    private fun inline(text: String): String =
        text.take(MAX_LINE_LENGTH).replace("&", "&amp;").replace("<", "&lt;").replace(Regex("""[\\*_\[\]|~#]"""), """\\$0""").let {
            // An odd backtick would open a code span that swallows the rest of the line.
            if (it.count { char -> char == '`' } % 2 == 0) it.unescapeInCode() else it.replace("`", "\\`")
        }

    /** Markdown shows backslashes and entities inside a code span literally, except entities, which it also escapes. */
    private fun String.unescapeInCode(): String = split('`').mapIndexed { index, part ->
        if (index % 2 == 1) part.replace(Regex("""\\([\\*_\[\]|~#])"""), "$1").replace("&lt;", "<").replace("&amp;", "&") else part
    }.joinToString("`")

    private fun line(text: String = "") {
        out.append(text).append('\n')
    }

    private companion object {
        const val MAX_ENTRIES = 20
        const val MAX_ITEMS = 10
        const val MAX_LINES = 12
        const val MAX_LINE_LENGTH = 400
    }
}
