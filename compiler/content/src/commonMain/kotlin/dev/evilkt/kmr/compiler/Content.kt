package dev.evilkt.kmr.compiler

/** A platform's public callable may consume a single value, a collection, or a
 * deferred builder. T is the platform's type representation before K2 runs. */
enum class ContentKind { SINGLE, MANY, BUILDER }

data class ContentSlot<T>(
    val name: String,
    val kind: ContentKind,
    val element: T,
    val required: Boolean,
    val parameters: List<T> = emptyList(),
    val position: Int? = null
)

/** Selection and validation operate on resolved parameters, independent of
 * how a particular platform spells a content block or constructs its nodes. */
class ContentShape<T>(slots: List<ContentSlot<T>>, preferred: Set<String>) {
    val named = slots.associateBy { it.name }
    init {
        require(slots.isNotEmpty() && slots.size == named.size) { "Expected distinct content parameters" }
    }
    // A required builder may coexist with an optional prototype or placeholder.
    // Never hide another required parameter in the direct form.
    val direct = slots.singleOrNull { it.required && it.kind == ContentKind.BUILDER }
        ?.takeIf { slots.none { other -> other !== it && other.required } }
        ?: slots.singleOrNull { it.name in preferred && it.kind != ContentKind.BUILDER }
            ?.takeIf { slots.none { other -> other !== it && other.required } }
        ?: slots.singleOrNull()?.takeIf { it.kind == ContentKind.BUILDER }

    /** Return parameters in source order. Ordinary arguments may fill optional slots too. */
    fun <V> bind(supplied: Set<String>, blocks: List<Pair<String, V>>): List<Pair<ContentSlot<T>, V>> {
        val seen = supplied.toMutableSet()
        val result = blocks.map { (name, value) ->
            val slot = requireNotNull(named[name]) { "Unknown content slot '$name'" }
            require(seen.add(name)) { "Duplicate content slot '$name'" }
            slot to value
        }
        val missing = named.values.filter { it.required && it.name !in seen }
        require(missing.isEmpty()) { "Missing required content: " + missing.joinToString { it.name } }
        return result
    }
}
