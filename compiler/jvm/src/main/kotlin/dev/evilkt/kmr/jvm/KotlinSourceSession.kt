package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.Source
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.*

/** Immutable parse trees live for at most one foreground compiler session. */
@OptIn(
    org.jetbrains.kotlin.CoreEnvironmentDeprecation::class,
    CompilerConfiguration.Internals::class,
    ExperimentalCompilerApi::class)
class KotlinSourceSession : AutoCloseable {
    private val disposable = Disposer.newDisposable()
    private val configuration =
        CompilerConfiguration().apply { extensionsStorage = CompilerPluginRegistrar.ExtensionStorage() }
    private val env =
        KotlinCoreEnvironment.createForProduction(disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES)
    val factory = KtPsiFactory(env.project, false)
    private var previous = emptyMap<Source, KtFile>()

    fun files(sources: List<Source>): Map<String, KtFile> {
        previous = sources.associateWith { previous[it] ?: factory.createFile(it.path, it.text) }
        return previous.mapKeys { it.key.path }
    }

    override fun close() = Disposer.dispose(disposable)
}
