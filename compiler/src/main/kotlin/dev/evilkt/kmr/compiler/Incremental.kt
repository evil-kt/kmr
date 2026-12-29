package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.SymbolId

/**
 * Detached values, compared by equality. A platform may use a digest, its structural IR, or an interned value. A
 * declaration's signature includes defaults, constants and inferred public types. Locations can change without
 * affecting the contract seen by other declarations.
 */
data class SymbolState<out T : Any>(
    val source: String,
    val signature: T,
    val implementation: T? = null,
    val location: T? = null,
    val owner: SymbolId? = null
)

/** A searched scope includes empty candidate sets and losing overloads. */
data class LookupName(val scope: String, val name: String)
data class NameLookup(val from: SymbolId, val key: LookupName, val site: DependencySite)

data class ModuleState<out T : Any>(
    val module: String,
    val environment: String,
    val sources: Map<String, String>,
    val symbols: Map<SymbolId, SymbolState<T>>,
    val dependencies: Set<SymbolDependency>,
    val lookups: Set<NameLookup> = emptySet(),
    val candidates: Map<LookupName, Set<SymbolId>> = emptyMap()
) {
    init {
        require(module.isNotBlank() && environment.isNotBlank())
        for ((id, state) in symbols) {
            require(id.module == module && state.source in sources) { "Invalid source for $id" }
            require(state.owner == null || state.owner in symbols) { "Missing owner of $id" }
        }
        require(lookups.all { it.from in symbols })
        require(candidates.values.all { ids -> ids.all { it.module != module || it in symbols } })
        for ((from, to) in dependencies) {
            require(from in symbols && (to.module != module || to in symbols)) { "Unbound dependency $from -> $to" }
        }
    }
}

data class SourceChanges(val added: Set<String>, val modified: Set<String>, val removed: Set<String>) {
    val changed
        get() = added + modified + removed

    companion object {
        fun compare(before: Map<String, String>, after: Map<String, String>) =
            SourceChanges(
                after.keys - before.keys,
                after.keys.filterTo(linkedSetOf()) { it in before && before[it] != after[it] },
                before.keys - after.keys)
    }
}

enum class ChangeReason {
    INITIAL,
    ENVIRONMENT,
    ADDED,
    SIGNATURE,
    IMPLEMENTATION,
    LOCATION,
    BINDING,
    LOOKUP,
    OWNER,
    DEPENDENCY,
    INLINE
}

data class CompilationPlan(
    val sources: SourceChanges,
    val invalidated: Map<SymbolId, Set<ChangeReason>>,
    val removed: Set<SymbolId>,
    val changedSignatures: Set<SymbolId>,
    val recompile: Set<String>,
    val reusable: Set<SymbolId>
)

/** Dependency propagation operates on symbols. Files are a projection for backends that work in file-sized units. */
object IncrementalPlanner {
    fun <T : Any> plan(
        previous: ModuleState<T>?,
        current: ModuleState<T>,
        externalSignatures: Set<SymbolId> = emptySet(),
        externalImplementations: Set<SymbolId> = emptySet()
    ): CompilationPlan {
        val sources = SourceChanges.compare(previous?.sources.orEmpty(), current.sources)
        val now = current.symbols
        val old = previous?.symbols.orEmpty()
        val removed = old.keys - now.keys
        val dirty = linkedMapOf<SymbolId, MutableSet<ChangeReason>>()
        val changed = linkedSetOf<SymbolId>()
        if (previous == null || previous.environment != current.environment || previous.module != current.module) {
            val why = if (previous == null) ChangeReason.INITIAL else ChangeReason.ENVIRONMENT
            return CompilationPlan(
                sources,
                now.mapValues { setOf(why) },
                removed,
                old.keys + now.keys,
                current.sources.keys.toSet(),
                emptySet())
        }

        // Both graphs matter. A removed declaration and a redirected lookup still have incoming edges in the old one.
        val allEdges = previous.dependencies + current.dependencies
        val users = allEdges.groupBy { it.to }
        val children = now.entries.filter { it.value.owner != null }.groupBy({ it.value.owner!! }, { it.key })
        val before = previous.dependencies.groupBy { it.from }
        val after = current.dependencies.groupBy { it.from }
        val bodyQueue = ArrayDeque<SymbolId>()
        val signatureQueue = ArrayDeque<SymbolId>()
        fun invalidate(id: SymbolId, reason: ChangeReason) {
            if (id !in now) return
            val reasons = dirty.getOrPut(id) { linkedSetOf() }
            if (reasons.isEmpty()) bodyQueue.addLast(id)
            reasons += reason
        }
        fun signature(id: SymbolId, reason: ChangeReason) {
            invalidate(id, reason)
            if (changed.add(id)) signatureQueue.addLast(id)
        }
        for (id in removed) signature(id, ChangeReason.SIGNATURE)
        for (id in externalSignatures) signature(id, ChangeReason.DEPENDENCY)
        bodyQueue.addAll(externalImplementations)
        for ((id, state) in now) {
            val prior = old[id]
            if (prior == null) {
                signature(id, ChangeReason.ADDED)
                continue
            }
            if (state.owner != prior.owner || state.signature != prior.signature) signature(id, ChangeReason.SIGNATURE)
            if (state.implementation != prior.implementation) invalidate(id, ChangeReason.IMPLEMENTATION)
            if (state.source != prior.source || state.location != prior.location) invalidate(id, ChangeReason.LOCATION)
            val a = before[id].orEmpty().toSet()
            val b = after[id].orEmpty().toSet()
            if (a != b) {
                val signatureChanged = (a - b + (b - a)).any { it.site == DependencySite.SIGNATURE }
                if (signatureChanged) signature(id, ChangeReason.BINDING) else invalidate(id, ChangeReason.BINDING)
            }
        }
        // Include lost/negative lookups. A new candidate can displace a previously
        // selected overload without changing the old callee or any of its users.
        val searched = (previous.lookups + current.lookups).groupBy { it.key }
        val namesBySymbol = mutableMapOf<SymbolId, MutableSet<LookupName>>()
        fun changedLookup(key: LookupName) {
            for (lookup in searched[key].orEmpty()) {
                if (lookup.from !in now) continue
                if (lookup.site == DependencySite.SIGNATURE) signature(lookup.from, ChangeReason.LOOKUP)
                else invalidate(lookup.from, ChangeReason.LOOKUP)
            }
        }
        for (key in searched.keys) {
            val a = previous.candidates[key].orEmpty()
            val b = current.candidates[key].orEmpty()
            if (a != b) changedLookup(key)
            for (id in a + b) namesBySymbol.getOrPut(id) { linkedSetOf() } += key
        }
        while (signatureQueue.isNotEmpty()) {
            val target = signatureQueue.removeFirst()
            namesBySymbol[target]?.forEach(::changedLookup)
            for (child in children[target].orEmpty()) signature(child, ChangeReason.OWNER)
            for (edge in users[target].orEmpty()) {
                if (edge.site == DependencySite.SIGNATURE) signature(edge.from, ChangeReason.DEPENDENCY)
                else invalidate(edge.from, ChangeReason.DEPENDENCY)
            }
        }
        while (bodyQueue.isNotEmpty()) {
            for (edge in users[bodyQueue.removeFirst()].orEmpty()) {
                if (edge.site == DependencySite.INLINE) invalidate(edge.from, ChangeReason.INLINE)
            }
        }
        val files = (sources.added + sources.modified).toMutableSet()
        dirty.keys.mapTo(files) { now.getValue(it).source }
        for (id in removed) old.getValue(id).source.takeIf { it in current.sources }?.let { files += it }
        return CompilationPlan(sources, dirty, removed, changed, files, now.keys - dirty.keys)
    }
}
