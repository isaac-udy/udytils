package dev.isaacudy.udytils.buildreport

import java.io.File

internal class RawCompilerError(val file: File, val line: Int, val column: Int?, val message: String)

private val kotlinError = Regex("""^e: (?:\[ksp] )?(?:file://)?(/.+?\.(?:kts|kt|java)):(\d+)(?::(\d+))?:? (.*)$""")
private val javaError = Regex("""^\s*(/.+?\.java):(\d+): error: (.*)$""")
private val otherDiagnostic = Regex("""^(?:[ewiv]: |> Task |warning:|\s*/.+\.java:\d+: ).*""")

/** Reads located errors from [chunks] of compiler output. Each chunk holds whole lines. */
internal fun parseCompilerErrors(chunks: Iterable<String>): List<RawCompilerError> = chunks.flatMap { chunk ->
    val errors = mutableListOf<RawCompilerError>()
    var continues = false
    for (line in chunk.lines()) {
        val kotlin = kotlinError.find(line)
        val java = if (kotlin == null) javaError.find(line) else null
        when {
            kotlin != null -> {
                val (path, row, column, message) = kotlin.destructured
                errors += RawCompilerError(File(path), row.toInt(), column.toIntOrNull(), message.trim())
                continues = true
            }
            java != null -> {
                val (path, row, message) = java.destructured
                errors += RawCompilerError(File(path), row.toInt(), null, message.trim())
                continues = false
            }
            line.isBlank() || otherDiagnostic.matches(line) -> continues = false
            continues -> {
                val last = errors.removeLast()
                errors += RawCompilerError(last.file, last.line, last.column, last.message + "\n" + line.trimEnd())
            }
        }
    }
    errors
}.distinctBy { listOf(it.file.path, it.line, it.column, it.message) }
