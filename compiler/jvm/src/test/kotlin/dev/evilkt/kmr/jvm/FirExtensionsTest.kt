@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    org.jetbrains.kotlin.fir.extensions.FirExtensionApiInternals::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.k2.*
import kotlin.test.*
import kotlin.io.path.createTempDirectory
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.extensions.*
import org.jetbrains.kotlin.fir.references.builder.buildResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.calls.candidate.CallInfo
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.Name

private class Hooks(private val key: String) : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +{ session: FirSession -> LiteralCall(session, key) }
    }
}

private class LiteralCall(session: FirSession, private val key: String) : FirFunctionCallRefinementExtension(session) {
    override fun intercept(callInfo: CallInfo, symbol: FirNamedFunctionSymbol): CallReturnType? {
        if (symbol.callableId.asSingleFqName().asString() != "api.lookup") return null
        if ((callInfo.arguments.singleOrNull() as? FirLiteralExpression)?.value != key) return null
        return CallReturnType(buildResolvedTypeRef { coneType = session.builtinTypes.stringType.coneType })
    }

    override fun transform(call: FirFunctionCall, originalSymbol: FirNamedFunctionSymbol): FirFunctionCall {
        call.replaceCalleeReference(buildResolvedNamedReference {
            source = call.calleeReference.source
            name = call.calleeReference.name
            resolvedSymbol = originalSymbol
        })
        return call
    }

    override fun ownsSymbol(symbol: FirRegularClassSymbol) = false
    override fun anchorElement(symbol: FirRegularClassSymbol): KtSourceElement = error("No local classes")
    override fun restoreSymbol(call: FirFunctionCall, name: Name): FirRegularClassSymbol? = null
}

private class Books(var key: String = "title", var version: String = "1") : PlatformWithExtensions {
    override val id = "books"
    var factories = 0
    override fun prepare(input: ModuleInput) =
        Contribution(headers = listOf(Source("api.kt", "package api\nexternal fun lookup(key: String): Any")))

    override fun extensions(input: ModuleInput): List<FrontendExtension> {
        val literal = key
        return listOf(FirPlugin("books.literal", version, literal) { factories++; Hooks(literal) })
    }
}

class FirExtensionsTest {
    private val source = "import api.lookup\nfun selected() = lookup(\"title\")"
    private fun input(code: String) = ModuleInput("shop", "books", listOf(Source("Main.kt", code)))

    @Test fun coldLiveErrorsUndoAndProfileChangesAgree() {
        val books = Books()
        val platforms = Platforms(listOf(books, JvmPlatform()))
        val dir = createTempDirectory().toFile()
        try {
            K2LiveSession().use { live ->
                val cache = dir.resolve("fir.json")
                fun checkEdit(code: String, expected: String?): K2Incremental {
                    val phase = K2Incremental(cache, cache, "same-host", live)
                    val current = Frontend(platforms, K2Frontend(phase)).analyze(input(code))
                    val cold = Frontend(platforms, K2Frontend()).analyze(input(code))
                    assertEquals(cold.result.diagnostics.filter { it.error }, current.result.diagnostics.filter { it.error })
                    if (expected == null) {
                        assertFalse(current.result.successful)
                        assertTrue(current.result.diagnostics.any { it.error && "length" in it.message })
                    } else {
                        assertTrue(current.result.successful, current.result.diagnostics.toString())
                        assertEquals(expected, current.report().declarations.single { it.name == "selected" }.type)
                        assertEquals(cold.result, current.result)
                    }
                    return phase
                }
                val edited = source.replace("= ", "= /* edit */ ")
                assertEquals(0, checkEdit(source, "kotlin.String").reusedFir)
                assertEquals(1, checkEdit(edited, "kotlin.String").reusedFir)
                val saved = cache.readBytes()
                checkEdit(edited.replace("title", "other") + ".length", null)
                assertContentEquals(saved, cache.readBytes())
                assertEquals(1, checkEdit(edited + ".length", "kotlin.Int").reusedFir)
                checkEdit(source, "kotlin.String")
                books.key = "name"
                assertEquals("environment", checkEdit(edited, "kotlin.Any").reason)
                books.version = "2"
                assertEquals(0, checkEdit(source, "kotlin.Any").reusedFir)
                books.key = "title"
                assertEquals(0, checkEdit(edited + ".length", "kotlin.Int").reusedFir)
                assertTrue(books.factories >= 16)
                val plain = Frontend(platforms, K2Frontend()).analyze(
                    input(source).copy(target = "jvm", bindings = books.prepare(input(source)).headers))
                assertEquals("kotlin.Any", plain.report().declarations.single { it.name == "selected" }.type)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun diskSnapshotDoesNotLeakIntoAnUnconfiguredFrontend() {
        val books = Books()
        val plain = object : Platform {
            override val id = books.id
            override fun prepare(input: ModuleInput) = books.prepare(input)
        }
        val dir = createTempDirectory().toFile()
        try {
            val cache = dir.resolve("disk.json")
            fun analyze(provider: Platform, type: String): K2Incremental {
                val phase = K2Incremental(cache, cache, "identical-host")
                val result = Frontend(Platforms(listOf(provider)), K2Frontend(phase)).analyze(input(source))
                assertTrue(result.result.successful)
                assertEquals(type, result.report().declarations.single { it.name == "selected" }.type)
                return phase
            }
            analyze(books, "kotlin.String")
            assertTrue("Main.kt" in analyze(books, "kotlin.String").reused)
            assertEquals("environment", analyze(plain, "kotlin.Any").reason)
            assertEquals("environment", analyze(books, "kotlin.String").reason)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun registrationsAreOrderedAndUnsupportedHostsFailClosed() {
        val a = FirPlugin("a", "1") { Hooks("one") }
        val b = FirPlugin("b", "2") { Hooks("two") }
        assertNotEquals(FirExtensions(listOf(a, b)).fingerprint, FirExtensions(listOf(b, a)).fingerprint)
        assertFailsWith<IllegalArgumentException> { FirExtensions(listOf(a, a)) }
        val unknown = object : FrontendExtension { override val id = "foreign"; override val version = "1" }
        assertFailsWith<IllegalArgumentException> { FirExtensions(listOf(unknown)) }
        val plain = Frontend(Platforms(listOf(Books()))) { _, _ -> error("unexpected fallback") }
        assertFailsWith<IllegalArgumentException> { plain.analyze(input(source)) }
    }
}
