package dev.isaacudy.udytils.buildreport

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Writes a report from invented failures: `./gradlew :build-report:core:sampleReport`. */
fun main(arguments: Array<String>) {
    val output = File(arguments.single())
    output.deleteRecursively()
    val project = SampleProject(output.resolve("project"))
    val nothing = BuildRecord(emptyList(), emptyList())
    write(output.resolve("report"), project.report(), project.build)
    write(
        output.resolve("report-snapshots"),
        BuildReport("Snapshots failed", "./gradlew snapshotTest --continue", snapshotFailures = project.report().snapshotFailures),
        nothing,
    )
    write(output.resolve("report-build-script"), buildScriptFailure, nothing)
    write(output.resolve("report-many-failures"), manyFailures(), nothing)
}

private fun write(directory: File, report: BuildReport, build: BuildRecord) {
    val files = ReportFiles(directory, "build-failures.html")
    writeBuildReport(report, files, SourceLinks("https://github.com/example/shop", "main"), build)
    directory.resolve("console.txt").writeText(consoleDigest(report, files.html.toURI().toString().replaceFirst("file:/", "file:///")) + "\n")
    directory.resolve("annotations.txt").writeText(gitHubAnnotations(report).joinToString("\n", postfix = "\n"))
    println("Sample report: $directory")
}

private val buildScriptFailure = BuildReport(
    title = "Build failed",
    command = "./gradlew unitTest --continue",
    buildFailures = listOf(
        BuildFailure(
            "Build file '/work/shop/app/server/build.gradle.kts' line: 12\nA problem occurred evaluating project ':app:server'.\n" +
                "Project with path ':feature:basket:server' could not be found in project ':app:server'.",
        ),
    ),
)

private fun manyFailures(): BuildReport {
    val screen = "feature/cart/client/src/commonMain/kotlin/feature/cart/client/ui/CartScreen.kt"
    return BuildReport(
        title = "Unit tests failed",
        command = "./gradlew compileKotlinJvm unitTest --continue",
        compileFailures = listOf(
            CompileFailure(":feature:cart:client", listOf("compileKotlinJvm", "compileKotlinWasmJs"), (1..34).map { line ->
                CompilerError(SourceLocation(screen, 10 + line, 9), "Unresolved reference 'CartTokens'.")
            }),
        ),
        testFailures = (1..26).map { number ->
            TestFailure(
                module = ":feature:orders:server", tasks = listOf("adapterTest"), className = "feature.orders.server.data.OrderRepositoryTest",
                testName = "order state $number is stored", message = "PSQLException: Connection to localhost:5433 refused.",
                stackTrace = "", location = null,
            )
        },
    )
}

/** A project on disk with one failure of each type, in the formats that Gradle, Kotlin, JUnit and the udytils harnesses write. */
internal class SampleProject(root: File) {
    val root: File = root.absoluteFile.normalize()

    val modules = listOf(":", ":app:client:desktop", ":app:server", ":feature:cart:client", ":feature:cart:server", ":platform:common:architecture")
        .map { path ->
            val directory = if (path == ":") this.root else this.root.resolve(path.removePrefix(":").replace(':', '/'))
            Module(path, directory, directory.resolve("build"))
        }

    val failedTasks = listOf(
        FailedTask(
            ":app:client:desktop:compileKotlin",
            listOf(
                "Execution failed for task ':app:client:desktop:compileKotlin'.",
                "A failure occurred while executing org.jetbrains.kotlin.compilerRunner.btapi.BuildToolsApiCompilationWork",
                "Unresolved reference 'CartBadge'.",
            ),
        ),
        testTask(":feature:cart:client:unitTest"),
        testTask(":feature:cart:client:testAndroidHostTest"),
        testTask(":feature:cart:server:adapterTest"),
        testTask(":platform:common:architecture:verifyArchitecture"),
        FailedTask(
            ":app:server:smokeTestFatJar",
            listOf(
                "Execution failed for task ':app:server:smokeTestFatJar'.",
                "The server did not answer http://localhost:8080/health within 30 s.\nLast output: Address already in use",
            ),
        ),
    )

    private val shell = "app/client/desktop/src/main/kotlin/app/client/DesktopShell.kt"

    val build = BuildRecord(modules, failedTasks, compilerOutput = listOf(
        "e: file://${this.root}/$shell:14:9 Unresolved reference 'CartBadge'.\n",
        "e: file://${this.root}/$shell:21:34 Argument type mismatch: actual type is 'Flow<List<CartItem>>', but 'List<CartItem>' was expected.\n",
    ))

    init {
        source(shell, "app.client", "fun desktopShell() = Unit")
        source(
            "feature/cart/client/src/commonMain/kotlin/feature/cart/client/ui/CartScreen.kt",
            "feature.cart.client.ui",
            "@Composable\nfun CartScreen() = Unit\n\n@Preview\n@Composable\nprivate fun CartScreenPreview() = CartScreen()\n\n" +
                "@Preview(name = \"Dark\")\n@Composable\nprivate fun CartEmptyPreview() = CartScreen()",
        )
        source("feature/cart/client/src/commonTest/kotlin/feature/cart/client/ui/CartViewModelTest.kt", "feature.cart.client.ui", "class CartViewModelTest")
        source("feature/cart/server/src/test/kotlin/feature/cart/server/data/CartRepositoryTest.kt", "feature.cart.server.data", "class CartRepositoryTest")

        val totalMessage = "org.opentest4j.AssertionFailedError: expected: <CartState(items=2, total=£24.00)> but was: <CartState(items=2, total=£12.00)>"
        val totalTrace = """
            $totalMessage
            	at org.junit.jupiter.api.AssertionFailureBuilder.build(AssertionFailureBuilder.java:151)
            	at org.junit.jupiter.api.Assertions.assertEquals(Assertions.java:1145)
            	at kotlin.test.junit5.JUnit5Asserter.assertEquals(JUnitSupport.kt:32)
            	at feature.cart.client.ui.CartViewModelTest.total includes every item(CartViewModelTest.kt:48)
            	at java.base/java.lang.reflect.Method.invoke(Method.java:580)
        """.trimIndent()
        val total = TestCase("feature.cart.client.ui.CartViewModelTest", "total includes every item()", totalMessage, totalTrace)
        results("feature/cart/client", "unitTest", total.copy(name = "total includes every item()[jvm]"))
        results(
            "feature/cart/client", "testAndroidHostTest", total,
            changedSnapshot("CartScreenPreview", 3.21, screen(items = 2, Color(0x2E7D32)), screen(items = 3, Color(0x1565C0))),
            missingSnapshot("CartEmptyPreview.Dark", screen(items = 0, Color(0x2E7D32))),
        )
        results(
            "feature/cart/server", "adapterTest",
            TestCase(
                "feature.cart.server.data.CartRepositoryTest",
                "removes an expired cart()",
                "org.postgresql.util.PSQLException: ERROR: column \"expires_at\" does not exist\n  Position: 34",
                """
                org.postgresql.util.PSQLException: ERROR: column "expires_at" does not exist
                  Position: 34
                	at org.postgresql.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2734)
                	at feature.cart.server.data.CartRepository.removeExpired(CartRepository.kt:71)
                	at feature.cart.server.data.CartRepositoryTest${'$'}removes an expired cart${'$'}1.invokeSuspend(CartRepositoryTest.kt:33)
                	at kotlin.coroutines.jvm.internal.BaseContinuationImpl.resumeWith(ContinuationImpl.kt:34)
                	at kotlinx.coroutines.DispatchedTask.run(DispatchedTask.kt:100)
                """.trimIndent(),
            ),
        )
        val model = "${this.root}/feature/cart/client/src/commonMain/kotlin/feature/cart/client/domain/Cart.kt"
        val rule = "org.opentest4j.AssertionFailedError: [ClientDomain.DomainModel.noDomainInterfaceProperties] A domain model must not " +
            "hold a domain interface: no property or constructor parameter whose type is a domain interface\n" +
            "  - $model:9:5: domain model holds domain interface `FlowOfCartItems`\n" +
            "  - $model:12:5: domain model holds domain interface `RemoveCartItem`"
        results("platform/common/architecture", "verifyArchitecture", TestCase("architecture.rules.ArchitectureTest", "noDomainInterfaceProperties", rule, rule))
    }

    fun report(): BuildReport = createBuildReport(
        root = root,
        title = "Build and Test failed",
        command = "./gradlew :app:client:desktop:compileKotlin verifyArchitecture unitTest adapterTest snapshotTest :app:server:smokeTestFatJar --continue",
        build = build,
    )

    data class TestCase(val className: String, val name: String, val message: String, val trace: String)

    private fun testTask(path: String) = FailedTask(path, listOf("Execution failed for task '$path'.", "There were failing tests. See the report at: file:///report"))

    private fun source(path: String, packageName: String, content: String) {
        root.resolve(path).also { it.parentFile.mkdirs() }.writeText("package $packageName\n\n$content\n")
    }

    private fun results(module: String, task: String, vararg cases: TestCase) {
        val directory = root.resolve("$module/build/test-results/$task").also { it.mkdirs() }
        cases.groupBy { it.className }.forEach { (name, tests) ->
            directory.resolve("TEST-$name.xml").writeText(
                tests.joinToString("\n", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"${name.xml()}\">\n", "\n</testsuite>\n") {
                    """<testcase name="${it.name.xml()}" classname="${it.className.xml()}" time="0.01"><failure message="${it.message.xml()}">${it.trace.xml()}</failure></testcase>"""
                },
            )
        }
    }

    private fun changedSnapshot(name: String, percent: Double, expected: BufferedImage, actual: BufferedImage): TestCase {
        val strip = BufferedImage(expected.width * 3, expected.height, BufferedImage.TYPE_INT_ARGB)
        for (x in 0 until expected.width) for (y in 0 until expected.height) {
            strip.setRGB(x, y, expected.getRGB(x, y))
            strip.setRGB(x + expected.width, y, if (expected.getRGB(x, y) == actual.getRGB(x, y)) 0x00808080 else 0xFFB3261E.toInt())
            strip.setRGB(x + expected.width * 2, y, actual.getRGB(x, y))
        }
        return snapshot(name, "Images differ", actual, strip, ""","percentDifference": $percent, "expectedWidth": ${expected.width}""")
    }

    private fun missingSnapshot(name: String, actual: BufferedImage) = snapshot(name, "Missing golden image", actual, null, "")

    private fun snapshot(name: String, reason: String, actual: BufferedImage, delta: BufferedImage?, fields: String): TestCase {
        val failures = root.resolve("feature/cart/client/build/paparazzi/failures").also { it.mkdirs() }
        val actualFile = failures.resolve("$name.png").also { ImageIO.write(actual, "PNG", it) }
        val deltaField = delta?.let { image ->
            val file = failures.resolve("delta-$name.png").also { ImageIO.write(image, "PNG", it) }
            ""","delta": "$file""""
        }.orEmpty()
        val record = failures.resolve("$name.json")
        record.writeText("""{"golden": "feature/cart/client/ui/$name", "reason": "$reason", "actual": "$actualFile", "actualWidth": ${actual.width}$deltaField$fields}""")
        val message = "java.lang.AssertionError: $reason\n  failure record: $record"
        return TestCase("feature.cart.client.PreviewSnapshotTest", "snapshot[feature.cart.client.ui.$name]", message, message)
    }

    private fun screen(items: Int, accent: Color): BufferedImage = BufferedImage(360, 560, BufferedImage.TYPE_INT_ARGB).apply {
        val graphics = createGraphics()
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.color = Color(0xFAFAFA)
        graphics.fillRect(0, 0, width, height)
        graphics.color = Color(0x202124)
        graphics.font = Font(Font.SANS_SERIF, Font.BOLD, 26)
        graphics.drawString("Your cart", 24, 56)
        graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
        if (items == 0) graphics.drawString("Your cart is empty", 24, 100)
        repeat(items) { index ->
            graphics.color = Color.WHITE
            graphics.fillRoundRect(20, 84 + index * 92, 320, 76, 14, 14)
            graphics.color = Color(0x202124)
            graphics.drawString("Item ${index + 1}", 40, 128 + index * 92)
            graphics.drawString("£12.00", 270, 128 + index * 92)
        }
        graphics.color = accent
        graphics.fillRoundRect(20, 484, 320, 52, 26, 26)
        graphics.color = Color.WHITE
        graphics.drawString("Check out", 145, 516)
        graphics.dispose()
    }

    private fun String.xml() = replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;").replace("\n", "&#10;")
}
