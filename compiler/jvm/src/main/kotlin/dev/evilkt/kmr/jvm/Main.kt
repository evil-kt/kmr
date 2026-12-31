package dev.evilkt.kmr.jvm

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.Frontend
import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source
import org.jetbrains.kotlin.ir.util.dump
import java.io.File
import kotlin.system.exitProcess

private fun dumpIr(args: List<String>) {
    val kmp = args.firstOrNull() == "--kmp-parser"
    val paths = if (kmp) args.drop(1) else args
    require(paths.isNotEmpty() && paths.all { it.endsWith(".kt") }) {
        "Usage: kmr --dump-ir [--kmp-parser] file.kt [more.kt ...]"
    }
    val input = ModuleInput("kmr", "jvm", paths.map { Source(it, File(it).readText()) })
    val compiler = K2IrCompiler(if (kmp) K2IrParser.MULTIPLATFORM else K2IrParser.LIGHT_TREE)
    val diagnostics = compiler.compile(input) { print(it.dump()) }
    for (diagnostic in diagnostics) {
        val where = diagnostic.span?.let { "${it.path}:${it.start}: " }.orEmpty()
        System.err.println(where + diagnostic.message)
    }
    if (diagnostics.any { it.error }) exitProcess(1)
}

fun main(args: Array<String>) {
    try {
        if (args.firstOrNull() == "--dump-ir") return dumpIr(args.drop(1))
        val platforms = installedPlatforms()
        if (args.contentEquals(arrayOf("--platforms"))) {
            println(platforms.ids.sorted().joinToString("\n"))
            return
        }
        val workspace = args.firstOrNull() == "--workspace"
        val overlay = workspace || args.firstOrNull() == "--overlay"
        require(args.size == if (overlay) 2 else 1) { "Usage: kmr [--overlay|--workspace] path/to/kmr.json | --platforms" }
        val edits = if (overlay) {
            JsonParser.parseReader(System.`in`.bufferedReader()).asJsonObject.entrySet().associate {
                it.key to it.value.asString
            }
        } else emptyMap()
        val input = loadModule(File(args.last()), edits)
        val model = Frontend(platforms, K2Frontend()).analyze(input)
        val gson = Gson()
        val report = gson.toJsonTree(model.report()).asJsonObject
        if (workspace) report.add("headers", gson.toJsonTree(model.headers.associate { it.path to it.text }))
        println(gson.toJson(report))
        if (!model.result.successful) exitProcess(1)
    } catch (failure: Exception) {
        System.err.println("kmr: ${failure.message ?: failure.javaClass.name}")
        exitProcess(2)
    }
}
