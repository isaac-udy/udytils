package dev.isaacudy.udytils.buildreport

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BuildReportTest {
    private val directory: File = Files.createTempDirectory("build-report").toFile().canonicalFile
    private val project = SampleProject(directory.resolve("project"))
    private val report = project.report()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun `every compile error is reported with its position`() {
        val failure = report.compileFailures.single()

        assertEquals(":app:client:desktop", failure.module)
        assertEquals(listOf(14, 21), failure.errors.map { it.location?.line })
        assertEquals("app/client/desktop/src/main/kotlin/app/client/DesktopShell.kt", failure.errors.first().location?.path)
    }

    @Test
    fun `a compile error belongs to the module that contains the file`() {
        val cart = "${project.root}/feature/cart/server/src/main/kotlin/Cart.kt"
        val mixed = createBuildReport(
            project.root, "", "",
            BuildRecord(
                modules = project.modules,
                failedTasks = listOf(":app:server:compileKotlin", ":feature:cart:server:compileKotlin").map { FailedTask(it, listOf("Compilation error")) },
                compilerOutput = listOf("e: file://$cart:3:1 Unresolved reference 'x'."),
            ),
        )

        assertEquals(listOf(null, 3), mixed.compileFailures.map { it.errors.single().location?.line })
    }

    @Test
    fun `a compile task with no captured output reports Gradle's message`() {
        val failed = FailedTask(":app:server:compileKotlin", listOf("Execution failed for task ':app:server:compileKotlin'.", "A failure occurred while executing X", "Return type mismatch."))

        val error = createBuildReport(project.root, "", "", BuildRecord(project.modules, listOf(failed))).compileFailures.single().errors.single()

        assertEquals(CompilerError(null, "Return type mismatch."), error)
    }

    @Test
    fun `a test that fails in two tasks is one failure`() {
        val test = report.testFailures.single { it.className == "feature.cart.client.ui.CartViewModelTest" }

        assertEquals(listOf("testAndroidHostTest", "unitTest"), test.tasks)
        assertEquals("total includes every item", test.testName)
        assertEquals("expected: <CartState(items=2, total=£24.00)> but was: <CartState(items=2, total=£12.00)>", test.message)
        assertEquals("feature/cart/client/src/commonTest/kotlin/feature/cart/client/ui/CartViewModelTest.kt:48", test.location.toString())
    }

    @Test
    fun `a Multiplatform aggregate task reports the tests of this build`() {
        val aggregate = listOf(FailedTask(":feature:cart:client:allTests", listOf("There were failing tests.")))
        val results = project.root.resolve("feature/cart/client/build/test-results/testAndroidHostTest")
        results.listFiles().orEmpty().forEach { it.setLastModified(1_000) }

        val report = createBuildReport(project.root, "", "", BuildRecord(project.modules, aggregate, startedAt = 2_000))

        assertEquals(listOf("unitTest"), report.testFailures.single().tasks)
        assertEquals(emptyList(), report.taskFailures)
        assertEquals(emptyList(), report.snapshotFailures)
    }

    @Test
    fun `a JS test's class name does not start with the task's name`() {
        val results = project.root.resolve("feature/cart/client/build/test-results/jsBrowserTest").apply { mkdirs() }
        results.resolve("TEST-js.xml").writeText(
            """
            <testsuite name="jsBrowserTest.sample.CartTest"><testcase name="adds[js, browser]" classname="jsBrowserTest.sample.CartTest">
            <failure message="AssertionError: Expected &lt;1&gt;, actual &lt;2&gt;.">AssertionError</failure></testcase></testsuite>
            """.trimIndent(),
        )
        val failed = FailedTask(":feature:cart:client:jsBrowserTest", listOf("There were failing tests."))

        val test = createBuildReport(project.root, "", "", BuildRecord(project.modules, listOf(failed))).testFailures.single()

        assertEquals("sample.CartTest > adds", test.title)
    }

    @Test
    fun `a failure inside a coroutine reports the line in the test`() {
        val test = report.testFailures.single { it.className == "feature.cart.server.data.CartRepositoryTest" }

        assertEquals(33, test.location?.line)
        assertEquals("PSQLException: ERROR: column \"expires_at\" does not exist\n  Position: 34", test.message)
        assertContains(test.stackTrace, "CartRepository.removeExpired")
        assertContains(test.stackTrace, "… 2 framework frames")
        assertFalse("BaseContinuationImpl" in test.stackTrace)
    }

    @Test
    fun `an architecture rule failure lists each violation`() {
        val rule = report.ruleFailures.single()

        assertEquals("ClientDomain.DomainModel.noDomainInterfaceProperties", rule.ruleId)
        assertEquals(listOf(9, 12), rule.violations.map { it.location?.line })
        assertEquals("domain model holds domain interface `RemoveCartItem`", rule.violations.last().message)
    }

    @Test
    fun `an architecture violation with no source position keeps its text`() {
        val rule = assertNotNull(parseRuleFailure("[Project.modules] Modules must be listed\n  - :feature:cart: is not listed"))

        assertNull(rule.violations.single().path)
        assertEquals(":feature:cart: is not listed", rule.violations.single().message)
        assertNull(parseRuleFailure("[1, 2] expected"))
    }

    @Test
    fun `a snapshot failure points to its preview annotation`() {
        val (missing, changed) = report.snapshotFailures

        assertEquals("CartEmptyPreview.Dark", missing.shortName)
        assertEquals("Missing golden image", missing.summary)
        assertEquals(10, missing.preview?.line)
        assertEquals("3.2% different", changed.summary)
        assertEquals(6, changed.preview?.line)
        assertTrue(assertNotNull(changed.images.delta).isFile)
    }

    @Test
    fun `a snapshot failure from Paparazzi's own verifier is read from the message`() {
        val record = readSnapshotRecord("button", "Images differ (by 1.5%) - see details in file:///tmp/build/paparazzi/failures/delta-a_ButtonTest_button.png")

        assertEquals("/tmp/build/paparazzi/failures/delta-a_ButtonTest_button.png", record?.delta)
        assertEquals(1.5, record?.percentDifference)
    }

    @Test
    fun `annotations have repository paths and escaped text`() {
        val annotations = gitHubAnnotations(report)

        assertEquals(6, annotations.size)
        assertContains(annotations.first(), "::error file=app/client/desktop/src/main/kotlin/app/client/DesktopShell.kt,line=14,col=9,title=Compile error::")
        assertTrue(annotations.last().endsWith("title=Snapshot CartScreenPreview::3.2%25 different"))
        assertTrue(annotations.none { '\n' in it })
    }

    @Test
    fun `a file in a git submodule has no link and no annotation`() {
        project.root.resolve("app/client/desktop/.git").writeText("gitdir: elsewhere")
        val submodule = project.report()

        assertEquals(4, gitHubAnnotations(submodule).size)
        assertFalse("blob/main/app/client/desktop" in markdownSummary(submodule, SourceLinks("https://github.com/example/shop", "main")))
    }

    @Test
    fun `the Markdown summary escapes messages and limits each section`() {
        val errors = (1..15).map { CompilerError(SourceLocation("A.kt", it), "expected 'List<*>' but `a_b` was *c*") }
        val markdown = markdownSummary(BuildReport("Build failed", "./gradlew build", compileFailures = listOf(CompileFailure(":a", listOf("compileKotlin"), errors))))

        assertContains(markdown, "## ❌ Build failed\n\n`./gradlew build`\n\n15 compiler errors\n\n<details>\n<summary><b>Compiler errors [15]</b></summary>\n\n")
        assertContains(markdown, """- `A.kt:1` expected 'List&lt;\*>' but `a_b` was \*c\*""")
        assertContains(markdown, "… 5 more errors in the HTML report")
        assertFalse("A.kt:11" in markdown)
    }

    @Test
    fun `a message that contains a code fence stays inside its block`() {
        val markdown = markdownSummary(BuildReport("Build failed", "x", taskFailures = listOf(TaskFailure(":a", "```\n# title\n```"))))

        assertContains(markdown, "````\n```\n# title\n```\n````")
    }

    @Test
    fun `the report folder is flat and the HTML file has no linked files`() {
        val files = ReportFiles(directory.resolve("report"), "build-failures.html")
        files.directory.mkdirs()
        files.directory.resolve("previous.html").writeText("")

        writeBuildReport(report, files, null, project.build)

        val html = files.html.readText()
        assertEquals(2, Regex("""<img [^>]*src="data:image/png;base64,""").findAll(html).count())
        assertFalse(Regex("""<link\b|<script[^>]* src""").containsMatchIn(html))
        assertContains(html, """expected: &lt;<span class="expected">CartState(items=2, total=£24.00)</span>&gt;""")
        assertEquals(5, Regex("""<details class="section">""").findAll(html).count())
        assertContains(html, "<h3>feature.cart.client.ui.CartViewModelTest &gt; total includes every item</h3>")
        for (id in listOf("compiler", "rule", "test", "snapshot", "task")) {
            assertContains(html, "href=\"#$id\"")
            assertContains(html, "id=\"$id\"")
        }
        assertEquals(listOf("build-failures.html", "evidence", "summary.md"), files.directory.list()?.sorted())
        assertEquals(
            listOf(
                "feature.cart.client.testAndroidHostTest", "feature.cart.client.unitTest", "feature.cart.server.adapterTest",
                "platform.common.architecture.verifyArchitecture", "snapshots",
            ),
            files.evidence.list()?.sorted(),
        )
    }

    @Test
    fun `a step summary near GitHub's limit gets only the headline`() {
        val summary = directory.resolve("step.md").apply { writeText("x".repeat(999_900)) }

        appendStepSummary(report, null, summary)

        assertTrue(summary.length() < 1_048_576)
        assertContains(summary.readText(), "The HTML report has the details.")
    }

    @Test
    fun `compiler output from Kotlin, KSP and Java is read`() {
        val errors = parseCompilerErrors(
            listOf(
                "e: file:///p/A.kt:1:2 First line\nsecond line\nw: file:///p/A.kt:3:1 A warning",
                "e: [ksp] /p/B.kt:7: No binding",
                "/p/C.java:19: error: cannot find symbol\n    code",
                "e: Daemon compilation failed: null",
            ),
        )

        assertEquals(listOf("A.kt:1:First line\nsecond line", "B.kt:7:No binding", "C.java:19:cannot find symbol"), errors.map { "${it.file.name}:${it.line}:${it.message}" })
    }
}
