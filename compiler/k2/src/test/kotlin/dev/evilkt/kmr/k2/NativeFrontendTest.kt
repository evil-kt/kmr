package dev.evilkt.kmr.k2

import dev.evilkt.kmr.compiler.*
import kotlin.test.*

class NativeFrontendTest {
    @Test fun namesAreDistinctAndPositionsReferToTheSnapshot() {
        val user = Source("src/x.kt", "//🌱\nval x = 1")
        val header = Source("bindings/x.kt", "val y = 2")
        val files = K2Inputs(input.copy(sources = listOf(user)), listOf(header)) { "virtual/" + it.path }
        assertEquals(Span(user.path, 5, 6), files.span("virtual/src/x.kt", 2, 1))
        assertEquals(user, files.source("virtual/src/x.kt"))
        assertNull(files.span("virtual/src/x.kt", 2, 90))
        assertFailsWith<IllegalArgumentException> {
            K2Inputs(input.copy(sources = listOf(user)), listOf(header)) { "same.kt" }
        }
    }

    private val input = ModuleInput("demo", "native", listOf(Source("one.kt", "fun f() = 1")))
    private val headers = listOf(Source("library.kt", "external fun lookup(): Int"))
    private val platforms = Platforms(listOf(object : Platform {
        override val id = "native"
        override fun prepare(input: ModuleInput) = Contribution(headers)
    }))

    @Test fun oneScopedDeliveryAndDetachedDiagnostics() {
        lateinit var borrowed: NativeSession<String>
        val visits = mutableListOf<String>()
        val engine = NativeFrontend(NativeCompiler<String> { request, stubs, session ->
            assertEquals(input, request)
            assertEquals(headers, stubs)
            borrowed = session
            assertTrue(session.registrars().isEmpty())
            assertFailsWith<IllegalStateException> { session.registrars() }
            session.capture(emptyList()) { null }
            assertFailsWith<IllegalStateException> { session.capture(emptyList()) { null } }
            session.report(Diagnostic("note", false, code = "INFO"))
            session.deliver("native")
            assertFailsWith<IllegalStateException> { session.deliver("duplicate") }
        }) { ir, facts ->
            assertTrue(facts.successful)
            visits += ir
        }
        val result = Frontend(platforms, engine).analyze(input).result
        assertEquals(listOf("native"), visits)
        assertEquals("INFO", result.diagnostics.single().code)
        assertFailsWith<IllegalStateException> { borrowed.report(Diagnostic("late", true)) }
    }

    @Test fun failedEditKeepsDiagnosticsAndCannotEmit() {
        val engine = NativeFrontend(NativeCompiler<String> { _, _, session ->
            session.capture(emptyList()) { null }
            session.report(Diagnostic("read only", true, Span("one.kt", 0, 1), "READ_ONLY"))
            assertFailsWith<IllegalStateException> { session.deliver("bad") }
        }) { _, _ -> fail("emitted invalid IR") }
        val result = Frontend(platforms, engine).analyze(input).result
        assertFalse(result.successful)
        assertEquals("READ_ONLY", result.diagnostics.single().code)
    }

    @Test fun cancellationClosesScopeWithoutPublishing() {
        lateinit var borrowed: NativeSession<Unit>
        val engine = NativeFrontend(NativeCompiler<Unit> { _, _, session ->
            borrowed = session
            throw java.util.concurrent.CancellationException()
        })
        assertFailsWith<java.util.concurrent.CancellationException> { Frontend(platforms, engine).analyze(input) }
        assertFailsWith<IllegalStateException> { borrowed.capture(emptyList()) { null } }
    }

    @Test fun failureInConsumerClosesTheRequestAndPropagates() {
        lateinit var borrowed: NativeSession<String>
        val engine = NativeFrontend(NativeCompiler<String> { _, _, session ->
            borrowed = session
            session.capture(emptyList()) { null }
            session.deliver("valid")
        }) { _, _ -> throw IllegalArgumentException("backend failed") }
        val error = assertFailsWith<IllegalArgumentException> { Frontend(platforms, engine).analyze(input) }
        assertEquals("backend failed", error.message)
        assertFailsWith<IllegalStateException> { borrowed.report(Diagnostic("late", true)) }
    }

    @Test fun missingNativeSupportIsNotSilentlyAccepted() {
        val ext = FirPlugin("plugin", "1") { error("unused") }
        val engine = NativeFrontend(NativeCompiler<Unit> { _, _, session ->
            session.capture(emptyList()) { null }
        })
        assertFailsWith<IllegalStateException> { engine.analyze(input, headers, listOf(ext)) }
        val incomplete = NativeFrontend(NativeCompiler<Unit> { _, _, _ -> })
        assertFailsWith<IllegalStateException> { incomplete.analyze(input, headers) }
    }
}
