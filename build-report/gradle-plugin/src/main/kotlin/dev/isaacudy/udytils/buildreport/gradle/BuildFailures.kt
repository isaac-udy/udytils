package dev.isaacudy.udytils.buildreport.gradle

import dev.isaacudy.udytils.buildreport.FailedTask
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.tooling.Failure
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import java.util.concurrent.ConcurrentLinkedQueue

/** Collects the failed tasks and the compiler errors while the build runs. */
abstract class BuildFailures : BuildService<BuildServiceParameters.None>, OperationCompletionListener {
    private val tasks = ConcurrentLinkedQueue<FailedTask>()
    private val output = ConcurrentLinkedQueue<String>()

    internal val failedTasks: List<FailedTask> get() = tasks.toList()
    internal val compilerOutput: List<String> get() = output.toList()

    @Volatile
    internal var startedAt: Long = Long.MAX_VALUE
        private set

    @Synchronized
    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        startedAt = minOf(startedAt, event.result.startTime)
        val result = event.result as? TaskFailureResult ?: return
        tasks += FailedTask(event.descriptor.taskPath, result.failures.flatMap { it.messages() })
    }

    internal fun recordOutput(text: CharSequence) {
        if ("e: " in text || ": error: " in text) output += text.toString()
    }

    private fun Failure.messages(): List<String> = listOfNotNull(message) + causes.orEmpty().flatMap { it.messages() }
}
