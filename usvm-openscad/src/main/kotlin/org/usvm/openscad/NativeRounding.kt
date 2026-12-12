package org.usvm.openscad

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal fun nativeOpenScadCommand(): List<String> = buildList {
    add(System.getenv("USVM_OPENSCAD_EXECUTABLE") ?: "openscad")
    if (System.getenv("USVM_OPENSCAD_STANDARD")?.let { it != "2021.01" } == true) {
        System.getenv("USVM_OPENSCAD_BACKEND")?.let { add("--backend=$it") }
    }
    for (feature in System.getenv("USVM_OPENSCAD_ENABLE").orEmpty().split(',')) {
        if (feature.isNotEmpty()) add("--enable=$feature")
    }
}


// The lazy rounding decisions also cache null. Retire a series worker after
// a failed probe, even if a candidate on another path masks that failure.
internal var roundingProbeFailed = false
    private set

internal fun probeFusedRounding(probe: String): Boolean? = probeNativeChoice(probe)

/** The source must echo two mutually exclusive alternatives in false/true order. */
internal fun probeNativeChoice(probe: String): Boolean? =
    runRoundingProbe(probe).also { if (it == null) roundingProbeFailed = true }

private fun runRoundingProbe(probe: String): Boolean? =
    try {
        val dir = Files.createTempDirectory("usvm-rounding-").toFile()
        try {
            val source = dir.resolve("check.scad")
            val output = dir.resolve("check.echo")
            source.writeText(probe)
            val process = ProcessBuilder(nativeOpenScadCommand() + listOf("-o", output.path, source.path))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || output.length() !in 1..256L) null
                else when (output.readText().trim()) {
                    "ECHO: true, false" -> false
                    "ECHO: false, true" -> true
                    else -> null
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            dir.deleteRecursively()
        }
    } catch (_: IOException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }
