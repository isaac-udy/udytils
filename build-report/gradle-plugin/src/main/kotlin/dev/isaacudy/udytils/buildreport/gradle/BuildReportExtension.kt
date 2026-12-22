package dev.isaacudy.udytils.buildreport.gradle

import org.gradle.api.file.DirectoryProperty

/** The `buildReport { }` block. */
abstract class BuildReportExtension {
    /** Where the report is written. Defaults to `build/reports/build-failures`. A failed build replaces the directory. */
    abstract val outputDirectory: DirectoryProperty
}
