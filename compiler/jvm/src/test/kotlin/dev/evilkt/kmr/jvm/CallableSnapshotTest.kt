package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import kotlin.test.*

class CallableSnapshotTest {
    @Test
    fun safeSelectorKeepsResolvedLibraryCallAndNullableOuterType() {
        val code = "fun show(xs: List<String>?) = xs?.joinToString()"
        val result = K2Frontend().analyze(ModuleInput("sample", "jvm", listOf(Source("Safe.kt", code))), emptyList())
        assertTrue(result.successful, result.diagnostics.toString())
        val call = result.calls.single { it.callable == "kotlin.collections.joinToString" }
        assertEquals("joinToString", code.substring(call.use.start, call.use.end))
        assertEquals("kotlin.String", assertIs<ClassType>(call.typeArguments.single()).classifier.key)
        assertIs<ClassType>(call.result)
        val outer = Span("Safe.kt", code.indexOf("xs?."), code.length)
        assertEquals(NullableType(call.result), result.expressionTypes[outer])
        assertTrue(result.libraryAccesses.any { it.callable == call.callable })
    }

    @Test
    fun privateSuspendingCallsAndLambdaResultsSurviveProjection() {
        val text =
            """
            class Rows(private val positions: Map<String, Int>) {
                private suspend fun find(key: String) = positions[key]
                suspend fun first(key: String) = find(key)
                fun handler() = ::find
                fun resolver(): (String) -> Int? = { value ->
                    val key = value.trim()
                    positions[key]
                }
            }
        """
                .trimIndent()
        val source = Source("Rows.kt", text)
        val input = ModuleInput("sample", "jvm", listOf(source))
        val result = K2Frontend().analyze(input, emptyList())
        assertTrue(result.successful, result.diagnostics.toString())
        fun fragment(span: Span) = text.substring(span.start, span.end)
        val find = result.functions.single { fragment(it.origin).startsWith("private suspend fun find") }
        val lambda = result.functions.single { it.lambda }
        val call = result.calls.single { fragment(it.use) == "find" }
        assertTrue(find.suspending)
        assertTrue(call.suspending)
        assertFalse(lambda.suspending)
        assertEquals(find.origin, call.target)
        assertTrue(result.references.any { it.target == find.origin && it.use.start == text.indexOf("::find") + 2 })
        assertTrue(result.references.any { fragment(it.target).startsWith("private val positions") })
        assertEquals(find.parameters, lambda.parameters)
        assertEquals(find.result, call.result)
        assertEquals(find.result, lambda.result)
        assertEquals("kotlin.Int", (assertIs<NullableType>(lambda.result).element as ClassType).classifier.key)
        assertFalse(result.files.single().exports.any { it.declaration.name == "find" })
    }

    @Test
    fun privateMethodAndEnclosingClassOwnDifferentTypeParameters() {
        val code = """
            class Cell<T>(val value: T) {
                private fun <R> transform(change: (T) -> R) = change(value)
                fun read() = transform { it }
            }
        """.trimIndent()
        val result = K2Frontend().analyze(ModuleInput("sample", "jvm", listOf(Source("Cell.kt", code))), emptyList())
        assertTrue(result.successful, result.diagnostics.toString())
        val fn = result.functions.single { code.substring(it.origin.start, it.origin.end).startsWith("private fun") }
        val callback = assertIs<ClassType>(fn.parameters.single())
        val outer = assertIs<TypeParameter>(callback.arguments[0])
        val inner = assertIs<TypeParameter>(callback.arguments[1])
        assertEquals("Cell", outer.owner.key)
        assertEquals(inner, fn.result)
        assertEquals(fn.origin, result.origins[inner.owner])
        assertNotEquals(outer.owner, inner.owner)
        assertEquals(outer, result.calls.single { it.callable == "Cell.transform" }.typeArguments.single())
        val cell = assertIs<ClassDeclaration>(result.files.single().declarations.single())
        assertTrue(cell.declarations.none { it.name == "transform" })
    }

    @Test
    fun substitutedReceiverKeepsActualTypeAndDeclaringSymbol() {
        val api = Source("List.kt", "interface Items<T> { fun at(i: Int): T }")
        val text = "fun read(items: Items<String>) = items.at(2)"
        val result = K2Frontend().analyze(ModuleInput("sample", "jvm", listOf(Source("Use.kt", text))), listOf(api))
        assertTrue(result.successful, result.diagnostics.toString())
        val call = result.calls.single { it.use.path == "Use.kt" && it.callable?.endsWith(".at") == true }
        assertEquals("List.kt", call.target?.path)
        assertEquals("at", text.substring(call.use.start, call.use.end))
        val owner = assertIs<ClassType>(call.receiver)
        assertEquals("kotlin.String", (owner.arguments.single() as ClassType).classifier.key)
        assertEquals(owner.arguments.single(), call.result)
    }

    @Test
    fun smartCastProjectionAndInferredTypeArgumentsAreKeptAtTheUseSite() {
        val code = """
            interface Key
            class ValueKey<T>(val value: T) : Key
            fun <T> pass(item: T): T = item
            fun unwrap(key: Key): Any? = if (key is ValueKey<*>) key.value else null
            fun example() = pass("typed")
        """.trimIndent()
        val input = ModuleInput("sample", "jvm", listOf(Source("Calls.kt", code)))
        val result = K2Frontend().analyze(input, emptyList())
        assertTrue(result.successful, result.diagnostics.toString())
        val start = code.indexOf("key.value")
        val smart = assertIs<ClassType>(result.expressionTypes[Span("Calls.kt", start, start + 3)])
        assertEquals("ValueKey", smart.classifier.key)
        assertSame(StarProjection, smart.arguments.single())
        val call = result.calls.single { it.callable == "pass" }
        assertEquals("kotlin.String", assertIs<ClassType>(call.typeArguments.single()).classifier.key)
        assertEquals(call.result, call.typeArguments.single())
    }
}
