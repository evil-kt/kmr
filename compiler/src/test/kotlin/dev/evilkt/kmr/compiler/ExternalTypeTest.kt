package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** All record semantics live in this consumer, outside the type module. */
class ExternalTypeTest {
    private fun id(key: String) = SymbolId("catalog", key)
    private data class Record(val fields: List<PropertyDeclaration>) : KType
    private val text = ClassType(id("String"))
    private val title = PropertyDeclaration(id("Book.title"), "title", text)
    private val book = Record(listOf(title))
    private val t = TypeParameter(id("identity"), 0)
    private val identity = FunctionDeclaration(id("identity"), "identity", t, listOf(t), 1)
    private val field = FunctionDeclaration(id("field"), "field", TypeParameter(id("field"), 0), listOf(book, text), 1)
    private val file = KFile("Use.kt", listOf(identity, field))

    private val records = ScopeProvider { request ->
        val type = (request as? ScopeRequest.Member)?.type
        if (type is Record) listOf(Scope.of(type.fields.map { Binding(it) })) else emptyList()
    }

    private val fieldInference = InferenceRule { ctx ->
        if (ctx.binding.declaration.id != field.id) return@InferenceRule InferenceResult.NotApplicable
        val key = ctx.arguments[1].stringLiteral ?: return@InferenceRule InferenceResult.Deferred("Need literal key")
        val record = ctx.arguments.first().type
        val member = ctx.system.memberScope(record).lookup(key).singleOrNull()
        member?.resultType?.let { InferenceResult.Resolved(it) }
            ?: InferenceResult.Invalid("Unknown field $key")
    }

    private val types = TypeSystem(scopeProviders = listOf(records), inferenceRules = listOf(fieldInference))
    private val context = ResolutionContext(file)
    private val expressions = mapOf(
        "book" to Expression.Value(Argument(book)),
        "key" to Expression.Value(Argument(text, "title")),
        "unknown" to Expression.Value(Argument(text, "author")),
        "dynamic" to Expression.Value(Argument(text)),
        "copy" to Expression.Access("identity", arguments = listOf("book"), context = context),
        "property" to Expression.Access("title", receiver = "copy"),
        "missing" to Expression.Access("author", receiver = "copy"),
        "outer" to Expression.Access("identity", arguments = listOf("missing"), context = context)
    )

    private fun analyze(node: String) = ExpressionAnalyzer<String>(types) { expressions.getValue(it) }.analyze(node)

    @Test fun genericIdentityKeepsExternalMembersAndTheirOrigin() {
        val copy = assertIs<Analysis.Typed>(analyze("copy"))
        assertSame(book, copy.value.type)
        val result = assertIs<Analysis.Typed>(analyze("property"))
        assertSame(title, result.binding?.declaration)
        assertEquals(text, result.value.type)
    }

    @Test fun invalidInnerAccessReportsTheInnerNode() {
        val problem = assertIs<Analysis.Problem<String>>(analyze("outer"))
        assertEquals("missing", problem.node)
        assertIs<Resolution.NotFound>(problem.resolution)
    }

    @Test fun externalRuleRefinesLiteralReturnAndSeparatesInvalidFromIncomplete() {
        fun read(key: String) = ExpressionAnalyzer<String>(types) { node ->
            if (node == "read") Expression.Access("field", arguments = listOf("copy", key), context = context)
            else expressions.getValue(node)
        }.analyze("read")

        assertEquals(text, assertIs<Analysis.Typed>(read("key")).value.type)
        val error = assertIs<Analysis.Problem<String>>(read("unknown"))
        assertEquals(listOf("Unknown field author"), assertIs<Resolution.Invalid>(error.resolution).reasons)
        val incomplete = assertIs<Analysis.Problem<String>>(read("dynamic"))
        assertIs<Resolution.Deferred>(incomplete.resolution)
        val badArgument = assertIs<Analysis.Problem<String>>(read("book"))
        assertIs<Resolution.Invalid>(badArgument.resolution)
    }
}
