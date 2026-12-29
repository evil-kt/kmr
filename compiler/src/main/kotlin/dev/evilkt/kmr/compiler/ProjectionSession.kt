package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.*

/**
 * A declaration in a native scope. Keep the original contract for the
 * provider (e.g. overloads or a deferred read). No artificial source span.
 */
data class ProjectedMember<T : Any>(
    val name: String, val contract: T, val read: KType,
    val write: KType? = null, val discriminator: String = ""
)

/** Index the declarations of one instantiated view. A receiver identity is
 * part of linkage, even if two views expose identical contracts. */
class ProjectionScope<T : Any>(owner: LinkName, members: List<ProjectedMember<T>>) : Scope {
    val receiver = ClassType(owner.symbol())
    private val contracts = linkedMapOf<SymbolId, T>()
    private val all = members.map { member ->
        val id = owner.copy(owners = listOf(receiver.classifier.key),
            kind = "member", name = member.name, discriminator = member.discriminator).symbol()
        require(contracts.put(id, member.contract) == null) { "Conflicting member in $owner: ${member.name}" }
        Binding(PropertyDeclaration(id, member.name, member.read, member.write), dispatchReceiver = receiver)
    }
    private val index = all.groupBy { it.name }
    val names: Set<String> get() = index.keys
    override fun lookup(query: NameQuery): List<Binding> = when {
        !query.prefix -> index[query.name].orEmpty()
        query.name.isEmpty() -> all
        else -> all.filter { query.matches(it.name) }
    }

    /** A provider must disambiguate overloads. Never pick an arbitrary one. */
    fun single(name: String): T? = index[name]?.singleOrNull()?.let { contracts.getValue(it.declaration.id) }
}

/** One target and one immutable input revision per session. The host supplies
 * detached inputs, distinguishes a rule miss from an error, and performs I/O
 * outside the cache lock. Failed transport and cancellation must be retryable. */
class ProjectionSession<Q : Any, R : Any>(
    val target: String, val variant: String, private val capacity: Int = 512
) {
    private data class Key<Q>(val binding: BindingId, val input: Q)
    private val results = LinkedHashMap<Key<Q>,R>(128,0.75f,true)

    init {
        require(target.isNotBlank() && variant.isNotBlank() && capacity > 0)
    }

    fun resolve(
        binding: BindingId,
        input: Q,
        local: () -> R,
        fallback: (R) -> R? = { null },
        reusable: (R) -> Boolean = { true }
    ): R {
        require(binding.source.target == target && binding.source.variant == variant) { "Foreign binding $binding" }
        val key = Key(binding, input)
        synchronized(results) { results[key] }?.let { return it }
        val initial = local()
        val answer = fallback(initial) ?: initial
        if (reusable(answer)) synchronized(results) {
            results[key] = answer
            if (results.size > capacity) results.remove(results.keys.first())
        }
        return answer
    }
}
