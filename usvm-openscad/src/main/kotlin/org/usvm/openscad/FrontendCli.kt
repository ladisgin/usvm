package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.firstOrNull() in setOf("inspect", "analyze")) {
        runSourcePipeline(args)
    } else if (args.firstOrNull() == "--help" || args.firstOrNull() == "-h") {
        usage(0)
    } else if (args.firstOrNull() == "machine") {
        if (args.size != 2) usage()
        val input = File(args[1]).toPath()
        val program = try {
            Files.newBufferedReader(input).use {
                GsonBuilder().setStrictness(Strictness.STRICT).create().fromJson(it, JsonObject::class.java)
            } ?: throw JsonParseException("Expected an IR program")
        } catch (error: IOException) {
            System.err.println("Could not read $input: ${error.message}")
            exitProcess(1)
        } catch (error: JsonParseException) {
            System.err.println("Invalid IR in $input: ${error.message}")
            exitProcess(1)
        }
        val result = try {
            CorpusMachine.analyze(program)
        } catch (error: IllegalArgumentException) {
            System.err.println("Invalid machine program in $input: ${error.message}")
            exitProcess(1)
        }
        println(result)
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
