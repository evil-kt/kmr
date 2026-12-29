package dev.evilkt.kmr.jvm

import org.jetbrains.kotlin.psi.*

/** Only peel the suffix that the frontend actually bound to modifiers.
 * Calls, qualifiers, variables and control-flow expressions remain intact. */
fun <M : Any> splitModifiers(expression: KtExpression, modifier: (KtCallExpression) -> M?): Pair<KtExpression, List<M>> {
    var current = expression
    val chain = mutableListOf<M>()
    while (true) {
        if (current is KtParenthesizedExpression) {
            current = current.expression ?: break
            continue
        }
        if (current !is KtDotQualifiedExpression) break
        val call = current.selectorExpression as? KtCallExpression ?: break
        val op = modifier(call) ?: break
        chain += op
        current = current.receiverExpression
    }
    return current to chain.asReversed()
}

/** Associate positional, named and trailing arguments with the selected Kotlin declaration. */
fun KtCallExpression.suppliedArguments(function: KtNamedFunction): Map<String, KtExpression> {
    val parameters = function.valueParameters
    return valueArguments.mapIndexed { index, argument ->
        val position = if (argument is KtLambdaArgument) parameters.lastIndex else index
        val key = argument.getArgumentName()?.asName?.asString() ?: parameters[position].name!!
        key to requireNotNull(argument.getArgumentExpression())
    }.toMap()
}
