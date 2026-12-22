package dev.isaacudy.udytils.buildreport.gradle

import dev.isaacudy.udytils.buildreport.BuildRecord
import dev.isaacudy.udytils.buildreport.Module
import dev.isaacudy.udytils.buildreport.ReportFiles
import dev.isaacudy.udytils.buildreport.SourceLinks
import dev.isaacudy.udytils.buildreport.appendStepSummary
import dev.isaacudy.udytils.buildreport.consoleDigest
import dev.isaacudy.udytils.buildreport.createBuildReport
import dev.isaacudy.udytils.buildreport.gitHubAnnotations
import dev.isaacudy.udytils.buildreport.writeBuildReport
import org.gradle.api.flow.BuildWorkResult
import org.gradle.api.flow.FlowAction
import org.gradle.api.flow.FlowParameters
import org.gradle.api.logging.Logging
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import java.io.File

/** Runs when the build's work ends, including when a build script or a dependency fails before any task runs. */
abstract class WriteReportAction : FlowAction<WriteReportAction.Parameters> {

    interface Parameters : FlowParameters {
        @get:ServiceReference
        val failures: Property<BuildFailures>

        @get:Input
        val result: Property<BuildWorkResult>

        @get:Input
        val rootDirectory: Property<String>

        @get:Input
        val outputDirectory: Property<String>

        @get:Input
        val command: Property<String>

        /** Module path → its directory and its build directory, on two lines. */
        @get:Input
        val modules: MapProperty<String, String>

        /** `:name` of each included build → its directory. */
        @get:Input
        val includedBuilds: MapProperty<String, String>
    }

    override fun execute(parameters: Parameters) {
        // A defect in the report must not replace the build's own failure.
        runCatching { write(parameters) }.onFailure { logger.warn("The build report could not be written.", it) }
    }

    private fun write(parameters: Parameters) {
        val environment = System.getenv()
        val inGitHubActions = environment["GITHUB_ACTIONS"] == "true"
        val files = ReportFiles(File(parameters.outputDirectory.get()), htmlFileName(environment))
        val failure = parameters.result.get().failure.orElse(null)
        if (failure == null) {
            // In CI a later passing build must not delete the report before the workflow uploads the report.
            if (!inGitHubActions) files.directory.deleteRecursively()
            return
        }

        val root = File(parameters.rootDirectory.get())
        val tasks = parameters.failures.get().failedTasks
        // Gradle cannot list the modules after a build script fails, and such a build has no failed tasks.
        val moduleDirectories = runCatching { parameters.modules.get() }.getOrDefault(emptyMap())
        val modules = moduleDirectories.map { (path, directories) ->
            val (directory, buildDirectory) = directories.lines()
            Module(path, File(directory), File(buildDirectory))
        } + tasks.mapNotNull { moduleOfIncludedBuild(it.path, parameters.includedBuilds.get()) }.distinct()
            .map { (path, directory) -> Module(path, directory, directory.resolve("build")) }
        val build = BuildRecord(
            modules = modules,
            failedTasks = tasks,
            compilerOutput = parameters.failures.get().compilerOutput,
            buildFailures = failuresOutsideTasks(failure),
            startedAt = parameters.failures.get().startedAt,
        )
        val report = createBuildReport(root, reportTitle(environment), parameters.command.get(), build)

        val links = if (inGitHubActions) sourceLinks(environment) else null
        writeBuildReport(report, files, links, build)
        logger.lifecycle("\n" + consoleDigest(report, files.html.toURI().toString().replaceFirst("file:/", "file:///")))
        if (inGitHubActions) {
            environment["GITHUB_STEP_SUMMARY"]?.let { appendStepSummary(report, links, File(it)) }
            gitHubAnnotations(report).forEach { logger.lifecycle(it) }
        }
    }

    private companion object {
        val logger = Logging.getLogger(WriteReportAction::class.java)
    }
}

/** Artifact names must be unique in a workflow run, and an unzipped artifact's name is its file name. */
internal fun htmlFileName(environment: Map<String, String>): String =
    listOfNotNull("build-failures", environment["GITHUB_JOB"]?.takeIf { environment["GITHUB_ACTIONS"] == "true" }).joinToString("-") + ".html"

/** GitHub Actions does not give a step its own name, so a workflow sets the name in `BUILD_REPORT_TITLE`. */
internal fun reportTitle(environment: Map<String, String>): String =
    "${environment["BUILD_REPORT_TITLE"]?.trim()?.ifEmpty { null } ?: "Build"} failed"

private fun sourceLinks(environment: Map<String, String>): SourceLinks? {
    val server = environment["GITHUB_SERVER_URL"] ?: return null
    val repository = environment["GITHUB_REPOSITORY"] ?: return null
    val commit = environment["GITHUB_SHA"] ?: return null
    return SourceLinks("$server/$repository", commit)
}

/** The message chains of the failures that no task caused. */
internal fun failuresOutsideTasks(failure: Throwable): List<List<String>> {
    val failures = if (failure.isType("MultipleBuildFailures")) failure.allCauses() else listOf(failure)
    return failures.filterNot { it.causedByTask() }.map { it.messages() }
}

private fun Throwable.causedByTask(): Boolean = generateSequence(this) { it.cause }.take(MAX_DEPTH).any { it.isType("TaskExecutionException") }

private fun Throwable.isType(simpleName: String): Boolean =
    generateSequence<Class<*>>(javaClass) { it.superclass }.any { it.simpleName == simpleName }

/** Gradle's multi-cause exceptions have a `getCauses` method. The exception types are internal to Gradle. */
private fun Throwable.allCauses(): List<Throwable> = runCatching {
    (javaClass.getMethod("getCauses").invoke(this) as List<*>).filterIsInstance<Throwable>()
}.getOrNull()?.ifEmpty { null } ?: listOfNotNull(cause)

private fun Throwable.messages(depth: Int = 0): List<String> =
    listOfNotNull(message) + if (depth < MAX_DEPTH) allCauses().flatMap { it.messages(depth + 1) } else emptyList()

private const val MAX_DEPTH = 10
