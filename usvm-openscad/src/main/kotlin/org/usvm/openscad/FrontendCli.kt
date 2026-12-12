package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import java.io.File
import java.io.IOException
import java.io.Reader
import java.nio.file.Files
import kotlin.system.exitProcess

// Declarative library modules can produce hundreds of nested let/at expressions in the IR.
internal const val MACHINE_IR_NESTING_LIMIT = 1024

internal class MachineIrDepthExceeded : RuntimeException("Machine IR exceeds $MACHINE_IR_NESTING_LIMIT JSON levels")

internal fun readMachineIr(reader: Reader): JsonObject {
    val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
    val json = gson.newJsonReader(reader).apply { nestingLimit = MACHINE_IR_NESTING_LIMIT }
    val program = try {
        gson.fromJson<JsonObject>(json, JsonObject::class.java) ?: throw JsonParseException("Expected an IR program")
    } catch (error: JsonParseException) {
        val cause = error.cause
        if (cause is MalformedJsonException && cause.message?.startsWith("Nesting limit $MACHINE_IR_NESTING_LIMIT reached") == true) {
            throw MachineIrDepthExceeded()
        }
        throw error
    }
    try {
        if (json.peek() != JsonToken.END_DOCUMENT) throw JsonParseException("Unexpected trailing data after machine IR")
    } catch (error: MalformedJsonException) {
        throw JsonParseException(error)
    }
    return program
}

fun main(args: Array<String>) {
    if (args.firstOrNull() in setOf("inspect", "analyze")) {
        runSourcePipeline(args)
    } else if (args.firstOrNull() == "--help" || args.firstOrNull() == "-h") {
        usage(0)
    } else if (args.contentEquals(arrayOf("machine-series"))) {
        // The source frontend supplies one self-contained IR per line and retires
        // a worker after a failed request or an inconclusive native rounding probe.
        val output = System.out.bufferedWriter(Charsets.UTF_8)
        System.`in`.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            val answer = try {
                machineResult("stdin") { readMachineIr(line.reader()) }
            } catch (error: IllegalArgumentException) {
                JsonObject().apply {
                    addProperty("status", "error")
                    addProperty("reason", error.message)
                }
            }
            if (roundingProbeFailed) answer.addProperty("restartWorker", true)
            output.write(answer.toString())
            output.newLine()
            output.flush()
        }
    } else if (args.firstOrNull() == "machine") {
        if (args.size != 2) usage()
        val input = File(args[1]).toPath()
        try {
            println(machineResult(input.toString()) { Files.newBufferedReader(input).use(::readMachineIr) })
        } catch (error: IllegalArgumentException) {
            System.err.println(error.message)
            exitProcess(1)
        }
    } else if (args.firstOrNull() == "check-equal-return") {
        if (args.size != 8) usage()
        val first = domain(args[4], args[5])
        val second = domain(args[6], args[7])
        val program = readProgram(args[1], File(args[2]))
        val outcome = EqualArgumentsAnalyzer.analyze(program, args[3], first, second)
        println(Gson().toJson(outcome.report() + ("solverTimeoutMs" to EqualArgumentsAnalyzer.SOLVER_TIMEOUT_MS)))
    } else {
        if (args.size != 2) usage()
        readProgram(args[0], File(args[1])).statements.forEach(::println)
    }
}

private fun machineResult(input: String, read: () -> JsonObject): JsonObject {
    val program = try {
        read()
    } catch (error: MachineIrDepthExceeded) {
        return JsonObject().apply {
            addProperty("status", "budget_exhausted")
            addProperty("reason", error.message)
        }
    } catch (error: IOException) {
        throw IllegalArgumentException("Could not read $input: ${error.message}", error)
    } catch (error: JsonParseException) {
        throw IllegalArgumentException("Invalid IR in $input: ${error.message}", error)
    }
    return try {
        ScalarMath.withSourceMath { CorpusMachine.analyze(program) }
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid machine program in $input: ${error.message}", error)
    }
}

private fun runSourcePipeline(args: Array<String>): Nothing {
    val jar = File(PegAstReader::class.java.protectionDomain.codeSource.location.toURI())
    val root = jar.parentFile.parentFile
    val script = root.resolve("python/source_pipeline.py")
    if (!script.isFile) {
        System.err.println("Missing source pipeline at $script. Build and run the :usvm-openscad:installDist distribution.")
        exitProcess(2)
    }
    val windows = File.separatorChar == '\\'
    val python = System.getenv("USVM_OPENSCAD_PYTHON") ?: if (windows) "python" else "python3"
    val launcher = root.resolve(if (windows) "bin/usvm-openscad.bat" else "bin/usvm-openscad")
    val process = ProcessBuilder(listOf(python, "-E", "-S", "-B", script.path) + args).inheritIO()
    process.environment()["USVM_OPENSCAD_MACHINE"] = launcher.path
    val exitCode = try {
        process.start().waitFor()
    } catch (error: IOException) {
        System.err.println("Could not start $python. Set USVM_OPENSCAD_PYTHON to a Python 3.11+ executable. ${error.message}")
        2
    }
    exitProcess(exitCode)
}

private fun usage(status: Int = 2): Nothing {
    val output = if (status == 0) System.out else System.err
    output.println("Usage: usvm-openscad analyze <program.scad> [options]")
    output.println("   or: usvm-openscad inspect <program.scad> [options]")
    output.println("   or: usvm-openscad <PEG revision> <AST JSON file>")
    output.println("   or: usvm-openscad machine <finite-domain IR JSON file>")
    output.println("   or: usvm-openscad check-equal-return <PEG revision> <AST JSON file> " +
        "<function> <first min> <first max> <second min> <second max>")
    exitProcess(status)
}

private fun domain(min: String, max: String): LongRange {
    val lower = min.toLongOrNull() ?: usage()
    val upper = max.toLongOrNull() ?: usage()
    if (lower > upper) usage()
    return lower..upper
}

private fun readProgram(revision: String, input: File): ScadProgram =
    try {
        PegAstReader.read(input.toPath(), revision)
    } catch (error: IOException) {
        System.err.println("Could not read PEG AST ${input.path}: ${error.message}")
        exitProcess(1)
    } catch (error: PegAstException) {
        System.err.println("${input.path}: ${error.message}")
        exitProcess(1)
    }

private fun EqualArgumentsResult.report(): Map<String, Any?> = when (this) {
    is EqualArgumentsResult.Candidate -> mapOf(
        "status" to "candidate", "arguments" to listOf(first, second), "result" to result, "position" to position,
    )
    EqualArgumentsResult.NoViolation -> mapOf("status" to "no_violation")
    is EqualArgumentsResult.Unsupported -> mapOf("status" to "unsupported", "reason" to reason, "position" to position)
    is EqualArgumentsResult.Unknown -> mapOf("status" to "unknown", "reason" to reason)
}
