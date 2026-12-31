package dev.evilkt.kmr.compiler

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class MonitorTest {
    @Test fun concurrentPublicationTicketsStayUnique() {
        val state = Publications<Int, Int>()
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(4) {
                pool.submit(Callable {
                    gate.await()
                    List(1_000) { state.begin() }
                })
            }
            gate.countDown()
            val tickets = tasks.flatMap { it.get(10, TimeUnit.SECONDS) }
            assertEquals((1L..4_000L).toSet(), tickets.toSet())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun callbacksCanWaitForAnotherQueryInTheSameSession() {
        val link = LinkName("lib", "ns", emptyList(), "function", "foo")
        val id = BindingId(ExternalId("target", "variant", link), "call")
        val session = ProjectionSession<String, String>("target", "variant")
        val executor = Executors.newSingleThreadExecutor()
        try {
            fun query(input: String) = executor.submit(Callable {
                session.resolve(id, input, { input })
            }).get(5, TimeUnit.SECONDS)
            val result = session.resolve(id, "root", { query("local") }, { it + query("fallback") })
            assertEquals("localfallback", result)
        } finally {
            executor.shutdownNow()
        }
    }
}
