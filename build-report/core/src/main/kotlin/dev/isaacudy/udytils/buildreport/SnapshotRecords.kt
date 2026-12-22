package dev.isaacudy.udytils.buildreport

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** The JSON file that the udytils `snapshot` harness writes beside the images of a failed snapshot. */
@Serializable
internal data class SnapshotRecord(
    val golden: String,
    val reason: String,
    val percentDifference: Double? = null,
    val delta: String? = null,
    val actual: String? = null,
    val expectedWidth: Int? = null,
    val actualWidth: Int? = null,
)

private val json = Json { ignoreUnknownKeys = true }
private val recordPath = Regex("""failure record:\s+(\S.*\.json)""")
private val stockDelta = Regex("""(?:file://)?(/\S.*?/delta-[^/]+\.png)""")
private val stockPercent = Regex("""differ \(by ([\d.]+)%""")

/** Reads the snapshot failure that a test's [message] refers to, or null when the test is not a snapshot test. */
internal fun readSnapshotRecord(testName: String, message: String): SnapshotRecord? {
    recordPath.find(message)?.let { match ->
        runCatching { json.decodeFromString<SnapshotRecord>(File(match.groupValues[1]).readText()) }.getOrNull()?.let { return it }
    }
    // Paparazzi's own verifier writes only the image that has the expected, difference and actual renders.
    val delta = stockDelta.find(message)?.groupValues?.get(1) ?: return null
    val percent = stockPercent.find(message)?.groupValues?.get(1)?.toDoubleOrNull()
    return SnapshotRecord(golden = testName, reason = "Images differ", percentDifference = percent, delta = delta)
}
