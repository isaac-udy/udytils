package dev.isaacudy.udytils.buildreport

import java.io.File

/** A Gradle module, or an included build. */
class Module(val path: String, val directory: File, val buildDirectory: File)

/** Finds source files in the modules under [root]. */
internal class Sources(private val root: File, modules: Collection<Module>) {
    private val byDepth = modules.sortedByDescending { it.directory.path.length }
    private val files = mutableMapOf<String, List<File>>()

    /** The module with the closest directory above [file]. */
    fun moduleOf(file: File): Module? = byDepth.firstOrNull { file.startsWith(it.directory) }

    fun location(file: File, line: Int?, column: Int? = null): SourceLocation {
        val absolute = if (file.isAbsolute) file else root.resolve(file)
        if (!absolute.startsWith(root)) return SourceLocation(absolute.invariantSeparatorsPath, line, column, inRepository = false)
        // A submodule's directory contains its own `.git` file.
        val inSubmodule = generateSequence(absolute.parentFile) { it.parentFile }.takeWhile { it != root }.any { it.resolve(".git").exists() }
        return SourceLocation(absolute.relativeTo(root).invariantSeparatorsPath, line, column, inRepository = !inSubmodule)
    }

    fun find(module: Module, fileName: String, packageName: String): File? =
        sourceFiles(module).filter { it.name == fileName }.let { found ->
            found.singleOrNull() ?: found.firstOrNull { it.declaresPackage(packageName) }
        }

    /**
     * The `@Preview` line of the function that renders [golden], such as `feature/core/ui/ScreenPreview` or
     * `feature/core/ui/ScreenPreview.Dark`.
     */
    fun findPreview(module: Module, golden: String): SourceLocation? {
        val packageName = golden.substringBeforeLast('/', "").replace('/', '.')
        val function = golden.substringAfterLast('/').substringBefore('.')
        if (!function.matches(Regex("""\w+"""))) return null
        val declaration = Regex("""\bfun\s+$function\s*\(""")
        return sourceFiles(module).firstNotNullOfOrNull { file ->
            val text = file.readText()
            if (!declaration.containsMatchIn(text) || !file.declaresPackage(packageName)) return@firstNotNullOfOrNull null
            val lines = text.lines()
            val functionLine = lines.indexOfFirst(declaration::containsMatchIn)
            val annotation = (functionLine downTo maxOf(0, functionLine - MAX_ANNOTATION_LINES))
                .takeWhile { it == functionLine || !lines[it].trim().let { line -> line == "}" || line.isEmpty() } }
                .firstOrNull { Regex("""@\w*Preview\w*""").containsMatchIn(lines[it]) }
            location(file, (annotation ?: functionLine) + 1)
        }
    }

    private fun sourceFiles(module: Module): List<File> = files.getOrPut(module.path) {
        module.directory.resolve("src").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.sortedBy { it.path }.toList()
    }

    private fun File.declaresPackage(name: String): Boolean =
        useLines { lines -> lines.map(String::trim).firstOrNull { it.startsWith("package ") } }
            .orEmpty().removePrefix("package ").substringBefore("//").trim().removeSuffix(";") == name

    private companion object {
        const val MAX_ANNOTATION_LINES = 20
    }
}
