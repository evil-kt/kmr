@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.Source
import dev.evilkt.kmr.k2.FirExtensions
import java.io.File
import org.jetbrains.kotlin.cli.common.*
import org.jetbrains.kotlin.cli.jvm.compiler.*
import org.jetbrains.kotlin.cli.pipeline.ConfigurationPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase
import org.jetbrains.kotlin.config.*
import org.jetbrains.kotlin.fir.FirSourceModuleData
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.session.FirJvmSessionFactory
import org.jetbrains.kotlin.fir.session.KmpModuleKind
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.pipeline.*
import org.jetbrains.kotlin.fir.resolve.ScopeSession
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.resolve.providers.impl.FirProviderImpl
import org.jetbrains.kotlin.fir.resolve.transformers.*
import org.jetbrains.kotlin.name.Name

/** Single-module JVM frontend. K2 owns parsing, all declaration phases, inference and both diagnostic passes. */
internal fun resolveIncrementally(
    artifact: ConfigurationPipelineArtifact,
    files: Map<String, Source>,
    cache: K2Incremental,
    retained: Map<String, FirFile>
): List<FirFile> {
    val (config, disposable) = artifact
    val phase = JvmFrontendPipelinePhase
    val project = phase.createProjectEnvironment(config, disposable, EnvironmentConfigFiles.JVM_CONFIG_FILES)
    val grouped = collectSources(config, project)
    val moduleName = requireNotNull(config.moduleName)
    val (classpath, context) = prepareIncrementalCompilationContextAndLibrariesClasspath(config, project)
    val unit = if (retained.isNotEmpty()) {
        // Reuse the immutable binary dependencies but isolate the mutable
        // source symbol provider, scope caches and diagnostics of this edit.
        val original = retained.values.first().moduleData
        val friends = original.friendDependencies.toMutableList()
        val source = FirSourceModuleData(original.name, original.dependencies, original.dependsOnDependencies,
            friends, original.platform, original.isCommon)
        val env = FirJvmSessionFactory.Context(
            config, project, classpath, project.javaInterop(config, false, config.perfManager))
        val session = FirJvmSessionFactory.createSourceSession(
            source, { null }, FirExtensions.registrars(config), config, env, KmpModuleKind.SingleModule) {}
        // The CLI constructs its dependency symbol providers from the friends list.
        // Including the old source module during construction would import stale
        // overloads. Grant internal visibility only after the providers are fixed.
        friends += original
        SessionWithSources(session, grouped.allFiles)
    } else phase
            .prepareJvmSessions(
                grouped.allFiles,
                Name.special("<$moduleName>"),
                config,
                project,
                classpath,
                phase.createLibraryListForJvm(moduleName, config, emptyList()),
                grouped.isCommonSourceForLt,
                { false },
                grouped.fileBelongsToModuleForLt,
                context)
            .single()
    val session = unit.session
    val diagnostics = config.diagnosticsCollector
    val provider = session.firProvider as FirProviderImpl
    // Only new KtSourceFiles enter the LightTree builder and the inference pipeline.
    // The retained trees are symbol providers, never processor or checker inputs.
    fun source(file: FirFile) = files.getValue(File(file.sourceFile!!.path!!).canonicalPath)
    val fir = if (retained.isEmpty()) session.buildFirViaLightTree(unit.files, diagnostics, false, null)
    else {
        val changed = unit.files.associateBy { files.getValue(File(it.path!!).canonicalPath).path }
        // The CLI orders source files independently of manifest order. Keep provider
        // insertion, overload lookup and the exported snapshots in precisely that order.
        requireNotNull(cache.live?.anchor).files.keys.map { key ->
            retained[key]?.also(provider::recordFile)
                ?: session.buildFirViaLightTree(listOf(changed.getValue(key)), diagnostics, false, null).single()
        }
    }
    val fresh = if (retained.isEmpty()) fir else fir.filter { source(it).path !in retained }
    cache.parsed = fresh.map { source(it).path }
    cache.reusedFir = retained.size
    val scopes = ScopeSession()
    var selected = fresh
    for (processor in createAllCompilerResolveProcessors(session, scopes)) {
        if (processor.phase == FirResolvePhase.BODY_RESOLVE) {
            // Contracts, default values, annotations, constants and inferred return types
            // have already been resolved for the entire module at this point.
            val byFile = fir.associateWith(::source)
            cache.select(byFile, retained.keys)
            if (retained.isNotEmpty()) {
                when (cache.reason) {
                    "top-level-signature" -> {
                        val callers = retained.keys - cache.reused
                        if (callers.isNotEmpty()) throw RebuildFir(callers)
                    }
                    "function-bodies", "unchanged" -> require(cache.reused.containsAll(retained.keys))
                    else -> throw RebuildFir()
                }
            }
            selected = fresh.filter { byFile.getValue(it).path !in cache.reused }
        }
        processor.beforePhase()
        try {
            when (processor) {
                is FirTransformerBasedResolveProcessor -> selected.forEach(processor::processFile)
                is FirGlobalResolveProcessor -> processor.process(fresh)
            }
        } finally {
            processor.afterPhase()
        }
    }
    session.runCheckers(scopes, selected, diagnostics, MppCheckerKind.Common)
    session.runCheckers(scopes, selected, diagnostics, MppCheckerKind.Platform)
    return fir
}
