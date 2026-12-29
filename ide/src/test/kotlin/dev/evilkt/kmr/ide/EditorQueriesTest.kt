package dev.evilkt.kmr.ide

import dev.evilkt.kmr.compiler.Analysis
import dev.evilkt.kmr.compiler.Expression
import dev.evilkt.kmr.compiler.ExpressionAnalyzer
import dev.evilkt.kmr.type.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EditorQueriesTest {
    private fun id(key: String) = SymbolId("sample", key)
    private val text = ClassType(id("String"))
    private val book = ClassType(id("Book"))
    private val name = PropertyDeclaration(id("Book.name"), "name", text)
    private val first = FunctionDeclaration(id("label"), "label", text, extensionReceiver = book)
    private val file = KFile("Book.kt", listOf(
        ClassDeclaration(book.classifier, "Book", declarations = listOf(name)),
        first
    ))
    private val types = TypeSystem(listOf(file))
    private val editor = EditorQueries(types)

    @Test fun compilerCompletionAndNavigationAgree() {
        val analyzer = ExpressionAnalyzer<String>(types) { node ->
            if (node == "book") Expression.Value(Argument(book))
            else Expression.Access("name", receiver = "book")
        }
        val result = assertIs<Analysis.Typed>(analyzer.analyze("book.name"))
        val completion = editor.complete("na", book).single()
        assertEquals(result.binding, completion.binding)
        assertEquals(result.value.type, completion.binding.resultType)
        val locations = mapOf(name.id to "Book.kt:3")
        assertEquals("Book.kt:3", editor.definition(Lookup(NameQuery("name"), book)) { locations[it] })
    }

    @Test fun extensionVisibilityAndAliasesFollowTheCurrentFile() {
        assertTrue(editor.complete("lab", book).isEmpty())
        val context = ResolutionContext(KFile("Use.kt", imports = listOf(Binding(first, "caption"))))
        val item = editor.complete("cap", book, context).single()
        assertEquals("caption", item.binding.name)
        val lookup = Lookup(NameQuery("caption"), book, context)
        assertEquals(first.id, editor.definition(lookup, emptyList()) { it })
        assertTrue(editor.complete("lab", book, context).isEmpty())
    }

    @Test fun ambiguousReferencesDoNotNavigateToAnArbitraryDeclaration() {
        val duplicate = first.copy(id = id("secondLabel"))
        val scope = Scope.of(listOf(Binding(first), Binding(duplicate)))
        val context = ResolutionContext(locals = listOf(scope))
        val lookup = Lookup(NameQuery("label"), book, context)
        assertEquals(2, editor.complete("lab", book, context).size)
        assertNull(editor.definition(lookup, emptyList()) { it })
    }
}
