package dev.isaacudy.udytils.buildreport

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.article
import kotlinx.html.body
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.figure
import kotlinx.html.h1
import kotlinx.html.h2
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
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.stream.appendHTML
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.title
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.io.File
import java.util.Base64

/** The report as one HTML file with no linked files, so a browser can show the file from any location. */
fun htmlReport(report: BuildReport, links: SourceLinks? = null): String = HtmlReport(report, links).render()

private class HtmlReport(private val report: BuildReport, private val links: SourceLinks?) {
    private val css = HtmlReport::class.java.getResource("report.css")!!.readText()
    private var embeddedBytes = 0L

    private class Section(val id: String, val title: String, val count: Int, val content: FlowContent.() -> Unit)

    private val sections = listOf(
        Section("build", "Build errors", report.buildFailures.size) {
            report.buildFailures.forEach { article { pre { +it.message } } }
        },
        Section("compile", "Compile errors", report.compileFailures.sumOf { it.errors.size }) {
            report.compileFailures.forEach { failure ->
                article {
                    h3 { code { +failure.module } }
                    p("where") { +failure.tasks.joinToString(" · ") }
                    ul("located") {
                        failure.errors.forEach { error ->
                            li {
                                error.location?.let { location(it) }
                                div("message") { withCode(error.message) }
                            }
                        }
                    }
                }
            }
        },
        Section("rules", "Architecture rules", report.ruleFailures.size) {
            report.ruleFailures.forEach { rule ->
                article {
                    h3 { code { +rule.ruleId } }
                    p { withCode(rule.title) }
                    ul("located") {
                        rule.violations.forEach { violation ->
                            li {
                                violation.location?.let { location(it) }
                                div("message") { withCode(violation.message) }
                            }
                        }
                    }
                }
            }
        },
        Section("tests", "Failed tests", report.testFailures.size) {
            report.testFailures.forEach { test ->
                article {
                    h3 {
                        span("quiet") { +"${test.simpleClassName} › " }
                        +test.testName
                    }
                    p("where") { +(listOf(test.module) + test.tasks).joinToString(" · ") }
                    pre { +test.message }
                    test.location?.let { location(it) }
                    if (test.stackTrace.isNotEmpty()) {
                        details {
                            summary { +"Stack trace" }
                            pre("trace") { +test.stackTrace }
                        }
                    }
                }
            }
        },
        Section("snapshots", "Snapshots", report.snapshotFailures.size) {
            report.snapshotFailures.forEach { snapshot -> snapshot(snapshot) }
        },
        Section("tasks", "Other failed tasks", report.taskFailures.size) {
            report.taskFailures.forEach { task ->
                article {
                    h3 { code { +task.task } }
                    pre { +task.message }
                }
            }
        },
    ).filter { it.count > 0 }

    fun render(): String = buildString {
        append("<!DOCTYPE html>\n")
        appendHTML(prettyPrint = false).html {
            lang = "en"
            head {
                meta(charset = "utf-8")
                meta("viewport", "width=device-width, initial-scale=1")
                title("Build report: ${report.headline}")
                style { unsafe { +css } }
            }
            body {
                header {
                    h1 { +report.headline.replaceFirstChar(Char::uppercaseChar) }
                    p { code { +report.command } }
                    if (sections.size > 1) {
                        nav {
                            sections.forEach { section ->
                                a("#${section.id}") {
                                    +section.title
                                    span("count") { +section.count.toString() }
                                }
                            }
                        }
                    }
                }
                main {
                    sections.forEach { item ->
                        section {
                            id = item.id
                            h2 {
                                +item.title
                                span("count") { +item.count.toString() }
                            }
                            item.content(this)
                        }
                    }
                }
            }
        }
        append('\n')
    }

    private fun FlowContent.snapshot(snapshot: SnapshotFailure) = article {
        h3 { +snapshot.shortName }
        p("where") { +"${snapshot.module} · ${snapshot.summary}" }
        if (snapshot.summary != snapshot.reason && snapshot.reason != "Images differ") p { +snapshot.reason }
        snapshot.preview?.let { location(it) }
        val delta = snapshot.images.delta?.let(::embed)
        val actual = if (delta == null) snapshot.images.actual?.let(::embed) else null
        when {
            delta != null -> figure("strip") {
                val expectedWidth = snapshot.images.expectedWidth ?: 1
                val actualWidth = snapshot.images.actualWidth ?: 1
                div("labels") {
                    listOf("Expected" to expectedWidth, "Difference" to maxOf(expectedWidth, actualWidth), "Actual" to actualWidth)
                        .forEach { (label, width) ->
                            span {
                                attributes["style"] = "flex: $width 1 0"
                                +label
                            }
                        }
                }
                img(alt = "Expected, difference and actual renders of ${snapshot.shortName}", src = delta)
            }
            actual != null -> figure("single") {
                div("labels") { span { +"Actual" } }
                img(alt = "Actual render of ${snapshot.shortName}", src = actual)
            }
            snapshot.images.delta != null || snapshot.images.actual != null ->
                p("quiet") { +"The image is in the evidence folder. This file reached its image size limit." }
        }
        p("quiet") {
            +"To accept the new render, run "
            code { +"./gradlew ${snapshot.module}:recordPaparazzi" }
        }
    }

    private fun FlowContent.location(location: SourceLocation) = p("location") {
        val url = links?.url(location)
        if (url == null) code { +location.toString() } else a(url) { code { +location.toString() } }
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
        const val MAX_EMBEDDED_BYTES = 40L * 1024 * 1024
    }
}
