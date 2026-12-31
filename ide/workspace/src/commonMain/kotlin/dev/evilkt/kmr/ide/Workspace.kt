package dev.evilkt.kmr.ide

import dev.evilkt.kmr.compiler.*

/** Canonical roots and the full target variant identify a workspace, not the editor tab. */
data class EnvironmentId(val root: String, val module: String, val target: String, val variant: String) {
    init { require(listOf(root, module, target, variant).none(String::isBlank)) }
}
class AnalysisTicket internal constructor(val id: EnvironmentId, val revision: Long, val documents: Set<String>)

/**
 * Multiple independent roots may remain active. Environments sharing a document are
 * mutually exclusive. Switching invalidates outstanding work even when switching back.
 */
class Workspace<T : Any> {
    private var serial = 0L
    private val current = mutableMapOf<EnvironmentId, AnalysisTicket>()
    private val active = mutableMapOf<String, EnvironmentId>()
    private class Stream<T : Any> {
        val history = Publications<T, T>()
        var revision = 0L
    }
    private val streams = mutableMapOf<EnvironmentId, Stream<T>>()

    // Called under the workspace monitor. Another environment can own a reassigned file.
    private fun detach(id: EnvironmentId) {
        current.remove(id)?.documents?.forEach { if (active[it] == id) active.remove(it) }
    }

    fun begin(id: EnvironmentId, documents: Set<String>): AnalysisTicket = withMonitor(this) {
        require(documents.isNotEmpty())
        documents.mapNotNull { active[it] }.distinct().filter { it != id }.forEach(::remove)
        detach(id)
        val stream = streams.getOrPut(id) { Stream() }
        stream.revision = stream.history.begin()
        val ticket = AnalysisTicket(id, ++serial, documents.toSet())
        current[id] = ticket
        ticket.documents.forEach { active[it] = id }
        ticket
    }

    fun remove(id: EnvironmentId): Unit = withMonitor(this) {
        detach(id)
        streams.remove(id)?.let { it.history.cancel(it.revision) }
    }

    fun accepts(ticket: AnalysisTicket) = withMonitor(this) { current[ticket.id] == ticket }

    fun cancel(ticket: AnalysisTicket) = withMonitor(this) {
        if (accepts(ticket)) remove(ticket.id)
    }

    fun publish(ticket: AnalysisTicket, view: T, valid: Boolean = true): Boolean = withMonitor(this) {
        if (!accepts(ticket)) return@withMonitor false
        val stream = streams.getValue(ticket.id)
        if (!stream.history.record(stream.revision, view, valid)) return@withMonitor false
        !valid || stream.history.publish(stream.revision, view)
    }

    fun history(id: EnvironmentId) = withMonitor(this) { streams[id]?.history?.current() }

    operator fun get(file: String): T? = withMonitor(this) {
        val stream = streams[active[file]] ?: return@withMonitor null
        stream.history.current().draft?.takeIf { it.revision == stream.revision }?.value
    }

    fun environments() = withMonitor(this) { current.keys.toSet() }
}
