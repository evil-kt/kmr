@file:OptIn(org.jetbrains.kotlin.config.CompilerConfiguration.Internals::class,
    org.jetbrains.kotlin.config.MessageCollectorAccess::class)

package dev.evilkt.kmr.k2

import dev.evilkt.kmr.compiler.*
import org.jetbrains.kotlin.KtSourceFile
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.cli.common.SessionWithSources
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.moduleName
import org.jetbrains.kotlin.diagnostics.impl.BaseDiagnosticsCollector
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.backend.*
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.pipeline.*
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.util.KotlinMangler

/** Valid only inside the current NativeSession. */
class K2Ir internal constructor(
    val irModule: IrModuleFragment,
    val irBuiltIns: IrBuiltIns,
    val userFiles: List<IrFile>,
    val inputs: K2Inputs,
)

/** One target instance per attempt. A target owns policy, never phase sequencing. */
interface KlibTarget<I : Any> {
    val reporter: BaseDiagnosticsCollector
    val builtIns: KotlinBuiltIns
    val mangler: KotlinMangler.IrMangler
    val checks: PlatformChecks get() = PlatformChecks.BEFORE_IR
    val libraries: List<Source> get() = emptyList()
    val projections: ProjectionProvider? get() = null
    val irExtensions: List<IrGenerationExtension> get() = emptyList()
    fun compilerPath(source: Source): String = source.path
    fun createSessions(
        configuration: CompilerConfiguration, files: List<KtSourceFile>,
        registrars: List<FirExtensionRegistrar>
    ): List<SessionWithSources<KtSourceFile>>
    fun beforeIr(users: List<FirFile>) {}
    fun hasErrors(): Boolean = reporter.hasErrors
    fun reportDiagnostics(inputs: K2Inputs, report: (Diagnostic) -> Unit)
    /** Return null after reporting an error. Hand the validated payload to the consumer exactly once. */
    fun prepare(ir: K2Ir, report: (Diagnostic) -> Unit): I?
}

/** KLIB-style conversion on official Kotlin/JVM compiler libraries.
 * Worker and command-line clients use the same FIR, checks and error gate. */
class KlibCompiler<I : Any>(
    private val factory: (ModuleInput, List<Source>) -> KlibTarget<I>
) : NativeCompiler<I> {
    override fun compile(input: ModuleInput, headers: List<Source>, session: NativeSession<I>) {
        val target = factory(input, headers)
        val sources = K2Inputs(input, headers, target.libraries, target::compilerPath)
        val reporter = target.reporter
        val config = CompilerConfiguration.create(reporter, MessageCollector.NONE)
        config.moduleName = input.name
        val sessions = target.createSessions(config, sources.files, session.registrars())
        val result = OfficialK2.run(
            sessions, target.checks,
            resolve = { buildResolveAndCheckFirViaLightTree(it.session, it.files, reporter, null) },
            checkPlatform = { outputs ->
                for (o in outputs) o.session.runCheckers(o.scopeSession, o.fir.filter(sources::isUser),
                    reporter, MppCheckerKind.Platform)
            },
            failed = target::hasErrors,
            resolved = { files ->
                session.capture(files, sources::logicalPath)
                target.projections?.let { session.project(it, input, headers) }
                target.beforeIr(files.filter(sources::isUser))
            },
            convert = { output ->
                output.convertToIrAndActualize(
                    Fir2IrExtensions.Default, Fir2IrConfiguration.forKlibCompilation(config, reporter),
                    target.irExtensions, target.mangler, Fir2IrVisibilityConverter.Default, target.builtIns,
                    ::IrTypeSystemContextImpl, null, { emptyList() }
                )
            },
        )
        target.reportDiagnostics(sources, session::report)
        if (result == null || session.hasErrors) return
        val module = result.irModuleFragment
        val ir = K2Ir(module, result.irBuiltIns, sources.userFiles(module), sources)
        val payload = target.prepare(ir, session::report)
        if (!session.hasErrors) session.deliver(checkNotNull(payload) { "Missing native IR without a diagnostic" })
    }
}
