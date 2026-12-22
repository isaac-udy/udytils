package dev.isaacudy.udytils.buildreport

import java.io.File

/** What the build recorded while it ran. */
class BuildRecord(
    val modules: Collection<Module>,
    val failedTasks: List<FailedTask>,
    /** The console output of the compile tasks. */
    val compilerOutput: List<String> = emptyList(),
    /** The message chains of the failures that no task caused. */
    val buildFailures: List<List<String>> = emptyList(),
    /** When the first task started, in epoch milliseconds. Test results from an earlier build are older. */
    val startedAt: Long = 0,
) {
    private val modulesByPath = modules.associateBy { it.path }

    internal fun moduleOf(task: FailedTask): Module? = modulesByPath[task.modulePath]

    /**
     * The results of the test tasks behind [task], by task name. An aggregate task of Kotlin Multiplatform,
     * such as `allTests` or `jsTest`, fails in place of its test tasks and has no results of its own.
     */
    internal fun testResults(task: FailedTask): Map<String, List<FailedTestCase>> {
        val results = moduleOf(task)?.buildDirectory?.resolve("test-results") ?: return emptyMap()
        val own = readFailedTestCases(results.resolve(task.name))
        if (own.isNotEmpty()) return mapOf(task.name to own)
        if (!aggregateTestTask.matches(task.name)) return emptyMap()
        return results.listFiles(File::isDirectory).orEmpty().sortedBy { it.name }
            .associate { it.name to readFailedTestCases(it, since = startedAt) }
            .filterValues { it.isNotEmpty() }
    }
}

private val aggregateTestTask = Regex("""^(?:allTests|js\w*Test|wasm\w*Test)$""")

/** A task that failed. [messages] are the failure's message and the messages of its causes, outermost first. */
class FailedTask(val path: String, val messages: List<String>) {
    val name: String get() = path.substringAfterLast(':')
    val modulePath: String get() = path.substringBeforeLast(':').ifEmpty { ":" }
}

/**
 * Groups the failures of one build.
 *
 * The compiler output of tasks that run in parallel can mix, so each error belongs to the module that contains its file, not to the task that printed the error.
 */
fun createBuildReport(
    root: File,
    title: String,
    command: String,
    build: BuildRecord,
): BuildReport {
    val sources = Sources(root, build.modules)
    val rules = mutableListOf<RuleFailure>()
    val tests = mutableListOf<TestFailure>()
    val snapshots = mutableListOf<SnapshotFailure>()
    val others = mutableListOf<TaskFailure>()

    val (compileTasks, otherTasks) = build.failedTasks.sortedBy { it.path }.partition { compileTaskName.containsMatchIn(it.name) }

    for (task in otherTasks) {
        val module = build.moduleOf(task)
        val cases = build.testResults(task).flatMap { (testTask, cases) -> cases.map { testTask to it } }
        if (module == null || cases.isEmpty()) {
            others += TaskFailure(task.path, displayFailure(task.messages))
            continue
        }
        for ((testTask, case) in cases) {
            val rule = parseRuleFailure(case.message)
            val name = displayTestName(case.name)
            // Kotlin's JS and wasm test tasks put the task's name before the class name.
            val className = case.className.removePrefix("$testTask.")
            val snapshot = readSnapshotRecord(name, case.message)
            when {
                rule != null -> rules += RuleFailure(rule.ruleId, rule.title, rule.violations.map { violation ->
                    RuleViolation(violation.path?.let { sources.location(File(it), violation.line, violation.column) }, violation.message)
                })
                snapshot != null -> snapshots += SnapshotFailure(
                    module = module.path,
                    tasks = listOf(testTask),
                    name = snapshot.golden,
                    reason = snapshot.reason,
                    percentDifference = snapshot.percentDifference,
                    preview = sources.findPreview(module, snapshot.golden),
                    images = SnapshotImages(
                        delta = snapshot.delta?.let(::File)?.takeIf(File::isFile),
                        actual = snapshot.actual?.let(::File)?.takeIf(File::isFile),
                        expectedWidth = snapshot.expectedWidth,
                        actualWidth = snapshot.actualWidth,
                    ),
                )
                else -> tests += TestFailure(
                    module = module.path,
                    tasks = listOf(testTask),
                    className = className,
                    testName = name,
                    message = displayMessage(case.message),
                    stackTrace = trimStackTrace(case.stackTrace),
                    location = failingLine(className, case.stackTrace)?.let { (fileName, line) ->
                        val file = sources.find(module, fileName, className.substringBeforeLast('.', ""))
                        if (file == null) SourceLocation(fileName, line, inRepository = false) else sources.location(file, line)
                    },
                )
            }
        }
    }

    return BuildReport(
        title = title,
        command = command,
        buildFailures = build.buildFailures.map { BuildFailure(displayFailure(it)) }.distinct(),
        compileFailures = compileFailures(compileTasks, build.compilerOutput, sources),
        ruleFailures = rules.distinct().sortedBy { it.ruleId },
        testFailures = tests
            .groupBy { listOf(it.module, it.className, it.testName, it.message) }
            .map { (_, same) -> same.first().copy(tasks = same.flatMap { it.tasks }.distinct()) }
            .sortedWith(compareBy({ it.module }, { it.className }, { it.testName })),
        snapshotFailures = snapshots.distinctBy { it.module to it.name }.sortedWith(compareBy({ it.module }, { it.name })),
        taskFailures = others,
    )
}

private val compileTaskName = Regex("""^(?:compile|ksp|kapt)(?=[A-Z]|$)""")

private fun compileFailures(tasks: List<FailedTask>, output: List<String>, sources: Sources): List<CompileFailure> {
    val errors = parseCompilerErrors(output + tasks.flatMap { it.messages }).groupBy { sources.moduleOf(it.file)?.path }
    return tasks.groupBy { it.modulePath }.map { (module, failed) ->
        val located = errors[module].orEmpty()
            .sortedWith(compareBy({ it.file.path }, { it.line }, { it.column }))
            .map { CompilerError(sources.location(it.file, it.line, it.column), it.message) }
            // Two targets of one module report the same error for the same line.
            .distinct()
        CompileFailure(
            module = module,
            tasks = failed.map { it.name },
            errors = located.ifEmpty { failed.map { CompilerError(null, displayFailure(it.messages)) }.distinct() },
        )
    }
}

private val gradleWrapperMessage = Regex("""^(?:Execution failed for task |A failure occurred while executing |There was a failure while executing |Build completed with ).*""")

/** The messages without the ones that only name the failed task, and without repeats. */
internal fun displayFailure(messages: List<String>): String {
    val useful = messages.map(String::trim).filter { it.isNotEmpty() && !gradleWrapperMessage.matches(it.lineSequence().first()) }
    val distinct = useful.fold(emptyList<String>()) { kept, message -> if (kept.any { message in it }) kept else kept + message }
    return distinct.joinToString("\n").ifEmpty { messages.firstOrNull()?.trim() ?: "The task failed without a message." }
}
