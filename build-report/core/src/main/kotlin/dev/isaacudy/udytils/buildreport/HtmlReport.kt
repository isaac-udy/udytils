package dev.isaacudy.udytils.buildreport

import kotlinx.html.FlowContent
import kotlinx.html.FlowOrPhrasingContent
import kotlinx.html.TBODY
import kotlinx.html.ThScope
import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.article
import kotlinx.html.body
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.figure
import kotlinx.html.h1
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.html
import kotlinx.html.id
import kotlinx.html.img
import kotlinx.html.lang
import kotlinx.html.li
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.stream.appendHTML
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.io.File
import java.util.Base64

/** The report as one HTML file with no linked files, so a browser can show the file from any location. */
fun htmlReport(report: BuildReport, links: SourceLinks? = null): String = HtmlReport(report, links).render()

private class HtmlReport(private val report: BuildReport, private val links: SourceLinks?) {
    private val css = HtmlReport::class.java.getResource("report.css")!!.readText()
    private var embeddedBytes = 0L

    private fun FlowContent.entries(type: FailureType) {
        when (type) {
            FailureType.BUILD -> report.buildFailures.forEach { article { pre("failure") { +it.message } } }
            FailureType.COMPILER -> report.compileFailures.forEach { failure ->
                article {
                    fields {
                        field("Module") { code { +failure.module } }
                        tasks(failure.tasks)
                    }
                    ul("located") {
                        failure.errors.forEach { error -> located(error.location) { compilerMessage(error.message) } }
                    }
                }
            }
            FailureType.RULE -> report.ruleFailures.forEach { rule ->
                article {
                    h3 { code { +rule.ruleId } }
                    p { withCode(rule.title) }
                    ul("located") {
                        rule.violations.forEach { violation -> located(violation.location) { withCode(violation.message) } }
                    }
                }
            }
            FailureType.TEST -> report.testFailures.forEach { test ->
                article {
                    h3 { +test.testName }
                    fields {
                        field("Class") { code { +test.simpleClassName } }
                        field("Module") { code { +test.module } }
                        tasks(test.tasks)
                        test.location?.let { field("File") { location(it) } }
                    }
                    pre("failure") { comparison(test.message) }
                    if (test.stackTrace.isNotEmpty()) {
                        details("trace") {
                            summary { +"Stack trace" }
                            pre { +test.stackTrace }
                        }
                    }
                }
            }
            FailureType.SNAPSHOT -> report.snapshotFailures.forEach { snapshot(it) }
            FailureType.TASK -> report.taskFailures.forEach { task ->
                article {
                    fields {
                        field("Module") { code { +task.module } }
                        field("Task") { code { +task.name } }
                    }
                    pre("failure") { +task.message }
                }
            }
        }
    }

    fun render(): String = buildString {
        append("<!DOCTYPE html>\n")
        appendHTML(prettyPrint = false).html {
            lang = "en"
            head {
                meta(charset = "utf-8")
                meta("viewport", "width=device-width, initial-scale=1")
                title(report.title)
                style { unsafe { +css } }
            }
            body {
                header {
                    h1 { +report.title }
                    p { code { +report.command } }
                    ul("counts") {
                        report.counts.forEach { (type, count) ->
                            li {
                                a("#${type.id}") {
                                    span("number") { +count.toString() }
                                    +" ${plural(count, type.noun).substringAfter(' ')}"
                                }
                            }
                        }
                    }
                }
                main {
                    report.counts.forEach { (type, count) ->
                        details("section") {
                            summary {
                                +type.heading
                                span("number") { +" [$count]" }
                            }
                            // A browser opens a closed <details> when a link targets an element inside it.
                            div {
                                id = type.id
                                entries(type)
                            }
                        }
                    }
                }
                // Opens the target section in browsers that do not, and when the same link is clicked again.
                script { unsafe { +OPEN_TARGET } }
            }
        }
        append('\n')
    }

    private val FailureType.id: String get() = name.lowercase()

    private fun FlowContent.snapshot(snapshot: SnapshotFailure) = article {
        h3 { +snapshot.shortName }
        fields {
            field("Result") { span(if (snapshot.percentDifference == null) "badge warning" else "badge error") { +snapshot.summary } }
            field("Module") { code { +snapshot.module } }
            tasks(snapshot.tasks)
            snapshot.preview?.let { field("Preview") { location(it) } }
            field("Accept") { code { +"./gradlew ${snapshot.module}:recordPaparazzi" } }
        }
        if (snapshot.summary != snapshot.reason && snapshot.reason != "Images differ") p { +snapshot.reason }
        val delta = snapshot.images.delta?.let(::embed)
        val actual = if (delta == null) snapshot.images.actual?.let(::embed) else null
        when {
            delta != null -> figure("strip") {
                val expectedWidth = snapshot.images.expectedWidth ?: 1
                val actualWidth = snapshot.images.actualWidth ?: 1
                div("labels") {
                    listOf(
                        Triple("Expected", "expected", expectedWidth),
                        Triple("Difference", "difference", maxOf(expectedWidth, actualWidth)),
                        Triple("Actual", "actual", actualWidth),
                    ).forEach { (label, style, width) ->
                        span(style) {
                            attributes["style"] = "flex: $width 1 0"
                            +label
                        }
                    }
                }
                img(alt = "Expected, difference and actual renders of ${snapshot.shortName}", src = delta)
            }
            actual != null -> figure("single") {
                div("labels") { span("actual") { +"Actual" } }
                img(alt = "Actual render of ${snapshot.shortName}", src = actual)
            }
            snapshot.images.delta != null || snapshot.images.actual != null ->
                p("quiet") { +"The image is in the evidence folder. This file reached its image size limit." }
        }
    }

    private fun FlowContent.fields(rows: TBODY.() -> Unit) = table("fields") { tbody { rows() } }

    private fun TBODY.field(label: String, value: FlowContent.() -> Unit) = tr {
        th(scope = ThScope.row) { +label }
        td { value() }
    }

    private fun TBODY.tasks(tasks: List<String>) = field(taskLabel(tasks)) { tasks.forEach { div { code { +it } } } }

    private fun UL.located(location: SourceLocation?, message: FlowContent.() -> Unit) = li {
        location?.let { location(it) }
        div("message") { message() }
    }

    private fun FlowContent.location(location: SourceLocation) = div("location") {
        val url = links?.url(location)
        if (url == null) code { +location.toString() } else a(url) { code { +location.toString() } }
    }

    /** Colours the two values in the message of an equality assertion. */
    private fun FlowOrPhrasingContent.comparison(message: String) {
        val parts = equalityMessages.firstNotNullOfOrNull { it.matchEntire(message) }?.destructured?.toList()
            ?: return +message
        parts.forEachIndexed { index, part ->
            when (index) {
                1 -> span("expected") { +part }
                3 -> span("actual") { +part }
                else -> +part
            }
        }
    }

    /** Kotlin puts names and types between single quotes. */
    private fun FlowContent.compilerMessage(message: String) {
        var end = 0
        for (match in quoted.findAll(message)) {
            +message.substring(end, match.range.first)
            code { +match.groupValues[1] }
            end = match.range.last + 1
        }
        +message.substring(end)
    }

    /** Shows each part of [text] between backticks as code. */
    private fun FlowContent.withCode(text: String) {
        val parts = text.split('`')
        if (parts.size % 2 == 0) return +text
        parts.forEachIndexed { index, part -> if (index % 2 == 1) code { +part } else +part }
    }

    private fun embed(image: File): String? {
        if (!image.isFile || embeddedBytes + image.length() > MAX_EMBEDDED_BYTES) return null
        embeddedBytes += image.length()
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(image.readBytes())
    }

    private companion object {
        // JUnit's message, then kotlin.test's message on JavaScript, wasm and Native.
        val equalityMessages = listOf(
            Regex("""(.*?expected: ?<)(.*)(> but was: ?<)(.*)(>.*)""", RegexOption.DOT_MATCHES_ALL),
            Regex("""(.*?Expected <)(.*)(>, actual <)(.*)(>.*)""", RegexOption.DOT_MATCHES_ALL),
        )
        val quoted = Regex("""(?<!\w)'([^'\n]+)'(?!\w)""")
        const val OPEN_TARGET = """
            function openTarget() {
              const target = location.hash && document.getElementById(location.hash.slice(1));
              if (!target) return;
              target.closest('details').open = true;
              target.scrollIntoView();
            }
            addEventListener('hashchange', openTarget);
            addEventListener('click', event => { if (event.target.closest('.counts a')) setTimeout(openTarget); });
            openTarget();
        """
        const val MAX_EMBEDDED_BYTES = 40L * 1024 * 1024
    }
}
