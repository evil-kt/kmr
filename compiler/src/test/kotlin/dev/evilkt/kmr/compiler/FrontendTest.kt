package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.*
import kotlin.test.*

class FrontendTest {
    private val input = ModuleInput("app", "test", listOf(Source("App.kt", "fun main() {}")))
    private val id = SymbolId("demo", "key")
    private val result = ClassType(SymbolId("demo", "Title"))
    private val external = object : Platform {
        override val id = "test"
        override fun prepare(input: ModuleInput): Contribution {
            val property = PropertyDeclaration(this@FrontendTest.id, "title", result)
            val names = ScopeProvider { request ->
                if (request is ScopeRequest.Lexical) listOf(Scope.of(listOf(Binding(property)))) else emptyList()
            }
            return Contribution(headers = listOf(Source("Bridge.kt", "class Title")), providers = listOf(names))
        }
    }

    @Test fun targetIsLocalToTheInvocation() {
        val empty = object : Platform {
            override val id = "empty"
            override fun prepare(input: ModuleInput) = Contribution()
        }
        val frontend = Frontend(Platforms(listOf(external, empty))) { module, headers ->
            if (module.target == "test") assertEquals("Bridge.kt", headers.single().path)
            else assertTrue(headers.isEmpty())
            FrontendResult(emptyList())
        }
        val lookup = Lookup(NameQuery("title"))
        val local = frontend.analyze(input)
        assertIs<Resolution.NotFound>(frontend.analyze(input.copy(target = "empty")).types.resolve(lookup))
        assertEquals(result, assertIs<Resolution.Selected>(local.types.resolve(lookup)).type)
    }

    @Test fun rejectMissingDuplicateAndIncompatibleProviders() {
        assertFailsWith<IllegalArgumentException> { Platforms(listOf(external))["other"] }
        assertFailsWith<IllegalArgumentException> { Platforms(listOf(external, external)) }
        val future = object : Platform by external { override val apiVersion = 999 }
        assertFailsWith<IllegalArgumentException> { Platforms(listOf(future)) }
    }

    @Test fun refuseCollisionsBeforeLoadingCompiler() {
        val frontend = Frontend(Platforms(listOf(external))) { _, _ -> fail("must not enter compiler") }
        assertFailsWith<IllegalArgumentException> {
            frontend.analyze(input.copy(sources = listOf(Source("Bridge.kt", "class User"))))
        }
    }
}
