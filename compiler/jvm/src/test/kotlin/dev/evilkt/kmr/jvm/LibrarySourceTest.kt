package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class LibrarySourceTest {
    @Test fun commonModuleKeepsPlatformRequirementsSeparateFromBodies() {
        val input = ModuleInput("shared", "common", listOf(
            Source("commonMain/Token.kt", "package demo\nexpect class Token\nexpect fun read(): Token"),
            Source("commonMain/Use.kt", "package demo\nfun take(): Token = read()")))
        val common = K2CommonFrontend()
        val r = common.analyze(input, emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        val read = r.functions.single { it.signature?.startsWith("demo.read<") == true }
        val take = r.functions.single { it.signature?.startsWith("demo.take<") == true }
        assertTrue(read.expected)
        assertFalse(read.hasBody)
        assertTrue(take.hasBody)
        assertFalse(take.expected)
        assertEquals(read.signature, r.calls.single { it.callable == "demo.read" }.signature)
        val error = common.analyze(input.copy(sources = listOf(input.sources.last())), emptyList())
        assertFalse(error.successful)
        assertTrue(error.diagnostics.any { it.error && it.span?.path == "commonMain/Use.kt" })
    }

    @Test fun sourceAndBinarySelectTheSameGenericOverload() {
        val path = "commonMain/kotlin/collections/Folds.kt"
        val code = """package kotlin.collections
            |fun <X,R> Iterable<X>.fold(initial:R, operation:(R,X)->R):R {
            |    var result=initial
            |    for (x in this) result=operation(result,x)
            |    return result
            |}
        """.trimMargin()
        val input = ModuleInput("library", "jvm", listOf(Source(path, code)))
        assertFalse(K2Frontend().analyze(input, emptyList()).successful)
        val library = K2Frontend(settings = K2LibrarySettings(standardLibrary = true)).analyze(input, emptyList())
        assertTrue(library.successful, library.diagnostics.toString())
        val fn = library.functions.single()
        assertNotNull(fn.extensionReceiver)
        assertEquals(path, fn.origin.path)
        val user = input.copy(sources = listOf(Source("Use.kt",
            "fun f(xs:List<Int>) = xs.fold(0) { a,b -> a+b }")))
        val call = K2Frontend().analyze(user, emptyList()).calls.single { it.callable == "kotlin.collections.fold" }
        assertEquals(assertNotNull(fn.signature), call.signature)
        val overloaded = input.copy(sources = listOf(Source("Read.kt",
            "fun g(xs: List<Int>) = xs.firstOrNull() ?: xs.firstOrNull { it > 0 }")))
        val sites = K2Frontend().analyze(overloaded, emptyList()).calls.filter { it.callable == "kotlin.collections.firstOrNull" }
        assertEquals(2, sites.mapNotNull { it.signature }.distinct().size)
    }

    @Test fun smartCastDoesNotHideImplicitThisOrInventAConstructorReceiver() {
        val source = Source("Receivers.kt", """
            fun Iterable<Int>.test() = this is Collection<*> && isEmpty()
            fun ByteArray.allocate() = ByteArray(size)
        """.trimIndent())
        val r = K2Frontend().analyze(ModuleInput("app", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful)
        assertTrue(r.calls.single { it.callable?.endsWith(".isEmpty") == true }.implicitReceiver)
        assertFalse(r.calls.single { it.callable?.endsWith(".ByteArray") == true }.implicitReceiver)
    }

    @Test fun projectionsSurviveAnalysisAndSubstitution() {
        val input = ModuleInput("test", "jvm", listOf(Source("X.kt",
            "fun <T> copy(a: Array<out T>, b: Array<in T>) { b[0] = a[0] }")))
        val r = K2Frontend().analyze(input, emptyList())
        assertTrue(r.successful)
        val (out, into) = r.functions.single().parameters.map { (it as ClassType).arguments.single() as ProjectedType }
        assertEquals(ProjectionKind.OUT, out.kind)
        assertEquals(ProjectionKind.IN, into.kind)
        val value = ClassType(SymbolId("kotlin", "kotlin.Int"))
        val substitution = TypeSubstitution(mapOf((out.element as TypeParameter) to value))
        assertEquals(ProjectedType(ProjectionKind.IN, value), substitution.apply(into))
    }

    @Test fun inlineCallGraphAndLexicalReturnTargetsSurviveFir() {
        val code = """
            inline fun <reified T> choose(value: Any, crossinline a: () -> Int, noinline b: () -> Int,
                onMatch: (T) -> Int): Int = if (value is T) onMatch(value) else a() + b()
            fun helper(x: Int) = x
            fun outer(): Int = choose<Int>(1, { 0 }, { 0 }) { if (it > 0) return helper(it); return@choose 2 }
        """.trimIndent()
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(Source("I.kt", code))), emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        fun named(s: String) = r.functions.single { it.signature?.startsWith(s + "<") == true }
        val info = InlineInfo(reifiedParameters = listOf(0), noinlineParameters = listOf(2), crossinlineParameters = listOf(1))
        assertEquals(info, named("choose").inlineInfo)
        assertEquals(info, r.calls.single { it.callable == "choose" }.inlineInfo)
        val outer = named("outer").origin
        assertTrue(r.returns.any { it.target == outer })
        assertTrue(r.returns.any { exit -> r.functions.any { it.lambda && exit.target == it.origin } })
        val reach = dependencyClosure(listOf(outer), r.functionDependencies())
        assertEquals(setOf(outer, named("choose").origin, named("helper").origin), reach.included)
    }

    @Test fun dependencyClosureHandlesCyclesAndPlatformLeaves() {
        val graph = mapOf("left" to listOf("right"), "right" to listOf("left", "native"), "other" to emptyList())
        val r = dependencyClosure(listOf("left", "left"), graph)
        assertEquals(setOf("left", "right"), r.included)
        assertEquals(setOf("native"), r.external)
    }

    @Test fun jvmAliasesMatchCommonAndMixedLiteralsKeepTheirIntersection() {
        val source = Source("Types.kt", """
            fun max(xs: IntArray) = xs.maxWith(compareBy { it })
            fun mixed() = listOf(1, null, "abc")
        """.trimIndent())
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful)
        assertContains(r.calls.single { it.callable == "kotlin.collections.maxWith" }.signature!!, "kotlin.Comparator<")
        val published = r.functions.single { it.signature?.startsWith("mixed<") == true }.result as ClassType
        assertEquals(NullableType(ClassType(SymbolId("kotlin","kotlin.Any"))), published.arguments.single())
        val call = r.calls.single { it.callable == "kotlin.collections.listOf" }
        val element = (call.result as ClassType).arguments.single()
        assertTrue(((element as? NullableType)?.element ?: element) is Intersection)
    }

    @Test fun k2ChecksActualBodiesBeforeBindingOverloads() {
        val common = Source("common/Library.kt", "package sample\nexpect fun Int.step(n: Int): Int\nexpect fun Long.step(n: Int): Long")
        val platform = Source("platform/Impl.kt", "package sample\nactual fun Int.step(n: Int) = this + n\nactual fun Long.step(n: Int) = this + n")
        val frontend = K2Frontend(settings = K2LibrarySettings(commonSources = setOf(common.path)))
        fun run(body: Source) = frontend.analyze(ModuleInput("sample", "jvm", listOf(common, body)), emptyList())
        val ok = run(platform)
        assertTrue(ok.successful, ok.diagnostics.toString())
        assertEquals(2, ok.actualBindings().size)
        assertTrue(ok.actualBindings().all { it.implementation.path == platform.path && it.expectation.path == common.path })
        val wrong = run(platform.copy(text = platform.text.replace("this + n", "false")))
        assertFalse(wrong.successful)
        assertFailsWith<IllegalArgumentException> { wrong.actualBindings() }
        val missing = run(platform.copy(text = platform.text.substringBeforeLast("\n")))
        assertFalse(missing.successful)
        assertFailsWith<IllegalArgumentException> { missing.actualBindings() }
    }

    @Test fun definitelyNonNullTypesKeepTheirBinder() {
        val source = Source("Value.kt", "fun <T> present(x: T): T & Any = x!!")
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        val fn = r.functions.single()
        assertEquals(DefinitelyNotNull(fn.parameters.single()), fn.result)
    }

    @Test fun resolvedArgumentSlotsPreserveSourceOrderAndEmptyVarargs() {
        val source = Source("Args.kt", """
            fun <T> pack(prefix: Int = 1, vararg items: T, suffix: String = "", emit: (T) -> Unit) {}
            fun ordered(a: Int, b: Int) = a - b
            fun use(xs: Array<String>) {
                ordered(b = 1, a = 2)
                pack(2, "a", *xs, "b", suffix = "-") {}
                pack<String>(suffix = "!", prefix = 3) {}
                pack(items = xs) {}
            }
        """.trimIndent())
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        val calls = r.calls.filter { it.callable == "pack" }.sortedBy { it.use.start }.map { assertNotNull(it.arguments) }
        assertEquals(listOf(1, 0), r.calls.single { it.callable == "ordered" }.arguments?.slots)
        assertEquals(listOf(0, 1, 1, 1, 2, 3), calls[0].slots)
        assertEquals(1, calls[0].varargIndex)
        assertEquals("kotlin.String", (calls[0].elementType as ClassType).classifier.key)
        assertEquals(listOf(2, 0, 3), calls[1].slots)
        assertEquals(listOf(1, 3), calls[2].slots)
        assertEquals(listOf(0, 2), calls[2].omittedDefaults)
    }

    @Test fun capturedKeyRetainsGenericOwner() {
        val source = Source("Key.kt", """
            fun <K, M : MutableMap<in K, MutableList<Int>>> add(dest: M, key: K) {
                dest.getOrPut(key) { arrayListOf() }.add(7)
            }
        """.trimIndent())
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        val key = r.functions.single { it.signature?.startsWith("add<") == true }.parameters[1]
        val site = r.calls.single { it.callable == "kotlin.collections.getOrPut" }
        assertEquals(ProjectedType(ProjectionKind.IN, key), site.typeArguments.first())
    }

    @Test fun augmentedAssignmentKeepsTheResolvedMutableOverload() {
        val source = Source("Merge.kt", "fun <M: MutableMap<in Int, in String>> add(m: M) { m += 1 to \"x\" }")
        val r = K2Frontend().analyze(ModuleInput("test", "jvm", listOf(source)), emptyList())
        assertTrue(r.successful, r.diagnostics.toString())
        val site = r.calls.single { it.callable == "kotlin.collections.plusAssign" }
        assertContains(site.signature!!, "MutableMap")
        assertContains(site.signature!!, "kotlin.Pair")
    }

    @Test fun platformTypesRetainNullabilityBounds() {
        val source = Source("Platform.kt", "fun input() = java.lang.System.getProperty(\"version\")")
        val result = K2Frontend().analyze(ModuleInput("sample", "jvm", listOf(source)), emptyList())
        assertTrue(result.successful)
        val string = ClassType(SymbolId("kotlin", "kotlin.String"))
        val call = result.calls.single { it.callable?.endsWith(".getProperty") == true }
        assertEquals(FlexibleType(string, NullableType(string)), call.result)
    }

    @Test fun archiveIsVerifiedAndCannotEscapeItsLogicalRoot() {
        val file = Files.createTempFile("kmr-lib", ".jar").toFile()
        fun write(path: String): String {
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry(path))
                it.write("// 📚\nfun x()=42".encodeToByteArray())
                it.closeEntry()
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        }
        try {
            val hash = write("commonMain/nested/X.kt")
            val input = kotlinSources(file, hash, "commonMain").single()
            assertEquals("commonMain/nested/X.kt", input.path)
            assertEquals("// 📚\nfun x()=42", input.text)
            assertFailsWith<IllegalArgumentException> { kotlinSources(file, "0".repeat(64), "commonMain") }
            assertFailsWith<IllegalArgumentException> { kotlinSources(file, write("commonMain/../X.kt"), "commonMain") }
        } finally { file.delete() }
    }
}
