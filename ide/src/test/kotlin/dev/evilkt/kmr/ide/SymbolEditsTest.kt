package dev.evilkt.kmr.ide

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import kotlin.test.*

class SymbolEditsTest {
    private fun id(owner: String) = LinkName("web", "books", listOf(owner), "property", "title").symbol()
    private val book = id("Book")
    private val album = id("Album")
    private val view = id("Summary")
    private val projected = id("Projected")
    private val symbols = listOf(book, album, view, projected).map { KSymbol(it, "title", "property") }
    private val input = mapOf("read" to DocumentVersion(1, "title title title"))
    private fun derived(from: SymbolId, to: SymbolId) =
        SymbolRelation(from, to, RelationKind.DERIVED, NamingPolicy.FOLLOW)
    private fun use(symbol: SymbolId, start: Int = 0, policy: NamingPolicy = NamingPolicy.FOLLOW) =
        SymbolUsage(symbol, Span("read", start, start+5), "title", UsageRole.READ, policy)

    @Test fun multiplePartsAndOneEffectiveIdentity() {
        val parts = listOf(DeclarationRole.READ, DeclarationRole.WRITE).mapIndexed { i, role ->
            DeclarationPart(DeclarationId(book, "part$i"), DeclarationOrigin("title", Span("file$i", 0, 5)), setOf(role))
        }
        val data = SymbolSnapshot(1, symbols, parts)
        assertEquals(parts, data.parts(book))
        assertTrue(data.parts(album).isEmpty())
        assertFailsWith<IllegalArgumentException> {
            SymbolSnapshot(1, symbols, parts + parts[1].copy(id = parts[0].id))
        }
    }

    @Test fun directBindingWithoutHeaderAndTwoRolesOnOneToken() {
        val b = BindingId(ExternalId("example", "web", LinkName("web","books",listOf("Book"),"property","title")), "get")
        val key = use(projected, policy = NamingPolicy.TRANSFORM).copy(binding = b)
        val local = use(album).copy(role = UsageRole.DECLARATION)
        val uses = listOf(key, local, use(book, 6, NamingPolicy.FIXED), use(view, 12))
        val paths = listOf(derived(view, book), derived(projected, view), derived(projected, book))
        val data = SymbolSnapshot(8, symbols, relations = paths, uses = uses, bindings = mapOf(b to projected))
        assertEquals(2, data.at("read", 5).size)
        assertEquals(book, data.trace(data.binding(b)!!).unique)
        assertEquals(3, data.usages(book).size)
        val preview = SymbolEdits(data).preview(book,"name",input) { use, new -> "$new as ${use.spelling}" }!!
        assertEquals("name as title title name", preview.changes["read"])
        assertFailsWith<IllegalStateException> { preview.verify { input[it]?.copy(stamp = 2) } }
        assertFailsWith<IllegalArgumentException> { SymbolEdits(data).preview(book,"name",input) }
        assertFailsWith<IllegalArgumentException> { SymbolSnapshot(1,symbols,uses=listOf(key)) }
    }

    @Test fun ambiguousChainsCyclesAndMissingProvidersFailClosed() {
        for (edges in listOf(
            listOf(derived(view, book), derived(view, album)),
            listOf(derived(view, book), derived(view, projected), derived(projected, view))
        )) {
            val data = SymbolSnapshot(1, symbols, relations = edges, uses = listOf(use(view)))
            assertNull(data.trace(view).unique)
            assertFailsWith<IllegalArgumentException> { SymbolEdits(data).preview(book,"name",input) }
        }
        val failed = SymbolSnapshot(1, symbols, problems = mapOf("web" to listOf("provider unavailable")))
        assertFailsWith<IllegalArgumentException> { SymbolEdits(failed).preview(book,"name",input) }
    }
}
