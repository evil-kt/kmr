@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.k2.NativeFrontend
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.util.dump
import kotlin.test.*

class K2IrCompilerTest {
    @Test fun redeclarationsRetainBothSourceLocationsWithoutMaskingK2Errors() {
        val sources = listOf(Source("one.kt", "class Dup"), Source("two.kt", "class Dup"))
        val engine = NativeFrontend(K2IrCompiler()) { _, _ -> fail("invalid program delivered IR") }
        val result = Frontend(Platforms(listOf(JvmPlatform())), engine).analyze(input(*sources.toTypedArray())).result
        assertFalse(result.successful)
        val ids = result.files.flatMap { it.declarations }.filter { it.name == "Dup" }.map { it.id }
        assertEquals(2, ids.toSet().size)
        assertEquals(setOf("one.kt", "two.kt"), ids.map { result.origins.getValue(it).path }.toSet())
    }

    @Test fun directIrIncludesDeclaredHeadersAndKeepsLogicalPaths() {
        val source = Source("src/Use.kt", "package demo\nfun use() = value()")
        val binding = Source("bindings/Use.kt", "package demo\nfun value() = 42")
        val module = input(source).copy(bindings = listOf(binding))
        val ir = run(module, K2IrParser.LIGHT_TREE)
        assertContains(ir, "src/Use.kt")
        assertContains(ir, "bindings/Use.kt")
        assertContains(ir, "name:use")
    }

    @Test fun recoverableErrorsKeepFirButCannotPublishIr() {
        val source = Source("Draft.kt", "fun good() = 42\nfun bad() = missing(good())")
        val frontend = NativeFrontend(K2IrCompiler()) { _, _ -> fail("IR on errors") }
        val result = frontend.analyze(input(source), emptyList())
        assertFalse(result.successful)
        assertTrue(result.files.single().declarations.any { it.name == "good" })
        assertTrue(result.diagnostics.any { it.error && it.span?.path == source.path })
    }

    private fun input(vararg sources: Source) = ModuleInput("probe", "jvm", sources.toList())
    private fun run(input: ModuleInput, parser: K2IrParser): String {
        val dumps = mutableListOf<String>()
        val diagnostics = K2IrCompiler(parser).compile(input) { ir -> dumps += ir.dump() }
        assertTrue(diagnostics.none { it.error }, diagnostics.toString())
        return dumps.single()
    }

    @Test fun bothPathsProduceTheSameIrForCrossFileGenericOverloads() {
        val module = input(
            Source("app/Use.kt", "package demo\nfun answer() = pick(id(42))"),
            Source("api/Library.kt", """
                package demo
                fun <T> id(x: T): T = x
                fun <T> pick(x: T): T = x
                fun pick(x: Int): String = "chosen"
            """.trimIndent())
        )
        val reference = run(module, K2IrParser.LIGHT_TREE)
        assertContains(reference, "name:answer")
        assertContains(reference, "returnType:kotlin.String")
        assertContains(reference, "CALL")
        assertEquals(reference, run(module, K2IrParser.MULTIPLATFORM))
    }

    @Test fun refusesInvalidSourcesBeforeIrDelivery() {
        for (text in listOf(
            "fun missing() = unknown(42)", "fun f() = listOf(1", "fun f(): Int = false",
            "data class Invalid(x: Int)", "fun broken() = 1 +", "fun wrong() = 1 2"
        )) {
            val results = K2IrParser.entries.map { parser ->
                val errors = K2IrCompiler(parser).compile(input(Source("broken/Input.kt", text))) {
                    fail("$parser emitted invalid IR for $text")
                }
                assertTrue(errors.any { it.error && it.span?.path == "broken/Input.kt" }, "$parser $text: $errors")
                errors.filter { it.error }
            }
            assertEquals(results.first(), results.last(), text)
        }
    }

    @Test fun languageFeaturesReachTheSameUnloweredIr() {
        val module = input(Source("Model.kt", """
            package sample
            data class Box<out T>(val value: T)
            sealed interface State
            data object Done : State
            data class Count(val n: Int) : State
            fun inspect(s: State) = when (s) {
                Done -> 0
                is Count -> s.n
            }
            fun String?.lengthOr(default: Int = -1) = this?.length ?: default
            inline fun <reified T> cast(value: Any?): T? = value as? T
            suspend fun collect(vararg inputs: String?) =
                inputs.map { it.lengthOr() }.map(::Box)
            val names = listOf("a", "📚").map { "item=${'$'}it" }
            fun loop(xs: List<Int>): Int {
                var total = 0
                for (x in xs) if (x > 0) total += x
                return total
            }
        """.trimIndent()))
        val reference = run(module, K2IrParser.LIGHT_TREE)
        assertContains(reference, "FUN LOCAL_FUNCTION_FOR_LAMBDA")
        assertContains(reference, "WHEN")
        assertEquals(reference, run(module, K2IrParser.MULTIPLATFORM))
    }

    @Test fun actualizationChecksRunBeforeDelivery() {
        val common = Source("common/Api.kt", "package api\nexpect fun size(): Int\nfun get() = size()")
        val settings = K2LibrarySettings(commonSources = setOf(common.path))
        for (parser in K2IrParser.entries) {
            val engine = K2IrCompiler(parser, settings)
            val valid = input(common, Source("platform/Size.kt", "package api\nactual fun size() = 3"))
            val ir = mutableListOf<String>()
            val reports = engine.compile(valid) { ir += it.dump() }
            assertTrue(reports.none { it.error }, reports.toString())
            assertContains(ir.single(), "name:size")
            val invalid = input(common, Source("platform/Size.kt", "package api\nfun other() = 3"))
            val errors = engine.compile(invalid) { fail("Missing actual reached IR consumer") }
            assertTrue(errors.any { it.error }, errors.toString())
        }
    }

    @Test fun aFailingCallbackDoesNotPoisonTheNextRequest() {
        val engine = K2IrCompiler()
        val module = input(Source("ok.kt", "fun ok() = 1"))
        assertFailsWith<IllegalStateException> { engine.compile(module) { error("stop") } }
        var delivered = false
        val reports = engine.compile(module) { delivered = true }
        assertTrue(reports.none { it.error } && delivered)
        assertFailsWith<IllegalArgumentException> { engine.compile(input(module.sources.single(), module.sources.single())) {} }
    }

    @Test fun nativeFrontendDeliversBeforeDisposal() {
        val module = input(Source("A.kt", "fun answer() = 42"))
        var calls = 0
        val engine = NativeFrontend(K2IrCompiler()) { ir, result ->
            assertTrue(result.successful)
            val answer = ir.files.single().declarations.filterIsInstance<IrSimpleFunction>().single()
            assertEquals("answer", answer.name.asString())
            assertNotNull(answer.body)
            calls++
        }
        val result = Frontend(Platforms(listOf(JvmPlatform())), engine).analyze(module).result
        assertTrue(result.successful, result.diagnostics.toString())
        assertEquals(1, calls)
    }
}
