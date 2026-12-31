package dev.evilkt.kmr.intellij

import com.google.gson.Gson
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

data class Span(val path: String, val start: Int, val end: Int)
data class Problem(val message: String, val error: Boolean, val span: Span?)
data class Reference(val use: Span, val target: Span)
data class Signature(val name: String, val type: String?, val origin: Span?, val members: List<String>)
data class Report(
    val target: String,
    val declarations: List<Signature>,
    val diagnostics: List<Problem>,
    val references: List<Reference>,
    val external: dev.evilkt.kmr.compiler.ExternalSnapshot? = null,
    val headers: Map<String, String>? = null
)

/** Resolve a direct access or a no-argument receiver call, using FIR's exact reference ranges. */
fun Report.membersAt(path: String, before: String, dot: Int): List<String> {
    if (dot !in before.indices || before[dot] != '.') return emptyList()
    val end = before.take(dot).trimEnd().removeSuffix("()").trimEnd().length
    val ref = references.singleOrNull { it.use.path == path && it.use.end == end } ?: return emptyList()
    return declarations.singleOrNull { it.origin == ref.target }?.members.orEmpty()
}

/** Called off the UI thread, without IDE read/write locks. */
object Worker {
    fun analyze(config: File, sources: Map<String, String>, engine: String = "standard",
                canceled: () -> Boolean = { false }): Report {
        val plugin = requireNotNull(PluginManagerCore.getPlugin(PluginId.getId("dev.evilkt.kmr")))
        val lib = plugin.pluginPath.resolve("frontend")
        fun home(name: String) = File(requireNotNull(System.getenv(name)) { "Set $name in the IDE environment" })
        val java = if (engine == "kgo") File(home("KGO_JAVA_HOME"), "bin/java")
            else File(System.getProperty("java.home"), "bin/java")
        var legacyGo = false
        val jars = when (engine) {
            "standard" -> listOf(lib.toFile())
            "kdart" -> listOf(home("KDART_HOME").resolve("build/install/kdart/lib"))
            "kgo" -> {
                val root = home("KGO_HOME")
                val version = System.getenv("KGO_USE_ENGINE") ?: "2.5.0"
                require(version in setOf("2.5.0", "2.4.21"))
                val lib = root.resolve("build/frontend/engines/$version/jvm/lib")
                legacyGo = !lib.resolve("kmr-k2.jar").isFile
                if (legacyGo) listOf(lib, root.resolve("build/kcore/$version"), root.resolve("build/kcore/$version/worker"))
                else listOf(lib, root.resolve("build/kmr/$version/worker"))
            }
            else -> error("Unknown KMR engine")
        }
        val cp = jars.joinToString(File.pathSeparator) {
            require(it.isAbsolute && it.isDirectory) { "Install the $engine worker in $it" }
            it.resolve("*").path
        }
        // External workers keep their own entry points and exchange JSON with KMR.
        val main = when (engine) {
            "kgo" -> listOf(if (legacyGo) "kgo.kcore.WorkspaceKt" else "kgo.kmr.WorkspaceKt")
            "kdart" -> listOf("dev.evilkt.kcore.jvm.MainKt", "--workspace")
            else -> listOf("dev.evilkt.kmr.jvm.MainKt", "--workspace")
        }
        val process = ProcessBuilder(listOf(java.path, "-Xmx2400m", "-Dfile.encoding=UTF-8", "-cp", cp)
            + main + config.absolutePath).start()
        try {
            val gson = Gson()
            val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
            val errors = CompletableFuture.supplyAsync { process.errorStream.bufferedReader().use { it.readText() } }
            process.outputStream.bufferedWriter().use { gson.toJson(sources, it) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (engine == "kgo") 420 else 120)
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) {
                if (canceled()) throw com.intellij.openapi.progress.ProcessCanceledException()
                check(System.nanoTime() < deadline) { "KMR frontend timed out" }
            }
            val text = output.get(5, TimeUnit.SECONDS).trim()
            check(process.exitValue() in 0..1 && text.isNotEmpty()) { errors.get(5, TimeUnit.SECONDS).takeLast(1800) }
            return gson.fromJson(text, Report::class.java)
        } finally {
            if (process.isAlive) {
                // Stop the worker's planner, Go binder and compiler children as well.
                val children = process.descendants().use { it.toList() }
                process.destroyForcibly()
                children.asReversed().forEach { if (it.isAlive) it.destroyForcibly() }
            }
        }
    }
}
