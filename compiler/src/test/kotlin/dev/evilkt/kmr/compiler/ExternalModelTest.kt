package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.SymbolId
import kotlin.test.*

class ExternalModelTest {
    @Test fun environmentAndPayloadsKeepStableKeyOrder() {
        val input = linkedMapOf("z" to "1", "b" to "2", "a" to "3")
        val keys = listOf("a", "b", "z")
        val codec = PayloadCodec("symbol", 1) { it }
        assertEquals(keys, codec.payload(input).fields.keys.toList())
        val registry = PayloadRegistry(*input.keys.map { key -> PayloadCodec(key, 1) { it } }.toTypedArray())
        assertEquals(keys, registry.versions.keys.toList())
        val environment = TargetEnvironment(options = input, contracts = input)
        val reversed = input.toList().asReversed().toMap()
        assertEquals(environment.key().toString(), environment.copy(options = reversed, contracts = reversed).key().toString())
    }

    @Test fun shadowingAndEmptyLookupsRespectScopeAndDependencySite() {
        val user = SymbolId("mod", "user")
        val exported = SymbolId("mod", "exported")
        val other = SymbolId("mod", "other")
        val function = SymbolId("mod", "f")
        val candidate = SymbolId("mod", "overload")
        val key = LookupName("pkg", "pick")
        fun state(present: Boolean, body: String = "v1", type: String = "Int"): ModuleState<String> {
            val symbols = listOf(user, exported, other, function).associateWith { SymbolState(it.key, "api") }.toMutableMap()
            if (present) symbols[candidate] = SymbolState("lib", type, body)
            return ModuleState("mod", "js", symbols.values.associate { it.source to it.signature }, symbols,
                setOf(SymbolDependency(other, user, DependencySite.IMPLEMENTATION)),
                setOf(NameLookup(user, key, DependencySite.SIGNATURE),
                    NameLookup(exported, LookupName("another", "pick"), DependencySite.IMPLEMENTATION)),
                if (present) mapOf(key to setOf(candidate)) else emptyMap())
        }
        for ((a, b) in listOf(state(false) to state(true), state(true) to state(false),
            state(true) to state(true, type = "String"))) {
            val plan = IncrementalPlanner.plan(a, b)
            assertContains(plan.invalidated.getValue(user), ChangeReason.LOOKUP)
            assertContains(plan.invalidated, other)
            assertContains(plan.reusable, exported)
        }
        val body = IncrementalPlanner.plan(state(true), state(true, "v2"))
        assertEquals(setOf(candidate), body.invalidated.keys)
    }

    @Test fun aFailedOrLateRequestCannotReplaceTheLastGoodBuild() {
        val store = Publications<String, String>()
        val first = store.begin()
        assertTrue(store.record(first, "definitions", true))
        assertTrue(store.publish(first, "v1"))
        val old = store.begin()
        val next = store.begin()
        assertFalse(store.record(old, "late", true))
        assertTrue(store.record(next, "editor error", false))
        assertFalse(store.publish(next, "invalid"))
        assertEquals("editor error", store.current().draft?.value)
        assertEquals("definitions", store.current().declarations?.value)
        val link = store.begin()
        assertTrue(store.record(link, "new api", true))
        assertFailsWith<IllegalStateException> { store.publish(link, "v2") { error("link failed") } }
        val canceled = store.begin()
        store.cancel(canceled)
        assertFalse(store.record(canceled, "canceled", true))
        assertEquals("new api", store.current().declarations?.value)
        assertEquals(Versioned(first, "v1"), store.current().artifact)
    }

    @Test fun payloadsAreExplicitAndNeverLoadedByClassName() {
        val codec = PayloadCodec("ts.property", 2) { it.getValue("owner") }
        val registry = PayloadRegistry(codec)
        val payload = codec.payload(mapOf("owner" to "Article"))
        assertEquals("Article", registry.decode(payload))
        assertNull(registry.decode(payload.copy(version = 1)))
        assertNull(registry.decode(payload.copy(kind = "java.io.File")))
        assertNull(registry.decode(payload.copy(fields = emptyMap())))
        assertNull(registry.restore(ExternalSnapshot.EMPTY.copy(format = 2)))
    }
}
