package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class IncrementalFrontendTest {
    private val use =
        Source(
            "Use.kt",
            """
            fun label(n: Int): String = "n=" + (offset(n) + other())
            val handle = ::other
            """
                .trimIndent())

    @Test
    fun selectiveBodyCheckRetainsCleanFactsAndMovesReferences() {
        val dir = createTempDirectory().toFile()
        try {
            val cache = dir.resolve("fir.json")
            val header = Source("Header.kt", "interface Marker { val id: String }")
            var version = ""
            fun compile(code: String): K2Incremental {
                val input = ModuleInput("test", "jvm", listOf(use, Source("Lib.kt", code)))
                val phase = K2Incremental(cache, cache, "v1$version")
                val actual = K2Frontend(phase).analyze(input, listOf(header))
                val reference = K2Frontend().analyze(input, listOf(header))
                assertTrue(actual.successful, actual.diagnostics.toString())
                assertEquals(reference, actual)
                return phase
            }
            val original = "fun offset(x: Int) = x + 1\nfun other() = 3"
            assertTrue(compile(original).reused.isEmpty())
            val changed = original.replace("+ 1", "+ 10000")
            assertEquals(setOf("Use.kt", "Header.kt"), compile(changed).reused)
            assertEquals(setOf("Use.kt", "Header.kt", "Lib.kt"), compile(changed).reused)
            val edit = compile(changed.replace("x: Int", "x: Int, y: Int = 0"))
            assertEquals(setOf("Header.kt"), edit.reused)
            assertEquals("top-level-signature", edit.reason)
            version = "other"
            assertTrue(compile(changed).reused.isEmpty())
            val prior = cache.readBytes()
            val invalid = changed.replace("10000", "absent")
            val input = ModuleInput("test", "jvm", listOf(use, Source("Lib.kt", invalid)))
            val error = K2Frontend(K2Incremental(cache, cache, "v1$version")).analyze(input, listOf(header))
            assertFalse(error.successful)
            assertTrue(error.diagnostics.any { it.error && it.span?.path == "Lib.kt" })
            assertContentEquals(prior, cache.readBytes())
            cache.writeText("{broken")
            assertEquals("invalid-cache", compile(changed).reason)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aliasesAndPotentialOverloadsAreCheckedOnSignatureEdits() {
        val dir = createTempDirectory().toFile()
        try {
            val file = dir.resolve("fir.json")
            fun run(source: String): K2Incremental {
                val input =
                    ModuleInput(
                        "books",
                        "jvm",
                        listOf(
                            Source("Shelf.kt", "package shelf\n" + source),
                            Source("Direct.kt", "package shelf\nfun direct() = lookup(2)"),
                            Source("Alias.kt", "import shelf.lookup as find\nfun display() = find(3)"),
                            Source("Other.kt", "fun unrelated() = 3")))
                val phase = K2Incremental(file, file, "test")
                val partial = K2Frontend(phase).analyze(input, emptyList())
                assertTrue(partial.successful, partial.diagnostics.toString())
                assertEquals(K2Frontend().analyze(input, emptyList()), partial)
                return phase
            }
            run("fun lookup(n: Int): Int = n")
            val edited = run("fun lookup(n: Int, step: Int = 2): Int = n * step")
            assertEquals(setOf("Other.kt"), edited.reused)
            val added = run("fun lookup(n: Int, step: Int = 2): Int = n * step\nclass Row")
            assertTrue(added.reused.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mergingWarningsKeepsFullCompilerOrder() {
        val dir = createTempDirectory().toFile()
        try {
            val file = dir.resolve("fir.json")
            for (value in listOf(7, 123)) {
                val input =
                    ModuleInput(
                        "warnings",
                        "jvm",
                        listOf(
                            Source("Old.kt", "@Deprecated(\"new API\") fun old() = 1"),
                            Source("A.kt", "fun first() = old()"),
                            Source("B.kt", "fun second() = old() + $value")))
                val cached = K2Frontend(K2Incremental(file, file, "test")).analyze(input, emptyList())
                assertTrue(cached.diagnostics.size >= 2, cached.diagnostics.toString())
                assertEquals(K2Frontend().analyze(input, emptyList()), cached)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveBodiesUseOnlyChangedFirAndKeepDiagnosticsAndDependencies() {
        val dir = createTempDirectory().toFile()
        try {
            K2LiveSession().use { live ->
                val file = dir.resolve("fir.json")
                val headers = listOf(Source("Header.kt", "interface Marker { val n: Int }"))
                fun edit(
                    body: String, last: String = "answer() + 1", name: String = "v1", ok: Boolean = true
                ): K2Incremental {
                    val input = ModuleInput("live", "jvm", listOf(
                        Source("Rules.kt", "fun answer() = $body\nfun next() = 1"),
                        Source("Label.kt", "fun show(): Int = $last"),
                        Source("Use.kt", "fun use(m: Marker) = next() + m.n")))
                    val phase = K2Incremental(file, file, name, live)
                    val actual = K2Frontend(phase).analyze(input, headers)
                    val full = K2Frontend().analyze(input, headers)
                    assertEquals(ok, actual.successful, actual.diagnostics.toString())
                    if (ok) assertEquals(full, actual)
                    else assertEquals(full.diagnostics.filter { it.error }, actual.diagnostics.filter { it.error })
                    return phase
                }
                assertEquals(0, edit("21").reusedFir)
                assertEquals(listOf("Rules.kt"), edit("2000").parsed)
                assertEquals(3, edit("30").reusedFir)
                val valid = file.readBytes()
                edit("absent", ok = false)
                edit("200L", ok = false)
                assertContentEquals(valid, file.readBytes())
                assertEquals(3, edit("31").reusedFir)
                assertEquals(2, edit("31", "answer() + 2").reusedFir)
                assertEquals(0, edit("31", name = "v2").reusedFir)
                file.writeText("corrupt")
                assertEquals(0, edit("4", name = "v2").reusedFir)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveSignatureEditsPropagateThroughInferredCallersAndAliases() {
        val dir = createTempDirectory().toFile()
        try {
            val file = dir.resolve("state")
            K2LiveSession().use { live ->
                fun edit(value: String, extra: String = "", end: String = "relay()"): K2Incremental {
                    val input = ModuleInput("live", "jvm", listOf(
                        Source("Leaf.kt", "package a\ninternal fun leaf($extra) = $value"),
                        Source("First.kt", "import a.leaf as aliased\nfun first() = aliased()"),
                        Source("Relay.kt", "fun relay() = first()"),
                        Source("End.kt", "fun end(): Number = $end"),
                        Source("Other.kt", "class Other")))
                    val phase = K2Incremental(file, file, "test", live)
                    val actual = K2Frontend(phase).analyze(input, emptyList())
                    val full = K2Frontend().analyze(input, emptyList())
                    assertTrue(actual.successful, actual.diagnostics.toString())
                    assertEquals(full, actual)
                    return phase
                }
                edit("2")
                val changed = edit("3L")
                assertEquals(setOf("Other.kt"), changed.reused)
                assertEquals(1, changed.reusedFir)
                assertEquals("top-level-signature", changed.reason)
                edit("4L", end = "relay() + 1")
                edit("2", end = "relay() + 1")
                edit("2", "offset: Int = 4")
                edit("3")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun currentModuleInternalOverloadWinsAgainstPublicWidening() {
        val dir = createTempDirectory().toFile()
        try {
            K2LiveSession().use { session ->
                val file = dir.resolve("state")
                for (n in 1..2) {
                    val input = ModuleInput("same", "jvm", listOf(
                        Source("Helper.kt", "internal fun pick(n: Int) = 1\nfun pick(n: Number) = 2"),
                        Source("Caller.kt", "fun caller() = pick($n)")))
                    val phase = K2Incremental(file, file, "test", session)
                    val actual = K2Frontend(phase).analyze(input, emptyList())
                    assertEquals(K2Frontend().analyze(input, emptyList()), actual)
                    if (n == 2) assertEquals(1, phase.reusedFir)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveInferenceDoesNotUseOldTypesToDisguiseRecursion() {
        val dir = createTempDirectory().toFile()
        try {
            K2LiveSession().use { session ->
                val file = dir.resolve("state")
                fun edit(expr: String): FrontendResult {
                    val input = ModuleInput("cycles", "jvm", listOf(
                        Source("Leaf.kt", "fun leaf() = $expr"), Source("Caller.kt", "fun caller() = leaf()")))
                    val cache = K2Incremental(file, file, "test", session)
                    return K2Frontend(cache).analyze(input, emptyList())
                }
                assertTrue(edit("42").successful)
                assertFalse(edit("caller()").successful)
                assertTrue(edit("21").successful)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun recursionThroughAnUnchangedSiblingCannotReuseItsInferredResult() {
        val dir = createTempDirectory().toFile()
        try {
            K2LiveSession().use { session ->
                val file = dir.resolve("state")
                fun edit(expr: String): FrontendResult {
                    val input = ModuleInput("siblings", "jvm", listOf(
                        Source("Leaf.kt", "fun leaf() = $expr\nfun side() = caller()"),
                        Source("Caller.kt", "fun caller() = leaf()")))
                    val cache = K2Incremental(file, file, "test", session)
                    return K2Frontend(cache).analyze(input, emptyList())
                }
                assertTrue(edit("1").successful)
                assertFalse(edit("side()").successful)
                assertTrue(edit("2").successful)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun inferredReturnTypeChangeInvalidatesCallers() {
        val dir = createTempDirectory().toFile()
        try {
            val file = dir.resolve("fir.json")
            fun run(value: String): FrontendResult {
                val input =
                    ModuleInput(
                        "infer",
                        "jvm",
                        listOf(
                            Source("Value.kt", "fun value() = $value"), Source("Use.kt", "fun read(): Int = value()")))
                return K2Frontend(K2Incremental(file, file, "v1")).analyze(input, emptyList())
            }
            assertTrue(run("1").successful)
            val error = run("1L")
            assertFalse(error.successful)
            assertTrue(error.diagnostics.any { it.error && it.span?.path == "Use.kt" })
        } finally {
            dir.deleteRecursively()
        }
    }
}
