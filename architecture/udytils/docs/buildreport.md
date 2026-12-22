> [!NOTE]
> **This file is generated. Do not edit it directly.**
> Generated from the `@Describe` annotations in `src/main/kotlin/dev/isaacudy/udytils/rules/buildreport/` and the `*.examples.md` files beside them.
> Regenerate with `UPDATE_ARCHITECTURE_DOCS=true ./gradlew :udytils-architecture:test`.

# [Build Report Modules](../src/main/kotlin/dev/isaacudy/udytils/rules/buildreport/BuildReportModules.kt)

The build-report family writes a report of the failures of a Gradle build: a core library with the parsers and renderers, and a Gradle plugin that collects the failures. It is fully standalone within udytils.

##### Rules

* The build-report family must not depend on any other udytils family
    * **Why:** the plugin reads the output of the architecture and snapshot families as text and JSON, so a build that uses neither family can apply the plugin
