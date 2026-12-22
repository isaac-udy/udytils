package dev.isaacudy.udytils.buildreport

import java.io.File

/** The files of a written report. */
class ReportFiles(val directory: File, htmlFileName: String) {
    val html: File = directory.resolve(htmlFileName)
    val summary: File = directory.resolve("summary.md")
    val evidence: File = directory.resolve("evidence")
}

/** Replaces [files] with [report], and copies the results of the failed test tasks of [build] and the snapshot images to the evidence folder. */
fun writeBuildReport(report: BuildReport, files: ReportFiles, links: SourceLinks?, build: BuildRecord) {
    files.directory.deleteRecursively()
    files.directory.mkdirs()
    files.html.writeText(htmlReport(report, links))
    files.summary.writeText(markdownSummary(report, links))

    for (task in build.failedTasks) {
        val module = build.moduleOf(task) ?: continue
        for (testTask in build.testResults(task).keys) {
            val target = files.evidence.resolve(evidenceName("${module.path}:$testTask"))
            module.buildDirectory.resolve("reports/tests/$testTask").takeIf(File::isDirectory)?.copyRecursively(target.resolve("html"), overwrite = true)
            module.buildDirectory.resolve("test-results/$testTask").listFiles { file -> file.extension == "xml" }.orEmpty()
                .forEach { it.copyTo(target.resolve("xml/${it.name}"), overwrite = true) }
        }
    }
    for (snapshot in report.snapshotFailures) {
        val name = evidenceName(snapshot.module) + "." + snapshot.shortName.replace(Regex("""[^\w.-]+"""), "_")
        snapshot.images.delta?.copyTo(files.evidence.resolve("snapshots/$name.delta.png"), overwrite = true)
        snapshot.images.actual?.copyTo(files.evidence.resolve("snapshots/$name.actual.png"), overwrite = true)
    }
}

/** `:feature:core:client:unitTest` as `feature.core.client.unitTest`: an artifact file name must not contain `:`. */
private fun evidenceName(path: String): String = path.trimStart(':').replace(':', '.').ifEmpty { "root" }

/** Adds [report] to the GitHub Actions [summaryFile] of the current step. GitHub rejects a file above 1 MiB. */
fun appendStepSummary(report: BuildReport, links: SourceLinks?, summaryFile: File) {
    val markdown = markdownSummary(report, links)
    val size = summaryFile.length() + markdown.toByteArray().size
    summaryFile.appendText(if (size < MAX_SUMMARY_BYTES) "$markdown\n" else "## ❌ ${report.headline}\n\nThe HTML report has the details.\n\n")
}

private const val MAX_SUMMARY_BYTES = 1_000_000
