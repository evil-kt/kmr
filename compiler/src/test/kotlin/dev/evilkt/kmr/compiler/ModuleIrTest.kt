package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.SymbolId
import kotlin.test.*

class ModuleIrTest {
    private fun symbol(name: String, owners: List<String> = listOf("Page")) =
        LinkName("books", "library", owners, "method", name)

    @Test
    fun identitiesAreIndependentOfPositionsAndDistinguishOwnersAndOverloads() {
        val f = symbol("load")
        assertNotEquals(f.symbol(), f.copy(owners = listOf("Shelf")).symbol())
        assertNotEquals(f.symbol(), f.copy(discriminator = "(Int)").symbol())
        assertNotEquals(f.symbol(), f.copy(kind = "getter").symbol())
        assertNotEquals(symbol("y:z").symbol(), symbol("z", listOf("Page:y")).symbol())
        fun create(start: Int, body: String) =
            ModuleIrBuilder<String, String>("books")
                .apply {
                    declare(f.symbol(), "(): String", origin = Span("Page.kt", start, start + 10))
                    implement(f.symbol(), body)
                }
                .build()
        val before = create(0, "return first")
        val after = create(80, "return second")
        assertEquals(before.declarations, after.declarations)
        assertNotEquals(before.bodies, after.bodies)
        assertNotEquals(before.origins, after.origins)
    }

    @Test
    fun linkSupportsCyclesAndExternalDeclarations() {
        val a = symbol("a").symbol()
        val b = symbol("b").symbol()
        val graph = ModuleIrBuilder<String, SymbolId>("books")
        graph.declare(a, "a")
        graph.implement(a, b)
        graph.reference(a, b, DependencySite.IMPLEMENTATION)
        graph.declare(b, "b")
        graph.implement(b, a)
        graph.reference(b, a, DependencySite.IMPLEMENTATION)
        graph.reference(b, SymbolId("other", "Reader"), DependencySite.SIGNATURE)
        val snapshot = graph.build()
        val visits = mutableListOf<String>()
        snapshot.link({ it.signature }) { owner, body, symbols -> visits += owner + symbols.getValue(body) }
        assertEquals(listOf("ab", "ba"), visits)
        assertEquals(3, snapshot.dependencies.size)
    }

    @Test
    fun invalidDefinitionsAreRejected() {
        val graph = ModuleIrBuilder<Unit, Unit>("books")
        val a = symbol("a").symbol()
        val b = symbol("b").symbol()
        assertFailsWith<IllegalArgumentException> { graph.implement(a, Unit) }
        assertFailsWith<IllegalArgumentException> { graph.declare(b, Unit, owner = a) }
        graph.declare(a, Unit)
        assertFailsWith<IllegalArgumentException> { graph.declare(a, Unit) }
        graph.implement(a, Unit)
        assertFailsWith<IllegalArgumentException> { graph.implement(a, Unit) }
        graph.reference(a, b, DependencySite.IMPLEMENTATION)
        assertFailsWith<IllegalArgumentException> { graph.build() }
    }
}
