package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.SymbolId
import kotlin.test.*

class IncrementalTest {
    private val a = SymbolId("m", "a")
    private val b = SymbolId("m", "b")
    private val c = SymbolId("m", "c")
    private val d = SymbolId("m", "d")
    private val dep = SymbolId("external", "method")
    private val decl = listOf(a, b, c, d).associateWith { SymbolState(it.key, "Int", "body", "at") }
    private val edges =
        setOf(
            SymbolDependency(b, a, DependencySite.SIGNATURE),
            SymbolDependency(c, b, DependencySite.IMPLEMENTATION),
            SymbolDependency(d, c, DependencySite.IMPLEMENTATION))

    private fun module(
        s: Map<SymbolId, SymbolState<String>> = decl,
        links: Set<SymbolDependency> = edges,
        env: String = "v1"
    ) = ModuleState("m", env, s.entries.associate { it.value.source to it.value.toString() }, s, links)

    @Test
    fun implementationAndLocationDoNotChangeConsumers() {
        val old = module()
        assertTrue(IncrementalPlanner.plan(old, old).invalidated.isEmpty())
        val updated = decl.getValue(a).copy(implementation = "return 42", location = "offset 2")
        val plan = IncrementalPlanner.plan(old, module(decl + (a to updated)))
        assertEquals(setOf(ChangeReason.IMPLEMENTATION, ChangeReason.LOCATION), plan.invalidated.getValue(a))
        assertTrue(plan.changedSignatures.isEmpty())
        assertEquals(setOf(b, c, d), plan.reusable)
        assertEquals(setOf("a"), plan.recompile)
    }

    @Test
    fun signatureReachesTransitiveDeclarationsAndOnlyDirectBodyUsers() {
        val edit = module(decl + (a to decl.getValue(a).copy(signature = "Long")))
        val plan = IncrementalPlanner.plan(module(), edit)
        assertEquals(setOf(a, b), plan.changedSignatures)
        assertEquals(setOf(a, b, c), plan.invalidated.keys)
        assertEquals(setOf(d), plan.reusable)
    }

    @Test
    fun removalsAndRebindingFollowBothGraphs() {
        val edit =
            module(
                decl - a, edges.filterNot { it.to == a }.toSet() + SymbolDependency(b, dep, DependencySite.SIGNATURE))
        val change = IncrementalPlanner.plan(module(), edit)
        assertEquals(setOf(a), change.removed)
        assertEquals(setOf("a"), change.sources.removed)
        assertEquals(setOf(b, c), change.invalidated.keys)
        assertTrue(ChangeReason.BINDING in change.invalidated.getValue(b))
        assertEquals(setOf(b, c), IncrementalPlanner.plan(edit, edit, setOf(dep)).invalidated.keys)
        assertTrue(IncrementalPlanner.plan(edit, edit, externalImplementations = setOf(dep)).invalidated.isEmpty())
    }

    @Test
    fun inlineAndSignatureCyclesTerminateAndOwnersInvalidateMembers() {
        val graph =
            edges +
                SymbolDependency(a, b, DependencySite.SIGNATURE) +
                SymbolDependency(d, c, DependencySite.INLINE) +
                SymbolDependency(c, d, DependencySite.INLINE)
        val old = module(links = graph)
        val updated = module(decl + (a to decl.getValue(a).copy(signature = "Double")), graph)
        assertEquals(decl.keys, IncrementalPlanner.plan(old, updated).invalidated.keys)
        val call = module(decl + (c to decl.getValue(c).copy(implementation = "x")), graph)
        assertEquals(setOf(c, d), IncrementalPlanner.plan(old, call).invalidated.keys)
        val owned = decl + (b to decl.getValue(b).copy(owner = a))
        val before = module(owned, emptySet())
        val after = module(owned + (a to decl.getValue(a).copy(signature = "T")), emptySet())
        assertEquals(setOf(a, b), IncrementalPlanner.plan(before, after).invalidated.keys)
    }

    @Test
    fun freshBuildAndEnvironmentChangesAreConservative() {
        assertTrue(IncrementalPlanner.plan(null, module()).reusable.isEmpty())
        assertTrue(IncrementalPlanner.plan(module(), module(env = "changed")).reusable.isEmpty())
        assertFailsWith<IllegalArgumentException> { module(decl - a) }
        assertEquals(
            setOf("a"), IncrementalPlanner.plan(module(decl - a, emptySet()), module(links = emptySet())).sources.added)
    }
}
