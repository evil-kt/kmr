package dev.evilkt.kmr.ide

import dev.evilkt.kmr.type.Argument
import dev.evilkt.kmr.type.Binding
import dev.evilkt.kmr.type.KType
import dev.evilkt.kmr.type.Lookup
import dev.evilkt.kmr.type.NameQuery
import dev.evilkt.kmr.type.Resolution
import dev.evilkt.kmr.type.ResolutionContext
import dev.evilkt.kmr.type.SymbolId
import dev.evilkt.kmr.type.TypeSystem
import dev.evilkt.kmr.type.resolve

data class Completion(val binding: Binding, val priority: Int)

/** The host maps a declaration identity to a position in its own document snapshot. */
fun interface SourceLocator<P> {
    fun locate(symbol: SymbolId): P?
}

class EditorQueries(private val types: TypeSystem) {
    /** Keep overloads and lower-priority groups while arguments are incomplete. */
    fun complete(
        prefix: String,
        receiver: KType? = null,
        context: ResolutionContext = ResolutionContext()
    ): List<Completion> {
        val lookup = Lookup(NameQuery(prefix, prefix = true), receiver, context)
        return types.candidates(lookup)
            .flatMapIndexed { index, group -> group.map { Completion(it, index) } }
            .distinctBy { it.binding }
            .toList()
    }

    /** Never choose the first location when resolution is ambiguous or incomplete. */
    fun <P> definition(
        lookup: Lookup,
        arguments: List<Argument>? = null,
        source: SourceLocator<P>
    ): P? {
        val selected = types.resolve(lookup, arguments) as? Resolution.Selected ?: return null
        return source.locate(selected.binding.declaration.id)
    }
}
