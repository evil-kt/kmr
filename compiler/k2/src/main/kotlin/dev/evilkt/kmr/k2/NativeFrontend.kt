package dev.evilkt.kmr.k2

import dev.evilkt.kmr.compiler.*
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

/**
 * A compiler application supplies this operation and owns its native session.
 * Capture resolved files before FIR2IR. Only deliver IR after target checks.
 * Neither the driver nor its consumer may retain native compiler objects.
 */
fun interface NativeCompiler<I : Any> {
    fun compile(input: ModuleInput, headers: List<Source>, session: NativeSession<I>)
}

/** The callback is synchronous. The public result remains a detached snapshot. */
class NativeFrontend<I : Any>(
    private val compiler: NativeCompiler<I>,
    private val consume: ((I, FrontendResult) -> Unit)? = null
) : ExtensibleFrontend {
    override fun analyze(
        input: ModuleInput, headers: List<Source>, extensions: List<FrontendExtension>
    ): FrontendResult {
        val session = NativeSession(input.name, FirExtensions(extensions), consume)
        try {
            compiler.compile(input, headers, session)
            return session.finish()
        } finally {
            session.close()
        }
    }
}

/** Thread-confined handoff for one request. Failed analysis may still supply useful references. */
class NativeSession<I : Any> internal constructor(
    private val module: String,
    private val extensions: FirExtensions,
    private val consumer: ((I, FrontendResult) -> Unit)?
) {
    private val owner = Thread.currentThread()
    private var open = true
    private var requested = false
    private var delivered = false
    private var snapshot: FrontendResult? = null
    private val diagnostics = mutableListOf<Diagnostic>()

    private fun checkOpen() {
        check(open && Thread.currentThread() === owner) { "Native session is closed or on a different thread" }
        check(!delivered) { "IR was already delivered" }
    }

    /** Call when preparing source sessions, including sessions built on retained declarations. */
    fun registrars(): List<FirExtensionRegistrar> {
        checkOpen()
        check(snapshot == null && !requested) { "Registrars must be requested once before FIR capture" }
        requested = true
        return extensions.createRegistrars()
    }

    fun capture(files: List<FirFile>, path: (FirFile) -> String?) {
        checkOpen()
        check(snapshot == null) { "FIR was already captured" }
        check(requested || extensions.isEmpty) { "Native host did not request FIR plugins" }
        snapshot = FirSnapshots.capture(module, files, path = path)
    }

    /** Attach target facts before handing the same detached snapshot to the IR consumer. */
    fun project(provider: ProjectionProvider, input: ModuleInput, headers: List<Source>) {
        checkOpen()
        val result = requireNotNull(snapshot) { "Capture FIR before projection" }
        check(result.external == ExternalSnapshot.EMPTY && input.name == module)
        snapshot = result.copy(external = provider.project(input, headers, result))
    }

    /** Target checks can veto delivery after FIR and after conversion. */
    val hasErrors: Boolean get() {
        checkOpen()
        return diagnostics.any { it.error }
    }

    fun report(diagnostic: Diagnostic) {
        checkOpen()
        diagnostics += diagnostic
    }

    /** Use the host's IR now. The framework keeps no reference to it. */
    fun deliver(ir: I) {
        checkOpen()
        val result = requireNotNull(snapshot) { "Capture FIR before delivering IR" }
            .copy(diagnostics = diagnostics.toList())
        check(result.successful) { "Cannot deliver IR after an error" }
        delivered = true
        consumer?.invoke(ir, result)
    }

    internal fun finish(): FrontendResult {
        val result = (snapshot ?: FrontendResult(emptyList())).copy(diagnostics = diagnostics.toList())
        if (result.successful) {
            check(snapshot != null) { "Successful analysis must capture FIR" }
            check(consumer == null || delivered) { "Native host did not deliver IR" }
        }
        return result
    }

    internal fun close() {
        open = false
        snapshot = null
        diagnostics.clear()
    }
}
