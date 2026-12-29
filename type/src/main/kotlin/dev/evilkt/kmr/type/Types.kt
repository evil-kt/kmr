package dev.evilkt.kmr.type

/** The producer supplies a module-local key that distinguishes overloads. */
data class SymbolId(val module: String, val key: String)

/** Open to external types. Opaque types are leaves during substitution. */
interface KType

/** A star argument preserves a projection without pretending it is the concrete type Any?. */
object StarProjection : KType {
    override fun toString() = "*"
}

/** Expose children in a stable order to support generic substitution and matching. */
interface AppliedType : KType {
    val arguments: List<KType>
    fun withArguments(arguments: List<KType>): AppliedType
}

data class ClassType(
    val classifier: SymbolId,
    override val arguments: List<KType> = emptyList()
) : AppliedType {
    override fun withArguments(arguments: List<KType>) = copy(arguments = arguments)
}

data class TypeParameter(val owner: SymbolId, val index: Int) : KType

data class NullableType(val element: KType) : AppliedType {
    override val arguments get() = listOf(element)
    override fun withArguments(arguments: List<KType>): NullableType {
        val value = arguments.single()
        return if (value is NullableType) value else NullableType(value)
    }
}

data class FunctionType(
    val parameters: List<KType>,
    val result: KType,
    val isSuspend: Boolean = false
) : AppliedType {
    override val arguments get() = parameters + result
    override fun withArguments(arguments: List<KType>) =
        copy(parameters = arguments.dropLast(1), result = arguments.last())
}

/** Simultaneous substitution. Parameters are identified by owner and position. */
data class TypeSubstitution(val entries: Map<TypeParameter, KType> = emptyMap()) {
    fun apply(type: KType): KType = when (type) {
        is TypeParameter -> entries[type] ?: type
        is AppliedType -> if (entries.isEmpty()) type else type.withArguments(type.arguments.map(::apply))
        else -> type
    }

    /** Applying this substitution followed by [next]. */
    fun then(next: TypeSubstitution): TypeSubstitution {
        if (entries.isEmpty()) return next
        if (next.entries.isEmpty()) return this
        return TypeSubstitution(next.entries + entries.mapValues { next.apply(it.value) })
    }
}
