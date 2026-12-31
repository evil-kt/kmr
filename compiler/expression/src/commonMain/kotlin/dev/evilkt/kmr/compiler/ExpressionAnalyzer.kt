package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.Argument
import dev.evilkt.kmr.type.Binding
import dev.evilkt.kmr.type.KType
import dev.evilkt.kmr.type.Lookup
import dev.evilkt.kmr.type.NameQuery
import dev.evilkt.kmr.type.Resolution
import dev.evilkt.kmr.type.ResolutionContext
import dev.evilkt.kmr.type.TypeSystem
import dev.evilkt.kmr.type.resolve

/** The adapter keeps its own syntax tree. The analyzer asks for one node at a time. */
fun interface ExpressionSource<N : Any> {
    fun describe(node: N): Expression<N>
}

sealed interface Expression<out N : Any> {
    data class Value(val argument: Argument) : Expression<Nothing>

    /** Omit arguments for a property read, pass an empty list for a zero-argument call. */
    data class Access<N : Any>(
        val name: String,
        val receiver: N? = null,
        val arguments: List<N>? = null,
        val context: ResolutionContext = ResolutionContext()
    ) : Expression<N>
}

sealed interface Analysis<out N : Any> {
    data class Typed(val value: Argument, val binding: Binding? = null) : Analysis<Nothing>
    data class Problem<N : Any>(val node: N, val resolution: Resolution) : Analysis<N>
}

/** Evaluates types only. A failed inner call keeps its original source node. */
class ExpressionAnalyzer<N : Any>(
    private val types: TypeSystem,
    private val source: ExpressionSource<N>
) {
    fun analyze(node: N, expectedType: KType? = null): Analysis<N> {
        val expression = source.describe(node)
        if (expression is Expression.Value) return Analysis.Typed(expression.argument)
        expression as Expression.Access

        val receiver = expression.receiver?.let {
            when (val result = analyze(it)) {
                is Analysis.Typed -> result.value.type
                is Analysis.Problem -> return result
            }
        }
        val arguments = expression.arguments?.map {
            when (val result = analyze(it)) {
                is Analysis.Typed -> result.value
                is Analysis.Problem -> return result
            }
        }
        val lookup = Lookup(NameQuery(expression.name), receiver, expression.context)
        return when (val result = types.resolve(lookup, arguments, expectedType)) {
            is Resolution.Selected -> Analysis.Typed(Argument(result.type), result.binding)
            else -> Analysis.Problem(node, result)
        }
    }
}
