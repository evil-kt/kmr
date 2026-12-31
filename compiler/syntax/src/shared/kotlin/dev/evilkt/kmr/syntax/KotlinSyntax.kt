package dev.evilkt.kmr.syntax

import org.jetbrains.kotlin.kmp.lexer.KotlinLexer
import org.jetbrains.kotlin.kmp.parser.KotlinParser
import org.jetbrains.kotlin.kmp.tree.LightSyntaxTree
import org.jetbrains.kotlin.kmp.tree.buildLanguageSpecificLightTree

data class ParseError(val start: Int, val end: Int, val message: String)

class ParsedKotlin(val tree: LightSyntaxTree, val errors: List<ParseError>)

/** Eager parsing, with the same settings as Kotlin 2.5.0 MultiplatformParsing2Fir. */
fun parseKotlin(text: CharSequence): ParsedKotlin {
    val parser = KotlinParser(isScript = false, isLazy = false)
    val builder = SyntaxPlatform.builder(text, KotlinLexer(), parser)
        .withStartOffset(0)
        .withWhitespaceOrCommentBindingPolicy(parser.whitespaceOrCommentBindingPolicy)
        .build()
    parser.parse(builder)
    val tree = buildLanguageSpecificLightTree(builder, text, { it }, isComment = { false })

    // Keep messages before dropping the builder. Start/end markers can refer
    // to the same error. The 2.5.0 KMP FIR bridge drops these (KT-89414).
    val errorType = SyntaxPlatform.errorElement()
    val errors = linkedSetOf<ParseError>()
    for (marker in builder.productions) {
        if (marker.getNodeType() == errorType) {
            errors += ParseError(marker.getStartOffset(), marker.getEndOffset(), marker.getErrorMessage().orEmpty())
        }
    }
    return ParsedKotlin(tree, errors.toList())
}
