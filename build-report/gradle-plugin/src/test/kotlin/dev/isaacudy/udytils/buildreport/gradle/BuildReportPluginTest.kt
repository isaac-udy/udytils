package dev.isaacudy.udytils.buildreport.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs real Gradle builds that fail in each supported way. */
class BuildReportPluginTest {
    private val project: File = Files.createTempDirectory("build-report-plugin").toFile().canonicalFile
    private val report = project.resolve("build/reports/build-failures")

    @AfterTest
    fun deleteProject() {
        project.deleteRecursively()
    }

    @Test
    fun `task failures are reported with and without a stored configuration cache entry`() {
        file("settings.gradle.kts", "$repositories\ninclude(\":broken\", \":tests\", \":other\", \":shared\")\nincludeBuild(\"tools\")")
        file("build.gradle.kts", "plugins {\n    id(\"dev.isaacudy.udytils.build-report\")\n    kotlin(\"jvm\") version \"$kotlinVersion\" apply false\n    kotlin(\"multiplatform\") version \"$kotlinVersion\" apply false\n}")
        file("broken/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        file("broken/src/main/kotlin/Broken.kt", "fun first(): Int = \"text\"\nfun second() = missing()\n")
        file("shared/build.gradle.kts", "plugins { kotlin(\"multiplatform\") }\nkotlin { jvm(); sourceSets { commonTest.dependencies { implementation(kotlin(\"test\")) } } }")
        file("shared/src/commonTest/kotlin/sample/SharedTest.kt", "package sample\n\nclass SharedTest {\n    @kotlin.test.Test fun subtracts() = kotlin.test.assertEquals(1, 3 - 1)\n}\n")
        file("other/build.gradle.kts", "tasks.register(\"publishAll\") { doLast { error(\"The upload was rejected.\") } }")
        for (module in listOf("tests", "tools")) {
            file("$module/build.gradle.kts", "plugins { java }\ndependencies { testImplementation(\"junit:junit:$junitVersion\") }")
            file(
                "$module/src/test/java/sample/SampleTest.java",
                "package sample;\n\npublic class SampleTest {\n    @org.junit.Test public void adds() {\n" +
                    "        org.junit.Assert.assertEquals(\"$module\", 4, 1 + 2);\n    }\n}\n",
            )
        }
        file("tools/settings.gradle.kts", repositories)
        val tasks = arrayOf(":broken:compileKotlin", ":tests:test", ":tools:test", ":other:publishAll", ":shared:allTests", "--continue")

        val stored = fail(*tasks)
        assertTaskFailures(stored)
        val reused = fail(*tasks)
        assertContains(reused.output, "Reusing configuration cache.")
        assertTaskFailures(reused)

        val summary = project.resolve("step-summary.md")
        val inActions = fail(
            *tasks,
            environment = mapOf(
                "GITHUB_ACTIONS" to "true", "BUILD_REPORT_TITLE" to "Build and Test", "GITHUB_JOB" to "tests", "GITHUB_STEP_SUMMARY" to summary.path,
                "GITHUB_SERVER_URL" to "https://github.com", "GITHUB_REPOSITORY" to "example/shop", "GITHUB_SHA" to "abc123",
            ),
        )
        assertTrue(report.resolve("build-failures-tests.html").isFile)
        assertContains(summary.readText(), "## ❌ Build and Test failed\n")
        assertContains(summary.readText(), "[`Broken.kt:2`](https://github.com/example/shop/blob/abc123/broken/src/main/kotlin/Broken.kt#L2)")
        assertTrue(inActions.output.lines().any { it.startsWith("::error file=broken/src/main/kotlin/Broken.kt,line=1,") })

        runner("help").build()
        assertFalse(report.exists())
    }

    private fun assertTaskFailures(result: BuildResult) {
        val summary = summary(result)
        assertContains(summary, "2 compiler errors<br>3 failed tests<br>1 other failed task\n")
        assertContains(summary, "`Broken.kt:1` Return type mismatch")
        assertContains(summary, "`Broken.kt:2` Unresolved reference 'missing'")
        assertContains(summary, "tests expected:<4> but was:<3>")
        assertContains(summary, "tools expected:<4> but was:<3>")
        assertContains(summary, "**subtracts**\n\n<dl><dd>\n\n<table><tr><td>Class</td><td><code>SharedTest</code></td></tr><tr><td>Module</td><td><code>:shared</code></td></tr>" +
            "<tr><td>Task</td><td><code>jvmTest</code></td></tr><tr><td>File</td><td><code>SharedTest.kt:4</code></td></tr></table>")
        assertContains(summary, "The upload was rejected.")
        assertEquals(listOf("shared.jvmTest", "tests.test", "tools.test"), report.resolve("evidence").list()?.sorted())
        assertTrue(report.resolve("evidence/tests.test/html/index.html").isFile)
        assertContains(result.output, "  Test    adds\n  Class   sample.SampleTest\n  Module  :tests\n  Task    test\n  File    tests/src/test/java/sample/SampleTest.java:5\n")
        assertFalse("could not be written" in result.output)
    }

    @Test
    fun `a build script failure is reported`() {
        file("settings.gradle.kts", repositories)
        file("build.gradle.kts", "plugins { id(\"dev.isaacudy.udytils.build-report\") }\nerror(\"The version is missing.\")")

        val summary = summary(fail("help"))

        assertContains(summary, "## ❌ Build failed\n")
        assertContains(summary, "The version is missing.")
    }

    @Test
    fun `a dependency that does not resolve is reported`() {
        file("settings.gradle.kts", repositories)
        file(
            "build.gradle.kts",
            "plugins {\n    java\n    id(\"dev.isaacudy.udytils.build-report\")\n}\n" +
                "dependencies { implementation(\"dev.isaacudy.udytils:does-not-exist:1.0\") }",
        )
        file("src/main/java/A.java", "class A {}")

        assertContains(summary(fail("compileJava")), "Could not find dev.isaacudy.udytils:does-not-exist:1.0")
    }

    private fun summary(result: BuildResult): String {
        val file = report.resolve("summary.md")
        assertTrue(file.isFile, "The build wrote no report:\n${result.output}")
        return file.readText()
    }

    private fun fail(vararg arguments: String, environment: Map<String, String> = emptyMap()): BuildResult =
        runner(*arguments, environment = environment).buildAndFail()

    private fun runner(vararg arguments: String, environment: Map<String, String> = emptyMap()): GradleRunner = GradleRunner.create()
        .withProjectDir(project)
        .withTestKitDir(File(System.getProperty("testKitDirectory")))
        .withPluginClasspath()
        // CI sets the GitHub Actions variables for this test too.
        .withEnvironment(System.getenv().filterKeys { !it.startsWith("GITHUB_") && it != "BUILD_REPORT_TITLE" } + environment)
        .withArguments(*arguments, "--console=plain", "--max-workers=2")

    private fun file(path: String, content: String) {
        project.resolve(path).also { it.parentFile.mkdirs() }.writeText(content)
    }

    init {
        file("gradle.properties", "org.gradle.configuration-cache=true\norg.gradle.jvmargs=-Xmx1g\nkotlin.compiler.execution.strategy=in-process\n")
    }

    private companion object {
        val kotlinVersion: String = System.getProperty("kotlinVersion")
        val junitVersion: String = System.getProperty("junitVersion")
        val repositories = """
            pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
            dependencyResolutionManagement { repositories { mavenCentral() } }
        """.trimIndent()
    }
}
