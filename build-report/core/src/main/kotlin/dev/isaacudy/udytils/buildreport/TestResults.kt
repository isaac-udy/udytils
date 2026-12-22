package dev.isaacudy.udytils.buildreport

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

internal class FailedTestCase(val className: String, val name: String, val message: String, val stackTrace: String)

/** Reads the failed test cases from the JUnit XML files in [directory] written at or after [since]. An unreadable file is skipped. */
internal fun readFailedTestCases(directory: File, since: Long = 0): List<FailedTestCase> {
    val files = directory.listFiles { file -> file.isFile && file.extension == "xml" && file.lastModified() >= since }.orEmpty()
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    return files.sortedBy { it.name }.flatMap { file ->
        runCatching {
            val cases = factory.newDocumentBuilder().parse(file).getElementsByTagName("testcase")
            (0 until cases.length).map { cases.item(it) as Element }.mapNotNull { case ->
                val failure = case.child("failure") ?: case.child("error") ?: return@mapNotNull null
                val trace = failure.textContent.trim()
                FailedTestCase(
                    className = case.getAttribute("classname"),
                    name = case.getAttribute("name"),
                    message = failure.getAttribute("message").ifBlank { trace.lineSequence().first() }.trim(),
                    stackTrace = trace,
                )
            }
        }.getOrDefault(emptyList())
    }
}

private fun Element.child(tag: String): Element? = getElementsByTagName(tag).item(0) as? Element

private val targetSuffix = Regex("""\[(?:jvm|js|wasmJs|wasmWasi|android\w*|ios\w*|macos\w*|linux\w*|mingw\w*)(?:, [^]]*)?]$""")

/** The test name without `()` and without the target that Kotlin Multiplatform appends, such as `[jvm]`. */
internal fun displayTestName(name: String): String = name.replace(targetSuffix, "").removeSuffix("()")

private val assertionPrefix = Regex("""^[\w.$]*(?:AssertionError|AssertionFailedError|ComparisonFailure|MultipleFailuresError): """)
private val exceptionPackage = Regex("""^(?:[a-z][\w$]*\.)+(?=[A-Z][\w$]*(?::|$))""")

/** The message without an assertion class name, and without the package of any other exception class. */
internal fun displayMessage(message: String): String =
    message.replace(assertionPrefix, "").replace(exceptionPackage, "").trim()

// A Kotlin test name can contain spaces.
private val frame = Regex("""^\s*at (?:[\w.@-]*/+)*(\S.*)\(([^()]*)\)$""")
private val frameSource = Regex("""^(\S+\.\w+):(\d+)$""")

private val frameworkPackages = listOf(
    "java.", "javax.", "jdk.", "sun.", "junit.", "org.junit.", "org.gradle.", "worker.org.gradle.", "org.opentest4j.",
    "kotlin.test.", "kotlin.coroutines.", "kotlinx.coroutines.", "app.cash.paparazzi.",
)

/** Only the stack frames, with each run of test framework frames replaced by its length. */
internal fun trimStackTrace(trace: String): String {
    val output = mutableListOf<String>()
    var hidden = 0
    fun flush() {
        if (hidden > 0) output += "    … $hidden framework frame${if (hidden == 1) "" else "s"}"
        hidden = 0
    }
    var started = false
    for (line in trace.lines()) {
        val method = frame.find(line)?.groupValues?.get(1)
        when {
            method != null && frameworkPackages.any(method::startsWith) -> { started = true; hidden++ }
            method != null -> { started = true; flush(); output += "    " + line.trim() }
            // The lines before the first frame repeat the message.
            started && line.isNotBlank() -> { flush(); output += line.trimEnd() }
        }
    }
    flush()
    return output.joinToString("\n")
}

/** The file name and line of the first frame in [className], which is the line in the test that failed. */
internal fun failingLine(className: String, trace: String): Pair<String, Int>? = trace.lineSequence().firstNotNullOfOrNull { line ->
    val (method, source) = frame.find(line)?.destructured ?: return@firstNotNullOfOrNull null
    if (!method.startsWith("$className.") && !method.startsWith("$className$")) return@firstNotNullOfOrNull null
    frameSource.find(source)?.destructured?.let { (file, row) -> file to row.toInt() }
}

private val ruleHeader = Regex("""^\[([A-Za-z]\w*(?:\.\w+)+)] (.*)$""")
private val violationLocation = Regex("""^(\S.*?\.\w+):(\d+)(?::(\d+))?: (.*)$""")

internal class RawRuleFailure(val ruleId: String, val title: String, val violations: List<RawViolation>)

internal class RawViolation(val path: String?, val line: Int?, val column: Int?, val message: String)

/** Reads the failure message that `architecture-core` writes: `[rule.id] title`, then one `  - where: message` per violation. */
internal fun parseRuleFailure(message: String): RawRuleFailure? {
    val lines = displayMessage(message).lines()
    val (id, title) = ruleHeader.find(lines.first())?.destructured ?: return null
    val violations = mutableListOf<String>()
    val heading = mutableListOf(title)
    for (line in lines.drop(1)) {
        when {
            line.startsWith("  - ") -> violations += line.removePrefix("  - ")
            violations.isEmpty() -> heading += line.trim()
            else -> violations[violations.lastIndex] += "\n" + line
        }
    }
    return RawRuleFailure(id, heading.filter(String::isNotEmpty).joinToString(" "), violations.map { text ->
        val first = text.lineSequence().first()
        val rest = text.removePrefix(first)
        val located = violationLocation.find(first)
        if (located == null) {
            RawViolation(null, null, null, text)
        } else {
            val (path, row, column, detail) = located.destructured
            RawViolation(path, row.toInt(), column.toIntOrNull(), detail + rest)
        }
    })
}
