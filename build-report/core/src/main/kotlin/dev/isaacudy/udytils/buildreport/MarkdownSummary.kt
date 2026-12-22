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
        line("## ❌ ${inline(report.title)}")
        line()
        line("`${report.command.replace("`", "'")}`")
        line()
        line(report.counts.map { (type, count) -> plural(count, type.noun) }.joinToString("<br>"))
        section(FailureType.BUILD, report.buildFailures) { block(it.message) }
        section(FailureType.COMPILER, report.compileFailures) { failure ->
            fields("Module" to code(failure.module), taskLabel(failure.tasks) to codes(failure.tasks))
            indented {
                limited(failure.errors, "error") { error ->
                    val message = error.message.limitLines(MAX_LINES).lines().joinToString("<br>") { inline(it.trim()) }
                    line("- " + listOfNotNull(error.location?.let(::link), message).joinToString(" "))
                }
            }
        }
        section(FailureType.RULE, report.ruleFailures) { rule ->
            line("**`${rule.ruleId}`**")
            line()
            indented {
                line(inline(rule.title))
                line()
                limited(rule.violations, "violation") { violation ->
                    line("- " + listOfNotNull(violation.location?.let(::link), inline(violation.message.lineSequence().first())).joinToString(" "))
                }
            }
        }
        section(FailureType.TEST, report.testFailures) { test ->
            line("**${inline(test.testName)}**")
            line()
            indented {
                fields(
                    "Class" to code(test.simpleClassName),
                    "Module" to code(test.module),
                    taskLabel(test.tasks) to codes(test.tasks),
                    "File" to test.location?.let(::htmlLink),
                )
                block(test.message)
            }
        }
        section(FailureType.SNAPSHOT, report.snapshotFailures, introduction = "The HTML report shows the images.") { snapshot ->
            line("**${inline(snapshot.shortName)}**")
            line()
            indented {
                fields(
                    "Result" to "<b>${snapshot.summary.html()}</b>",
                    "Module" to code(snapshot.module),
                    taskLabel(snapshot.tasks) to codes(snapshot.tasks),
                    "Preview" to snapshot.preview?.let(::htmlLink),
                )
            }
        }
        section(FailureType.TASK, report.taskFailures) { task ->
            fields("Module" to code(task.module), "Task" to code(task.name))
            indented { block(task.message) }
        }
        return out.toString().trimEnd() + "\n"
    }

    /** A closed section. GitHub parses Markdown inside `<details>` only after a blank line. */
    private fun <T> section(type: FailureType, entries: List<T>, introduction: String? = null, entry: (T) -> Unit) {
        if (entries.isEmpty()) return
        line()
        line("<details>")
        line("<summary><b>${type.heading} [${report.counts[type]}]</b></summary>")
        line()
        // GitHub's arrow is as wide as one level, so the entries of a section need two.
        indented(levels = 2) {
            if (introduction != null) {
                line(introduction)
                line()
            }
            entries.take(MAX_ENTRIES).forEachIndexed { index, item ->
                if (index > 0) line()
                entry(item)
            }
            if (entries.size > MAX_ENTRIES) {
                line()
                line("… and ${entries.size - MAX_ENTRIES} more in the HTML report.")
            }
        }
        line()
        line("</details>")
    }

    /** GitHub removes `style` attributes and indents `<dd>`. Markdown inside `<dd>` requires the blank lines. */
    private fun indented(levels: Int = 1, content: () -> Unit) {
        line("<dl><dd>".repeat(levels))
        line()
        content()
        line()
        line("</dd></dl>".repeat(levels))
    }

    /** One row for each label and value. A table aligns the values. Markdown tables require a header row, so this is HTML. */
    private fun fields(vararg fields: Pair<String, String?>) {
        val rows = fields.filter { it.second != null }.joinToString("") { (label, value) -> "<tr><td>$label</td><td>$value</td></tr>" }
        line("<table>$rows</table>")
        line()
    }

    private fun code(text: String) = "<code>${text.html()}</code>"

    private fun codes(texts: List<String>) = texts.joinToString("<br>", transform = ::code)

    private fun htmlLink(location: SourceLocation): String {
        val label = code(location.shortName())
        return links?.url(location)?.let { "<a href=\"${it.html()}\">$label</a>" } ?: label
    }

    private fun String.html() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun <T> limited(entries: List<T>, noun: String, limit: Int = MAX_ITEMS, entry: (T) -> Unit) {
        entries.take(limit).forEach(entry)
        if (entries.size > limit) line("- … ${plural(entries.size - limit, "more $noun")} in the HTML report")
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
