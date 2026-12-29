@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.k2.FirSnapshots
import dev.evilkt.kmr.k2.FirExtensions
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.fir.FirDiagnosticsCompilerResultsReporter
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.pipeline.ArgumentsPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmConfigurationPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManager
import java.io.File
import java.nio.file.Files

/** JVM reference frontend. Only the application can supply extension factories. */
class K2Frontend(private val incremental: K2Incremental? = null) : ExtensibleFrontend {
    override fun analyze(
        input: ModuleInput, headers: List<Source>, extensions: List<FrontendExtension>
    ): FrontendResult {
        val profile = FirExtensions(extensions)
        incremental?.start(input, headers, profile.fingerprint)
        var retained = incremental?.retain(input.sources + headers).orEmpty()
        while (retained.isNotEmpty()) {
            try {
                return resolve(input, headers, retained, profile)
            } catch (retry: RebuildFir) {
                // A changed signature can expose another inferred signature in a caller.
                // Retain strictly fewer files on each retry, or fall back to the full module.
                val next = retained - retry.include
                retained = if (next.size < retained.size) next else emptyMap()
                incremental!!.start(input, headers, profile.fingerprint)
            }
        }
        return resolve(input, headers, retained, profile)
    }

    private fun resolve(
        input: ModuleInput, headers: List<Source>, retained: Map<String, FirFile>, profile: FirExtensions
    ): FrontendResult {
        val temp = Files.createTempDirectory("kmr-fir-").toFile()
        val disposable = Disposer.newDisposable()
        var keep = false
        try {
            val sources = (input.sources + headers).associateBy { source ->
                require(source.path.endsWith(".kt")) { "Expected a Kotlin input: ${source.path}" }
                val cached = retained[source.path]
                if (cached != null) return@associateBy File(cached.sourceFile!!.path!!).canonicalPath
                val file = temp.resolve(source.path).canonicalFile
                require(file.toPath().startsWith(temp.canonicalFile.toPath())) { "Invalid source path: ${source.path}" }
                file.parentFile.mkdirs()
                file.writeText(source.text)
                file.absolutePath
            }
            require(sources.size == input.sources.size + headers.size) { "Conflicting source names" }
            val diagnostics = Messages(sources)
            val collector = GroupingMessageCollector(diagnostics, false, false)
            val args = K2JVMCompilerArguments().apply {
                freeArgs = sources.filterValues { it.path !in retained }.keys.toList()
                moduleName = input.name
                noStdlib = true
                noReflect = true
                classpath = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).path
                destination = temp.resolve("out").path
                jvmTarget = "21"
                languageVersion = input.languageVersion
                apiVersion = input.apiVersion
                renderInternalDiagnosticNames = true
            }
            val performance = object : PerformanceManager(JvmPlatforms.defaultJvmPlatform, "KMR") {}
            val arguments = ArgumentsPipelineArtifact(args, Services.EMPTY, disposable, collector, performance)
            val config = JvmConfigurationPipelinePhase.executePhase(arguments)
            if (incremental != null) config.configuration.put(
                org.jetbrains.kotlin.config.CommonConfigurationKeys.LOOKUP_TRACKER, incremental.tracker(sources))
            profile.install(config.configuration)
            val files = if (incremental == null) {
                JvmFrontendPipelinePhase.executePhase(config)?.frontendOutput?.outputs?.flatMap { it.fir }
            } else {
                try {
                    resolveIncrementally(config, sources, incremental, retained)
                } catch (e: Exception) {
                    if (retained.isEmpty() || e is RebuildFir || e is java.util.concurrent.CancellationException) throw e
                    // A K2 processor may require a declaration to belong to this source session.
                    throw RebuildFir()
                }
            }
            config.configuration.get(CLIConfigurationKeys.DIAGNOSTICS_COLLECTOR)?.let {
                FirDiagnosticsCompilerResultsReporter.reportToMessageCollector(it, collector, true)
            }
            collector.flush()
            if (files == null) {
                check(diagnostics.hasErrors()) { "K2 stopped before analysis" }
                return FrontendResult(emptyList(), diagnostics.all)
            }
            if (incremental != null && diagnostics.hasErrors()) {
                if (retained.isNotEmpty()) throw RebuildFir()
                return FrontendResult(emptyList(), diagnostics.all)
            }
            val result = FirSnapshots.capture(input.name, files, diagnostics.all, incremental?.reused.orEmpty()) {
                sources.getValue(File(requireNotNull(it.sourceFile?.path)).canonicalPath).path
            }
            if (retained.isNotEmpty()) incremental!!.checkEdges(result)
            val committed = incremental?.finish(result, input, headers) ?: result
            val live = incremental?.live
            if (live != null && retained.isNotEmpty() && incremental.reason == "top-level-signature") {
                val anchor = requireNotNull(live.anchor)
                if (anchor.sources == sources.values.associateBy { it.path }) anchor.rebound.clear()
                else anchor.rebound += anchor.files.keys - incremental.reused
            }
            if (live != null && retained.isEmpty() && committed.successful) {
                val indexed = files.associateBy { sources.getValue(File(it.sourceFile!!.path!!).canonicalPath).path }
                live.replace(K2LiveSession.Anchor(indexed, sources.values.associateBy { it.path }, disposable, temp))
                keep = true
            }
            return committed
        } finally {
            if (!keep) {
                Disposer.dispose(disposable)
                temp.deleteRecursively()
            }
        }
    }
}

private class Messages(private val sources: Map<String, Source>) : MessageCollector {
    val all = mutableListOf<Diagnostic>()
    override fun clear() = all.clear()
    override fun hasErrors() = all.any { it.error }
    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        if (!severity.isError && !severity.isWarning) return
        val source = location?.path?.let { sources[it] }
        val range = if (source != null && location.line > 0) {
            var start = 0
            repeat(location.line - 1) { start = source.text.indexOf('\n', start) + 1 }
            val offset = (start + location.column - 1).coerceIn(0, source.text.length)
            Span(source.path, offset, minOf(offset + 1, source.text.length))
        } else null
        all += Diagnostic(message, severity.isError, range)
    }
}
