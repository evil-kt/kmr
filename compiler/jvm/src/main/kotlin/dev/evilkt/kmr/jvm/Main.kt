package dev.evilkt.kmr.jvm

import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.Frontend
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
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
