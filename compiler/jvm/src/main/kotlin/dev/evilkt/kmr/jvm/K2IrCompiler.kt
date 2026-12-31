@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.Diagnostic
import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source
import dev.evilkt.kmr.k2.NativeCompiler
import dev.evilkt.kmr.k2.NativeSession
import org.jetbrains.kotlin.KtInMemoryTextSourceFile
import org.jetbrains.kotlin.KtSourceFile
import org.jetbrains.kotlin.cli.common.*
import org.jetbrains.kotlin.cli.common.fir.FirDiagnosticsCompilerResultsReporter
import org.jetbrains.kotlin.cli.common.messages.GroupingMessageCollector
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.*
import org.jetbrains.kotlin.cli.pipeline.ArgumentsPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.jvm.*
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.config.moduleName
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.kotlin.fir.pipeline.*
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManager

enum class K2IrParser { LIGHT_TREE, MULTIPLATFORM }

/**
 * In-memory Kotlin files to official, unlowered IR. Both parsers use the same K2
 * sessions and FIR2IR implementation. Only the parser is portable today.
 */
class K2IrCompiler(
    private val parser: K2IrParser = K2IrParser.LIGHT_TREE,
    private val settings: K2LibrarySettings = K2LibrarySettings()
) : NativeCompiler<IrModuleFragment> {
    /** Consume IR synchronously while its compiler session is alive. No snapshot or codegen. */
    fun compile(input: ModuleInput, consume: (IrModuleFragment) -> Unit): List<Diagnostic> =
        compile(input, emptyList(), null, consume)

    /** Optional adapter for hosts already using KMR's NativeFrontend. */
    override fun compile(input: ModuleInput, headers: List<Source>, session: NativeSession<IrModuleFragment>) {
        compile(input, headers, session, session::deliver)
    }

    private fun compile(
        input: ModuleInput,
        headers: List<Source>,
        native: NativeSession<IrModuleFragment>?,
        consume: (IrModuleFragment) -> Unit
    ): List<Diagnostic> {
        val sources = input.sources + headers
        require(input.sources.isNotEmpty() && sources.all { it.path.endsWith(".kt") }) { "Expected .kt sources" }
        val byPath = sources.associateBy { it.path }
        require(byPath.size == sources.size) { "Duplicate Kotlin source path" }
        require(byPath.keys.containsAll(settings.commonSources)) { "Unknown common source" }
        val files = sources.map { KtInMemoryTextSourceFile(it.path.substringAfterLast('/'), it.path, it.text) }
        val messages = Messages(byPath)
        val collector = GroupingMessageCollector(messages, false, false)
        val disposable = Disposer.newDisposable()
        try {
            val args = jvmArguments(input, settings).apply {
                allowNoSourceFiles = true // Supply KtSourceFiles directly instead of CLI source roots.
                verifyIr = "error"
            }
            val performance = object : PerformanceManager(JvmPlatforms.defaultJvmPlatform, "KMR IR") {}
            val config = JvmConfigurationPipelinePhase.executePhase(
                ArgumentsPipelineArtifact(args, Services.EMPTY, disposable, collector, performance)
            ).configuration
            val diagnostics = config.diagnosticsCollector
            fun hasErrors() = diagnostics.hasErrors || collector.hasErrors() || messages.hasErrors()
            fun finish(): List<Diagnostic> {
                FirDiagnosticsCompilerResultsReporter.reportToMessageCollector(diagnostics, collector, true)
                collector.flush()
                if (native != null) messages.all.forEach(native::report)
                return messages.all
            }
            if (hasErrors()) return finish()
            for (registrar in native?.registrars().orEmpty()) {
                with(requireNotNull(config.extensionsStorage)) {
                    FirExtensionRegistrarAdapter.registerExtension(registrar)
                }
            }
            val phase = JvmFrontendPipelinePhase
            val project = phase.createProjectEnvironment(config, disposable, EnvironmentConfigFiles.JVM_CONFIG_FILES)
            val (classpath, context) = prepareIncrementalCompilationContextAndLibrariesClasspath(config, project)
            val name = requireNotNull(config.moduleName)
            val sessions = phase.prepareJvmSessions<KtSourceFile>(
                files, Name.special("<$name>"), config, project, classpath,
                phase.createLibraryListForJvm(name, config, args.friendPaths.toList()),
                { it.path in settings.commonSources }, { false }, { _, _ -> true }, context
            )
            val outputs = sessions.map { (session, sourcesInSession) ->
                val raw = when (parser) {
                    K2IrParser.LIGHT_TREE -> session.buildFirViaLightTree(sourcesInSession, diagnostics, false, null)
                    K2IrParser.MULTIPLATFORM -> sourcesInSession.mapNotNull { session.buildKmpFir(it, diagnostics) }
                }
                if (hasErrors()) return finish()
                resolveAndCheckFir(session, raw, diagnostics)
            }
            outputs.runPlatformCheckers(diagnostics)
            if (hasErrors()) return finish()
            native?.capture(outputs.flatMap { it.fir }) { it.sourceFile?.path }
            val frontend = JvmFrontendPipelineArtifact(AllModulesFrontendOutput(outputs), config, project, files)
            val result = JvmFir2IrPipelinePhase.executePhase(frontend)
            val reports = finish()
            if (!hasErrors()) {
                consume(checkNotNull(result) { "K2 stopped before IR delivery" }.result.irModuleFragment)
            }
            return reports
        } finally {
            Disposer.dispose(disposable)
        }
    }
}
