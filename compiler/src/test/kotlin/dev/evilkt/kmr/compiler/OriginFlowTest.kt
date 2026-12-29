package dev.evilkt.kmr.compiler

import kotlin.test.*

class OriginFlowTest {
    private val book = FlowValue.Source("Book")
    private val album = FlowValue.Source("Album")
    private val entry = FlowPoint<String>(emptyList())
    private fun store(before: Int, value: FlowValue<String>, slot: Int = 0) =
        FlowPoint(listOf(before), FlowStore(slot, value))

    @Test fun copiesRetainTheirOwnProgramPointAndStrongUpdatesKillEarlierWrites() {
        val flow = OriginFlow(listOf(entry, store(0, book), store(1, FlowValue.Read(0, 2), 1),
            store(2, album), FlowPoint(listOf(3))))
        assertEquals("Book", flow.origins(FlowValue.Read(0, 2)).unique)
        assertEquals("Book", flow.origins(FlowValue.Read(1, 4)).unique)
        assertEquals("Album", flow.origins(FlowValue.Read(0, 4)).unique)
    }

    @Test fun onlyReachablePredecessorsContributeToAJoin() {
        fun atJoin(vararg predecessors: Int) = OriginFlow(listOf(entry, store(0, book),
            store(0, book), store(0, album), FlowPoint(predecessors.toList()))).origins(FlowValue.Read(0, 4))
        assertEquals("Book", atJoin(1, 2).unique)
        val both = atJoin(1, 3)
        assertEquals(setOf("Book", "Album"), both.candidates)
        assertNull(both.unique)
        val missing = atJoin(1, 0)
        assertEquals(setOf("Book"), missing.candidates)
        assertFalse(missing.complete)
        assertNull(missing.unique)
    }

    @Test fun choicesPreserveUncertaintyEvenWithOneKnownRoot() {
        val flow = OriginFlow(listOf(entry))
        assertEquals("Book", flow.origins(FlowValue.Choice(listOf(book, book))).unique)
        assertNull(flow.origins(FlowValue.Choice(listOf(book, FlowValue.Unknown))).unique)
        assertNull(flow.origins(FlowValue.Choice(emptyList())).unique)
        assertNull(flow.origins(FlowValue.Read(0, 20)).unique)
    }

    @Test fun loopsReachFixedSourcesWithoutFollowingCopiesForever() {
        fun loop(value: FlowValue<String>) = OriginFlow(listOf(entry, store(0, book),
            FlowPoint(listOf(1, 3)), store(2, value))).origins(FlowValue.Read(0, 2))
        assertEquals("Book", loop(FlowValue.Read(0, 3)).unique)
        assertEquals(setOf("Book", "Album"), loop(album).candidates)
        assertFailsWith<IllegalArgumentException> { OriginFlow(listOf(FlowPoint<String>(listOf(1)))) }
    }
}
