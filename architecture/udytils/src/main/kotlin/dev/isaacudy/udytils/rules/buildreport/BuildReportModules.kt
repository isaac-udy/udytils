package dev.isaacudy.udytils.rules.buildreport

import dev.isaacudy.udytils.architecture.Describe
import dev.isaacudy.udytils.architecture.RuleGroup
import dev.isaacudy.udytils.rules.Packages
import dev.isaacudy.udytils.rules.forbiddenImports

@Describe(
    "The build-report family writes a report of the failures of a Gradle build: a core library with " +
        "the parsers and renderers, and a Gradle plugin that collects the failures. It is fully " +
        "standalone within udytils.",
)
object BuildReportModules : RuleGroup() {

    @Describe("The build-report family must not depend on any other udytils family")
    val standaloneFamily by rule {
        rationale(
            "the plugin reads the output of the architecture and snapshot families as text and JSON, " +
                "so a build that uses neither family can apply the plugin",
        )
        scope { scope, exempt ->
            forbiddenImports(
                scope = scope,
                exempt = exempt,
                inFiles = { "/build-report/" in it },
                forbidden = listOf(Packages.UDYTILS),
                allowed = listOf(Packages.BUILD_REPORT),
                because = "the build-report family is standalone within udytils",
            )
        }
    }
}
