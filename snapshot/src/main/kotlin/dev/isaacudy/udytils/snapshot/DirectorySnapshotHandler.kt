package dev.isaacudy.udytils.snapshot

import app.cash.paparazzi.Snapshot
import app.cash.paparazzi.SnapshotHandler
import java.awt.image.BufferedImage
import java.awt.image.BufferedImage.TYPE_INT_ARGB
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max

/**
 * A [SnapshotHandler] that writes/verifies golden PNGs at a **directory-grouped** path instead of
 * the stock flat `<testPkg>_<testClass>_<testMethod>_<name>.png` scheme.
 *
 * The relative golden path (POSIX, `/`-separated, no extension) is passed straight through as the
 * Paparazzi snapshot `name`; e.g. `feature/campaigns/ui/CampaignManagementEmptyRolesPreview`. This
 * handler resolves that against the module's `snapshots/images/` directory and appends `.png`.
 * [PreviewSnapshotTestCase] derives those names from the preview's declaring package and function
 * name, but any test can pass its own.
 *
 * Why a custom handler: the stock `HtmlReportWriter` (report/record) and `SnapshotVerifier`
 * (verify) both compute the golden path via `Snapshot.toFileName`, which only joins with `_` (no
 * directories) and rejects `/`. So neither can produce a nested layout. This mirrors their
 * behaviour otherwise:
 *
 * - **report** (a plain test run): writes the rendered frame under `build/paparazzi/` without
 *   changing the committed golden.
 * - **record** (`paparazzi.test.record=true`): writes the rendered frame to the golden path,
 *   creating parent directories as needed.
 * - **verify** (`paparazzi.test.verify=true`): compares the rendered frame against the committed
 *   golden using the same `OffByTwo` pixel diff, `maxPercentDifference` threshold and width/height
 *   tolerance the stock `SnapshotVerifier`/`ImageUtils` use. A missing golden, an over-threshold
 *   difference, or a size mismatch fails the test; on failure a delta and the actual image are
 *   written under `build/paparazzi/failures/…` and the assertion names both paths.
 *
 * The system properties consumed here are exactly the ones the Paparazzi Gradle plugin sets for the
 * test task (`paparazzi.snapshot.dir`, `paparazzi.report.dir`, `paparazzi.failures.dir`,
 * `paparazzi.test.record`, `paparazzi.test.verify`,
 * `app.cash.paparazzi.maxPercentDifferenceDefault`) — so the plugin must be applied to the module
 * running these tests.
 *
 * @param failOnUniformRender when true (the default), a **record** run whose frame is a single flat
 *   colour fails instead of committing that blank as the golden — see [guardAgainstBlankRender]. Set
 *   it false only for a snapshot that is genuinely one solid colour.
 */
class DirectorySnapshotHandler(
    private val failOnUniformRender: Boolean = true,
) : SnapshotHandler {

    private val isRecording: Boolean =
        System.getProperty("paparazzi.test.record")?.toBoolean() == true

    private val isVerifying: Boolean =
        System.getProperty("paparazzi.test.verify")?.toBoolean() == true

    private val maxPercentDifference: Double =
        System.getProperty("app.cash.paparazzi.maxPercentDifferenceDefault")?.toDoubleOrNull() ?: 0.01

    /** `<sourceSetRoot>/snapshots` — goldens live in its `images/` subdirectory. */
    private val imagesDir: File =
        File(System.getProperty("paparazzi.snapshot.dir") ?: error("paparazzi.snapshot.dir not set"), "images")

    private val failuresDir: File?
        get() = System.getProperty("paparazzi.failures.dir")?.let { File(it).apply { mkdirs() } }

    private val reportImagesDir: File?
        get() = System.getProperty("paparazzi.report.dir")
            ?.let { File(it, "directory-snapshots").apply { mkdirs() } }

    override fun newFrameHandler(
        snapshot: Snapshot,
        frameCount: Int,
        fps: Int,
    ): SnapshotHandler.FrameHandler {
        val relativePath = snapshot.name
            ?: error("DirectorySnapshotHandler requires a snapshot name (the relative golden path)")
        val golden = File(imagesDir, "$relativePath.png")

        return object : SnapshotHandler.FrameHandler {
            override fun handle(image: BufferedImage) {
                if (isRecording) {
                    guardAgainstBlankRender(golden, image)
                    record(golden, image)
                } else if (isVerifying) {
                    verify(golden, image)
                } else {
                    // Match Paparazzi's default mode: render a report artifact, but never mutate
                    // source-controlled goldens unless the explicit record task is running.
                    report(relativePath, image)
                }
            }

            override fun close() = Unit
        }
    }

    override fun close() = Unit

    private fun record(golden: File, image: BufferedImage) {
        golden.parentFile?.mkdirs()
        ImageIO.write(image, "PNG", golden)
    }

    /**
     * Fails a record run whose frame is a single flat colour, rather than committing it as the
     * golden. A preview that measures to nothing renders as a uniform fill — classically a root
     * `Modifier.verticalScroll(...)` under `RenderingMode.V_SCROLL`, whose unbounded height leaves
     * the scroll container zero-sized. Silently recording that blank is the dangerous half of the
     * bug: the golden verifies green forever while the screen goes uncovered. Only the record path
     * is guarded — a blank that regresses against a real golden already fails on verify.
     */
    private fun guardAgainstBlankRender(golden: File, image: BufferedImage) {
        if (!failOnUniformRender) return
        val color = image.uniformColorOrNull() ?: return
        val (_, actualFile, recordFile) =
            writeFailureArtifacts(golden, reason = "Blank render: the frame is a single colour", actual = image)
        val message = buildString {
            appendLine(
                "Blank render: the frame is a single uniform colour (0x%08X) across the whole ".format(color) +
                    "${image.width}x${image.height} canvas — the preview measured to nothing, so recording " +
                    "it would commit an empty golden.",
            )
            appendLine(
                "The usual cause is a root Modifier.verticalScroll(...) under RenderingMode.V_SCROLL; render " +
                    "this preview with RenderingMode.NORMAL (the default), or bound the scroll below the root. " +
                    "If the preview really is one solid colour, construct the handler with failOnUniformRender = false.",
            )
            append("  golden path:   ${golden.absolutePath}")
            if (actualFile != null) append("\n  actual render: ${actualFile.absolutePath}")
            if (recordFile != null) append("\n  failure record: ${recordFile.absolutePath}")
        }
        println(message)
        throw AssertionError(message)
    }

    /** The single ARGB value shared by every pixel, or null when the image holds more than one colour. */
    private fun BufferedImage.uniformColorOrNull(): Int? {
        if (width == 0 || height == 0) return null
        val pixels = getRGB(0, 0, width, height, null, 0, width)
        val first = pixels[0]
        for (pixel in pixels) if (pixel != first) return null
        return first
    }

    private fun report(relativePath: String, image: BufferedImage) {
        val output = reportImagesDir?.resolve("$relativePath.png") ?: return
        output.parentFile?.mkdirs()
        ImageIO.write(image, "PNG", output)
    }

    private fun verify(golden: File, image: BufferedImage) {
        val expectedPath = golden.absolutePath
        if (!golden.exists()) {
            val recordFile = writeFailureArtifacts(golden, reason = "Missing golden image", actual = image).record
            throw AssertionError(
                "Missing golden image: no snapshot recorded at $expectedPath\n" +
                    "Record it with the module's recordPaparazzi task and --no-configuration-cache." +
                    recordFile?.let { "\n  failure record: ${it.absolutePath}" }.orEmpty(),
            )
        }

        val goldenImage = ImageIO.read(golden)
            ?: throw AssertionError(
                "Failed to read golden image at $expectedPath (corrupt file, or a git-LFS pointer instead of the PNG).",
            )

        val (deltaImage, percentDifference, differentPixels) = compare(goldenImage, image)

        val goldenW = goldenImage.width
        val goldenH = goldenImage.height
        val actualW = image.width
        val actualH = image.height

        val error: String? = when {
            percentDifference > maxPercentDifference ->
                "Images differ (by %.4f%%, tolerance %.4f%%)".format(percentDifference, maxPercentDifference)
            abs(goldenW - actualW) >= 2 ->
                "Widths differ too much: ${goldenW}x$goldenH (golden) vs ${actualW}x$actualH (actual)"
            abs(goldenH - actualH) >= 2 ->
                "Heights differ too much: ${goldenW}x$goldenH (golden) vs ${actualW}x$actualH (actual)"
            else -> null
        }

        if (error != null) {
            val (deltaFile, actualFile, recordFile) = writeFailureArtifacts(
                golden = golden,
                reason = if (percentDifference > maxPercentDifference) "Images differ" else error,
                actual = image,
                delta = deltaImage,
                percentDifference = percentDifference,
                expected = goldenImage,
            )
            val message = buildString {
                append(error)
                append(" ($differentPixels differing pixel(s))\n")
                append("  expected golden: $expectedPath\n")
                if (deltaFile != null) append("  delta image:     ${deltaFile.absolutePath}\n")
                if (actualFile != null) {
                    append("  actual render:   ${actualFile.absolutePath}\n")
                    append("  accept with:     mv ${actualFile.absolutePath} $expectedPath")
                }
                if (recordFile != null) append("\n  failure record: ${recordFile.absolutePath}")
            }
            println(message)
            throw AssertionError(message)
        }
    }

    private data class FailureArtifacts(val delta: File?, val actual: File?, val record: File?)

    /**
     * Writes the actual render, the delta when there is one, and a JSON record of the failure to the
     * failures directory. The udytils build report finds the record through the path in the test's message.
     */
    private fun writeFailureArtifacts(
        golden: File,
        reason: String,
        actual: BufferedImage,
        delta: BufferedImage? = null,
        percentDifference: Double? = null,
        expected: BufferedImage? = null,
    ): FailureArtifacts {
        val dir = failuresDir ?: return FailureArtifacts(null, null, null)
        val goldenPath = golden.toRelativeString(imagesDir).replace(File.separatorChar, '/').removeSuffix(".png")
        // Flatten the nested golden path so failure files stay in one directory but remain traceable.
        val flatName = goldenPath.replace('/', '_')
        val deltaFile = delta?.let {
            File(dir, "delta-$flatName.png").also { f -> ImageIO.write(it, "PNG", f) }
        }
        val actualFile = File(dir, "$flatName.png").also { f -> ImageIO.write(actual, "PNG", f) }
        val fields = listOf(
            "golden" to goldenPath.toJson(),
            "reason" to reason.toJson(),
            "percentDifference" to percentDifference?.toString(),
            "delta" to deltaFile?.absolutePath?.toJson(),
            "actual" to actualFile.absolutePath.toJson(),
            "expectedWidth" to expected?.width?.toString(),
            "actualWidth" to actual.width.toString(),
        )
        val recordFile = File(dir, "$flatName.json")
        recordFile.writeText(
            fields.filter { it.second != null }.joinToString(",\n", "{\n", "\n}\n") { (name, value) -> "  \"$name\": $value" },
        )
        return FailureArtifacts(deltaFile, actualFile, recordFile)
    }

    private fun String.toJson(): String = buildString {
        append('"')
        for (char in this@toJson) {
            when {
                char == '"' || char == '\\' -> append('\\').append(char)
                char < ' ' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        append('"')
    }

    private data class Comparison(
        val delta: BufferedImage,
        val percentDifference: Double,
        val differentPixels: Long,
    )

    /**
     * Pixel diff mirroring Paparazzi's default `OffByTwo` differ: pixels whose ARGB channels are all
     * within ±2 are treated as "similar" (not counted as different); fully transparent pixels on
     * both sides are ignored; the percentage is the summed absolute channel delta over the total
     * possible (w·h·3·256), with a fallback to the fraction of differing pixels when that sum rounds
     * to zero. The delta is the classic side-by-side expected|diff|actual strip.
     */
    private fun compare(golden: BufferedImage, actual: BufferedImage): Comparison {
        val expected = golden.toArgb()
        val expectedWidth = expected.width
        val expectedHeight = expected.height
        val actualWidth = actual.width
        val actualHeight = actual.height

        val maxWidth = max(expectedWidth, actualWidth)
        val maxHeight = max(expectedHeight, actualHeight)

        val deltaImage = BufferedImage(expectedWidth + maxWidth + actualWidth, maxHeight, TYPE_INT_ARGB)
        val g = deltaImage.graphics

        var delta = 0L
        var differentPixels = 0L
        val gray = 0x00808080

        for (y in 0 until maxHeight) {
            for (x in 0 until maxWidth) {
                val expectedRgb = if (x >= expectedWidth || y >= expectedHeight) gray else expected.getRGB(x, y)
                val actualRgb = if (x >= actualWidth || y >= actualHeight) gray else actual.getRGB(x, y)

                if (expectedRgb == actualRgb) {
                    deltaImage.setRGB(expectedWidth + x, y, gray)
                    continue
                }
                // Fully transparent on both sides: colours don't matter.
                if (expectedRgb and -0x1000000 == 0 && actualRgb and -0x1000000 == 0) {
                    deltaImage.setRGB(expectedWidth + x, y, gray)
                    continue
                }

                val deltaA = (actualRgb and -0x1000000).ushr(24) - (expectedRgb and -0x1000000).ushr(24)
                val deltaR = (actualRgb and 0xFF0000).ushr(16) - (expectedRgb and 0xFF0000).ushr(16)
                val deltaG = (actualRgb and 0x00FF00).ushr(8) - (expectedRgb and 0x00FF00).ushr(8)
                val deltaB = (actualRgb and 0x0000FF) - (expectedRgb and 0x0000FF)

                val newR = 128 + deltaR and 0xFF
                val newG = 128 + deltaG and 0xFF
                val newB = 128 + deltaB and 0xFF
                val avgAlpha =
                    ((expectedRgb and -0x1000000).ushr(24) + (actualRgb and -0x1000000).ushr(24)) / 2 shl 24
                val newRGB = avgAlpha or (newR shl 16) or (newG shl 8) or newB

                if (abs(deltaR) <= 2 && abs(deltaG) <= 2 && abs(deltaB) <= 2 && abs(deltaA) <= 2) {
                    // "Similar" — within OffByTwo tolerance, not counted as different.
                    deltaImage.setRGB(expectedWidth + x, y, 0xFF0000FF.toInt())
                    continue
                }

                differentPixels++
                deltaImage.setRGB(expectedWidth + x, y, newRGB)
                delta += abs(deltaR).toLong()
                delta += abs(deltaG).toLong()
                delta += abs(deltaB).toLong()
            }
        }

        g.drawImage(golden, 0, 0, null)
        g.drawImage(actual, expectedWidth + maxWidth, 0, null)
        g.dispose()

        val total = actualHeight.toLong() * actualWidth.toLong() * 3L * 256L
        var percentDifference = delta * 100.0 / total.toDouble()
        if (differentPixels > 0 && percentDifference == 0.0) {
            percentDifference = differentPixels * 100.0 / (actualWidth * actualHeight.toDouble())
        }

        return Comparison(deltaImage, percentDifference, differentPixels)
    }

    private fun BufferedImage.toArgb(): BufferedImage {
        if (type == TYPE_INT_ARGB) return this
        val converted = BufferedImage(width, height, TYPE_INT_ARGB)
        converted.graphics.apply {
            drawImage(this@toArgb, 0, 0, null)
            dispose()
        }
        return converted
    }
}
