package dev.evilkt.kmr.compiler

/**
 * One function in one revision. Slot and point numbers are local to the
 * producer's graph. Only detached facts cross the language boundary.
 */
sealed interface FlowValue<out T> {
    data class Source<T>(val origin: T) : FlowValue<T>
    data class Read(val slot: Int, val point: Int) : FlowValue<Nothing>
    data class Choice<T>(val alternatives: List<FlowValue<T>>) : FlowValue<T>
    data object Unknown : FlowValue<Nothing>
}

data class FlowStore<T>(val slot: Int, val value: FlowValue<T>)
data class FlowPoint<T>(val predecessors: List<Int>, val store: FlowStore<T>? = null)
data class ValueOrigins<T>(val candidates: Set<T>, val complete: Boolean) {
    val unique: T? get() = if (complete) candidates.singleOrNull() else null
}

/** Follow a use back to its reaching writes. The language provider selects
 * live control-flow edges and proves which expressions forward a value.
 * Each write kills earlier writes on its path. Copies read at the point of
 * the copy rather than at the later use. Back edges need no depth cutoff.
 */
class OriginFlow<T : Any>(private val points: List<FlowPoint<T>>) {
    init {
        require(points.all { point -> point.predecessors.all { it in points.indices } })
    }

    private val writes = mutableMapOf<FlowValue.Read, List<FlowValue<T>>>()

    private fun reaching(read: FlowValue.Read): List<FlowValue<T>> = writes.getOrPut(read) {
        val values = mutableListOf<FlowValue<T>>()
        val seen = mutableSetOf<Int>()
        val work = ArrayDeque<Int>()
        val before = points.getOrNull(read.point)?.predecessors.orEmpty()
        if (before.isEmpty()) values.add(FlowValue.Unknown)
        work.addAll(before)
        while (work.isNotEmpty()) {
            val index = work.removeLast()
            if (!seen.add(index)) continue
            val point = points[index]
            val store = point.store
            when {
                store != null && store.slot == read.slot -> values.add(store.value)
                point.predecessors.isEmpty() -> values.add(FlowValue.Unknown)
                else -> work.addAll(point.predecessors)
            }
        }
        values
    }

    fun origins(value: FlowValue<T>): ValueOrigins<T> {
        val candidates = linkedSetOf<T>()
        val reads = mutableSetOf<FlowValue.Read>()
        val work = ArrayDeque<FlowValue<T>>()
        work.add(value)
        var complete = true
        while (work.isNotEmpty()) {
            when (val current = work.removeLast()) {
                is FlowValue.Source -> candidates += current.origin
                is FlowValue.Choice -> {
                    if (current.alternatives.isEmpty()) complete = false
                    work.addAll(current.alternatives)
                }
                is FlowValue.Read -> if (reads.add(current)) {
                    val incoming = reaching(current)
                    if (incoming.isEmpty()) complete = false
                    work.addAll(incoming)
                }
                FlowValue.Unknown -> complete = false
            }
        }
        return ValueOrigins(candidates, complete && candidates.isNotEmpty())
    }
}
