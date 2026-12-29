package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.Source
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.fir.declarations.FirFile

/**
 * One live compiler client. Keep just one module graph, never a chain of FIR sessions.
 * A speculative edit borrows its clean declarations in a fresh K2 resolver.
 * Any change in context rebuilds the graph. Only successful analyses can anchor it.
 */
class K2LiveSession(private val writer: Executor? = null) : AutoCloseable {
    private var pending: CompletableFuture<Void>? = null

    internal fun persist(action: () -> Unit) {
        if (writer == null) action()
        else pending = CompletableFuture.runAsync(action, writer)
    }

    /** Call before publishing a transaction when an asynchronous snapshot executor is configured. */
    fun flush() {
        val task = pending ?: return
        pending = null
        try {
            task.join()
        } catch (failure: Exception) {
            last = null
            replace(null)
            throw failure
        }
    }

    internal class Anchor(
        val files: Map<String, FirFile>,
        val sources: Map<String, Source>,
        val disposable: Disposable,
        val directory: File
    ) {
        // Source-identical callers may now have different inferred signatures.
        // Always rebuild those callers against the current declarations.
        val rebound = mutableSetOf<String>()
    }

    internal var anchor: Anchor? = null
    internal var last: K2Incremental? = null

    internal fun replace(next: Anchor?) {
        anchor?.let {
            Disposer.dispose(it.disposable)
            it.directory.deleteRecursively()
        }
        anchor = next
    }

    override fun close() {
        try {
            flush()
        } finally {
            replace(null)
            last = null
        }
    }
}

/** A speculative lookup cannot justify reusing the old signatures. Retry with K2 over all sources. */
internal class RebuildFir(val include: Set<String> = emptySet()) : RuntimeException(null, null, false, false)
