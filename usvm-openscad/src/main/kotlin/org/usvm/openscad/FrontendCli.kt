package org.usvm.openscad

import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.size != 2) {
        System.err.println("Usage: usvm-openscad <PEG parser revision> <AST JSON file>")
        exitProcess(2)
    }
    val input = File(args[1])
    val program = try {
        PegAstReader.read(input.toPath(), args[0])
    } catch (error: IOException) {
        System.err.println("Could not read PEG AST ${input.path}: ${error.message}")
        exitProcess(1)
    } catch (error: PegAstException) {
        System.err.println("${input.path}: ${error.message}")
        exitProcess(1)
    }
    program.statements.forEach(::println)
}
