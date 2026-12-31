@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.k2.FirExtensions
import dev.evilkt.kmr.k2.FirSnapshots
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.common.arguments.K2MetadataCompilerArguments
import org.jetbrains.kotlin.cli.common.fir.FirDiagnosticsCompilerResultsReporter
import org.jetbrains.kotlin.cli.common.messages.GroupingMessageCollector
import org.jetbrains.kotlin.cli.pipeline.ArgumentsPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.metadata.MetadataConfigurationPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.metadata.MetadataFrontendPipelinePhase
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.platform.CommonPlatforms
import org.jetbrains.kotlin.util.PerformanceManager
import java.io.File
import java.nio.file.Files

/** Resolve a common source set without a JVM platform leaf. The host can explicitly
 * bootstrap built-ins instead of supplying a precompiled standard library. */
class K2CommonFrontend(
    private val settings: K2LibrarySettings = K2LibrarySettings(),
    private val libraries: List<File> = emptyList(),
    private val collectionLiterals: Boolean = false,
    private val companionBlocks: Boolean = false
) : ExtensibleFrontend {
    override fun analyze(input: ModuleInput, headers: List<Source>, extensions: List<FrontendExtension>): FrontendResult {
        val directory = Files.createTempDirectory("kmr-common-").toFile()
        val disposable = Disposer.newDisposable()
        try {
            val sources = (input.sources + headers).associateBy { source ->
                val file = directory.resolve(source.path).canonicalFile
                require(source.path.endsWith(".kt") && file.toPath().startsWith(directory.canonicalFile.toPath())) {
                    "Invalid common source ${source.path}"
                }
                file.parentFile.mkdirs()
                file.writeText(source.text)
                file.path
            }
            require(sources.size == input.sources.size + headers.size) { "Duplicate common source" }
            val messages = Messages(sources)
            val collector = GroupingMessageCollector(messages, false, false)
            val args = K2MetadataCompilerArguments().apply {
                freeArgs = sources.keys.toList()
                moduleName = input.name
                destination = directory.resolve("out").path
                languageVersion = input.languageVersion
                apiVersion = input.apiVersion
                multiPlatform = true
                allowKotlinPackage = settings.standardLibrary
                stdlibCompilation = settings.standardLibrary
                if (libraries.isNotEmpty()) classpath = libraries.joinToString(File.pathSeparator) { it.absolutePath }
                companionBlocks = this@K2CommonFrontend.companionBlocks
                collectionLiterals = this@K2CommonFrontend.collectionLiterals
                optIn = settings.optIns.sorted().toTypedArray()
                renderInternalDiagnosticNames = true
            }
            val performance = object : PerformanceManager(CommonPlatforms.defaultCommonPlatform, "KMR common") {}
            val artifact = ArgumentsPipelineArtifact(args, Services.EMPTY, disposable, collector, performance)
            val config = MetadataConfigurationPipelinePhase.executePhase(artifact)
            FirExtensions(extensions).install(config.configuration)
            val result = MetadataFrontendPipelinePhase.executePhase(config)
            config.configuration.get(CLIConfigurationKeys.DIAGNOSTICS_COLLECTOR)?.let {
                FirDiagnosticsCompilerResultsReporter.reportToMessageCollector(it, collector, true)
            }
            collector.flush()
            if (messages.hasErrors()) return FrontendResult(emptyList(), messages.all)
            val files = checkNotNull(result) { "K2 stopped before common analysis" }.frontendOutput.outputs.flatMap { it.fir }
            return FirSnapshots.capture(input.name, files, messages.all) {
                sources.getValue(File(requireNotNull(it.sourceFile?.path)).canonicalPath).path
            }
        } finally {
            Disposer.dispose(disposable)
            directory.deleteRecursively()
        }
    }
}
