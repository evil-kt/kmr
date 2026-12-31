@file:OptIn(org.jetbrains.kotlin.CoreEnvironmentDeprecation::class,
    org.jetbrains.kotlin.config.CompilerConfiguration.Internals::class,
    org.jetbrains.kotlin.config.MessageCollectorAccess::class)

package dev.evilkt.kmr.k2

import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.setupIdeaStandaloneExecution
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.moduleName
import org.jetbrains.kotlin.diagnostics.impl.DiagnosticsCollectorImpl
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtPsiFactory

/** A lightweight parser bootstrap and a lazily allocated PSI project. Use
 * one per compiler host, never share FIR sessions. Close when the host exits. */
class ParserEnvironment(private val files: EnvironmentConfigFiles) : AutoCloseable {
    private val owner = Disposer.newDisposable("KMR parser")
    private var closed = false
    private fun configuration() = CompilerConfiguration.create(DiagnosticsCollectorImpl(), MessageCollector.NONE)
        .apply { moduleName = "bootstrap" }
    private val application by lazy {
        setupIdeaStandaloneExecution()
        KotlinCoreEnvironment.getOrCreateApplicationEnvironmentForProduction(owner, configuration())
    }
    private val environment by lazy {
        KotlinCoreEnvironment.createForProduction(owner, configuration(), files)
    }
    @Synchronized fun prepareParser() { check(!closed); application }
    @Synchronized fun prepareProject() { check(!closed); environment }
    @Synchronized fun psiFactory(): KtPsiFactory {
        check(!closed)
        return KtPsiFactory(environment.project, false)
    }
    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            Disposer.dispose(owner)
        }
    }
}
