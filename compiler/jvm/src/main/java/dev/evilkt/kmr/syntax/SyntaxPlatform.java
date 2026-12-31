package dev.evilkt.kmr.syntax;

import org.jetbrains.kotlin.com.intellij.platform.syntax.SyntaxElementType;
import org.jetbrains.kotlin.com.intellij.platform.syntax.element.SyntaxTokenTypes;
import org.jetbrains.kotlin.com.intellij.platform.syntax.lexer.TokenListUtil;
import org.jetbrains.kotlin.com.intellij.platform.syntax.parser.SyntaxTreeBuilderFactory;
import org.jetbrains.kotlin.kmp.lexer.KotlinLexer;
import org.jetbrains.kotlin.kmp.parser.KotlinParser;

// compiler-embeddable 2.5.0 relocates the syntax API but drops Kotlin metadata
// for these static calls. Bind their JVM signatures without a second parser.
final class SyntaxPlatform {
    static SyntaxElementType errorElement() {
        return SyntaxTokenTypes.getERROR_ELEMENT();
    }

    static SyntaxTreeBuilderFactory.Builder builder(CharSequence text, KotlinLexer lexer, KotlinParser parser) {
        return SyntaxTreeBuilderFactory.builder(text, TokenListUtil.performLexing(text, lexer, null, null),
                parser.getWhitespaces(), parser.getComments());
    }
}
