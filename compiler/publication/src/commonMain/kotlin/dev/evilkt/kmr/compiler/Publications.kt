package dev.evilkt.kmr.compiler

data class Versioned<out T>(val revision: Long, val value: T)
data class Publication<out D, out A>(
    val draft: Versioned<D>? = null,
    val declarations: Versioned<D>? = null,
    val artifact: Versioned<A>? = null
)

/**
 * One stream per module and environment. A checked draft may update navigation even if
 * a later backend step fails. A producer prepares files privately then commits one
 * validated candidate, for instance with an atomic directory rename in [publish].
 */
class Publications<D : Any, A : Any> {
    private var revision = 0L
    private var open = false
    private var state = Publication<D, A>()
    fun current() = withMonitor(this) { state }

    fun begin(): Long = withMonitor(this) {
        open = true
        ++revision
    }

    fun record(ticket: Long, draft: D, valid: Boolean): Boolean = withMonitor(this) {
        if (!open || ticket != revision || state.draft?.revision == ticket) return@withMonitor false
        val view = Versioned(ticket, draft)
        state = state.copy(draft = view, declarations = if (valid) view else state.declarations)
        if (!valid) open = false
        true
    }

    fun cancel(ticket: Long) = withMonitor(this) {
        if (ticket == revision) open = false
    }

    /** Validate and build outside the critical section. Only swap the completed artifact here. */
    fun publish(ticket: Long, artifact: A, install: (A) -> Unit = {}): Boolean = withMonitor(this) {
        if (!open || revision != ticket || state.declarations?.revision != ticket) return@withMonitor false
        open = false
        install(artifact)
        state = state.copy(artifact = Versioned(ticket, artifact))
        true
    }
}
