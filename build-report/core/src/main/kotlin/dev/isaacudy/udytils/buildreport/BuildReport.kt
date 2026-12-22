package dev.isaacudy.udytils.buildreport

import java.io.File

/** The failures of one build. */
data class BuildReport(
    /** What failed, such as `Build and Test failed`. */
    val title: String,
    /** The Gradle command, such as `./gradlew unitTest --continue`. */
    val command: String,
    val buildFailures: List<BuildFailure> = emptyList(),
    val compileFailures: List<CompileFailure> = emptyList(),
    val ruleFailures: List<RuleFailure> = emptyList(),
    val testFailures: List<TestFailure> = emptyList(),
    val snapshotFailures: List<SnapshotFailure> = emptyList(),
    val taskFailures: List<TaskFailure> = emptyList(),
)

/** A position in a source file. [path] is relative to the repository, or absolute for a file outside it. */
data class SourceLocation(
    val path: String,
    val line: Int? = null,
    val column: Int? = null,
    /** False for a file in a git submodule, which has no page in the main repository. */
    val inRepository: Boolean = true,
) {
    val fileName: String get() = path.substringAfterLast('/')
    override fun toString(): String = listOfNotNull(path, line, column).joinToString(":")
    fun shortName(): String = listOfNotNull(fileName, line).joinToString(":")
}

/** A failure outside every task: a build script error, or a dependency that does not resolve. */
data class BuildFailure(val message: String)

/** The compiler errors of one module. The failed [tasks] of the module share the errors. */
data class CompileFailure(val module: String, val tasks: List<String>, val errors: List<CompilerError>)

data class CompilerError(val location: SourceLocation?, val message: String)

/** A failed architecture rule from `architecture-core`. */
data class RuleFailure(val ruleId: String, val title: String, val violations: List<RuleViolation>)

data class RuleViolation(val location: SourceLocation?, val message: String)

/** One failed test. A test that fails the same way in several tasks is one failure with several [tasks]. */
data class TestFailure(
    val module: String,
    val tasks: List<String>,
    val className: String,
    val testName: String,
    val message: String,
    val stackTrace: String,
    val location: SourceLocation?,
) {
    val simpleClassName: String get() = className.substringAfterLast('.')
}

data class SnapshotFailure(
    val module: String,
    val tasks: List<String>,
    /** The golden path without its extension, or the test name for a golden with no failure record. */
    val name: String,
    val reason: String,
    val percentDifference: Double?,
    /** The `@Preview` function that the snapshot renders. */
    val preview: SourceLocation?,
    val images: SnapshotImages,
) {
    val shortName: String get() = name.substringAfterLast('/')
}

data class SnapshotImages(
    /** Expected, difference and actual side by side. */
    val delta: File? = null,
    val actual: File? = null,
    val expectedWidth: Int? = null,
    val actualWidth: Int? = null,
)

/** A failed task that has no compiler errors and no failed tests. */
data class TaskFailure(val task: String, val message: String) {
    val module: String get() = task.substringBeforeLast(':').ifEmpty { ":" }
    val name: String get() = task.substringAfterLast(':')
}
