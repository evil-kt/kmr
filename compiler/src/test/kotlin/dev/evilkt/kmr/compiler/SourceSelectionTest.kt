package dev.evilkt.kmr.compiler

import kotlin.test.*

class SourceSelectionTest {
    @Test fun platformBoundariesAndRecursiveGroupsAreResolvedTogether() {
        val graph = linkedMapOf(
            "externalCall" to listOf("provided", "leaf"), "leaf" to emptyList(),
            "cycle" to listOf("back"), "back" to listOf("cycle"),
            "unsupported" to listOf("missing"), "outer" to listOf("unsupported"),
            "provided" to listOf("missing"))
        val result = availableSources(graph, graph.keys, setOf("provided"))
        assertEquals(setOf("externalCall", "leaf", "cycle", "back"), result.closure.included)
        assertEquals(setOf("externalCall", "cycle"), result.closure.roots)
        assertEquals(setOf("provided"), result.closure.external)
        assertEquals(mapOf("unsupported" to "missing", "outer" to "unsupported"), result.blockedBy)
    }

    @Test fun anUnsupportedLeafRejectsItsWholeCycle() {
        val graph = mapOf(1 to listOf(2), 2 to listOf(1, 3), 3 to emptyList())
        val result = availableSources(graph, setOf(1, 2))
        assertTrue(result.closure.included.isEmpty())
        assertEquals(mapOf(2 to 3, 1 to 2), result.blockedBy)
    }
}
