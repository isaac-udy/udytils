package dev.isaacudy.udytils.buildreport.gradle

import org.gradle.api.Action
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.flow.FlowProviders
import org.gradle.api.flow.FlowScope
import org.gradle.api.logging.StandardOutputListener
import org.gradle.api.provider.Provider
import org.gradle.build.event.BuildEventsListenerRegistry
import java.io.File
import javax.inject.Inject

/**
 * Writes a report when the build fails: one HTML file, a Markdown summary, and a digest on the console.
 * In GitHub Actions the plugin also adds the summary to the step summary and prints annotations.
 *
 * Apply at the root project. The plugin does nothing in an included build, because Gradle reports the
 * included build's failed tasks to the root build.
 */
abstract class BuildReportPlugin @Inject constructor(
    private val buildEvents: BuildEventsListenerRegistry,
    private val flowScope: FlowScope,
    private val flowProviders: FlowProviders,
) : Plugin<Project> {

    override fun apply(project: Project) {
        require(project == project.rootProject) { "dev.isaacudy.udytils.build-report must be applied to the root project." }
        val extension = project.extensions.create("buildReport", BuildReportExtension::class.java)
        extension.outputDirectory.convention(project.layout.buildDirectory.dir("reports/build-failures"))
        if (project.gradle.parent != null) return

        val failures = project.gradle.sharedServices.registerIfAbsent("udytilsBuildFailures", BuildFailures::class.java) {}
        buildEvents.onTaskCompletion(failures)
        project.allprojects { module ->
            module.tasks.configureEach { task ->
                if (task.printsCompilerErrors()) {
                    task.usesService(failures)
                    task.doFirst(RecordCompilerOutput(failures))
                }
            }
        }

        val root = project.rootDir
        flowScope.always(WriteReportAction::class.java) { spec ->
            with(spec.parameters) {
                this.failures.set(failures)
                result.set(flowProviders.buildWorkResult)
                rootDirectory.set(root.absolutePath)
                outputDirectory.set(extension.outputDirectory.map { it.asFile.absolutePath })
                command.set((listOf("./gradlew") + project.gradle.startParameter.commandLine()).joinToString(" "))
                modules.set(project.provider {
                    project.allprojects.associate { it.path to "${it.projectDir.absolutePath}\n${it.layout.buildDirectory.get().asFile.absolutePath}" }
                })
                includedBuilds.set(project.provider {
                    project.gradle.includedBuilds.associate { ":${it.name}" to it.projectDir.absolutePath }
                })
            }
        }
    }
}

private fun org.gradle.StartParameter.commandLine(): List<String> =
    taskNames + excludedTaskNames.flatMap { listOf("-x", it) } + listOfNotNull("--continue".takeIf { isContinueOnFailure })

/** The Kotlin Gradle plugin is not on this plugin's classpath, so the task types are matched by name. */
private val compilerTaskTypes = setOf(
    "org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask",
    "org.jetbrains.kotlin.gradle.tasks.AbstractKotlinNativeCompile",
    "com.google.devtools.ksp.gradle.KspAATask",
    "com.google.devtools.ksp.gradle.KspTask",
)

private fun Task.printsCompilerErrors(): Boolean {
    fun Class<*>.matches(): Boolean =
        name in compilerTaskTypes || interfaces.any { it.matches() } || superclass?.matches() == true
    return this is org.gradle.api.tasks.compile.JavaCompile || javaClass.matches()
}

/** Gradle's failure for a compile task contains only the first error, so the other errors are read from the task's output. */
private class RecordCompilerOutput(private val failures: Provider<BuildFailures>) : Action<Task> {
    override fun execute(task: Task) {
        val service = failures.get()
        val listener = StandardOutputListener { service.recordOutput(it) }
        task.logging.addStandardErrorListener(listener)
        task.logging.addStandardOutputListener(listener)
    }
}

internal fun moduleOfIncludedBuild(taskPath: String, includedBuilds: Map<String, String>): Pair<String, File>? {
    val modulePath = taskPath.substringBeforeLast(':')
    val (build, directory) = includedBuilds.entries.firstOrNull { modulePath == it.key || modulePath.startsWith("${it.key}:") } ?: return null
    // The root build cannot read an included build's project directories, so the default layout is assumed.
    return modulePath to File(directory).resolve(modulePath.removePrefix(build).removePrefix(":").replace(':', '/'))
}
