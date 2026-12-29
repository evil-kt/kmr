package dev.evilkt.kmr.compiler

import kotlin.test.*

class InvocationGraphTest {
    private fun line(size: Int) =
        FlowBody(List(size) { i -> if (i == 0) emptyList() else listOf(i - 1) }, 0, size - 1)
    private val book = FlowValue.Source("Book")
    private val album = FlowValue.Source("Album")

    @Test fun eachCallReadsTheLiveSlotButSharedSyntaxSeesEveryCall() {
        val graph = InvocationGraph()
        val root = graph.root(line(7))
        val body = line(3)
        val first = root.invoke(1, 2, body)
        val second = root.invoke(4, 5, body)
        val flow = OriginFlow(graph.points(mapOf(
            root.point(1) to FlowStore(0, book),
            root.point(3) to FlowStore(0, album),
            root.point(4) to FlowStore(1, FlowValue.Read(0, first.point(1)))
        )))
        val a = FlowValue.Read(0, first.point(1))
        val b = FlowValue.Read(0, second.point(1))
        assertEquals("Book", flow.origins(a).unique)
        assertEquals("Album", flow.origins(b).unique)
        assertEquals("Book", flow.origins(FlowValue.Read(1, root.point(6))).unique)
        assertEquals(setOf("Book", "Album"), flow.origins(FlowValue.Choice(listOf(a, b))).candidates)
    }

    @Test fun repeatedInvocationsSequenceWritesAndPreserveBranches() {
        val graph = InvocationGraph()
        val root = graph.root(FlowBody(listOf(emptyList(), listOf(0), listOf(1), listOf(1,2)), 0, 3))
        val first = root.invoke(1, 2, line(3))
        val second = root.invoke(1, 2, line(3))
        val inner = first.invoke(0, 1, line(3))
        val flow = OriginFlow(graph.points(mapOf(
            root.point(1) to FlowStore(0, book),
            inner.point(1) to FlowStore(0, album)
        )))
        assertEquals("Album", flow.origins(FlowValue.Read(0, second.point(1))).unique)
        assertNull(flow.origins(FlowValue.Read(0, root.point(3))).unique)
    }

    @Test fun insertingCallsOnOneEdgeDoesNotEraseABypass() {
        val graph = InvocationGraph()
        val root = graph.root(FlowBody(listOf(emptyList(), listOf(0), listOf(0,1), listOf(2)), 0, 3))
        val first = root.invoke(1, 2, line(3))
        root.invoke(1, 2, line(2))
        val flow = OriginFlow(graph.points(mapOf(
            root.point(0) to FlowStore(0, book),
            first.point(1) to FlowStore(0, album)
        )))
        val result = flow.origins(FlowValue.Read(0, root.point(3)))
        assertTrue(result.complete)
        assertEquals(setOf("Book", "Album"), result.candidates)
    }

    @Test fun invalidFramesCannotRedirectUnrelatedControlFlow() {
        val graph = InvocationGraph()
        val root = graph.root(line(4))
        assertFailsWith<IllegalArgumentException> { root.invoke(0, 3, line(2)) }
        assertFailsWith<IllegalArgumentException> { root.point(4) }
        assertFailsWith<IllegalStateException> { graph.root(line(3)) }
        assertEquals(4, graph.size)
    }
}
