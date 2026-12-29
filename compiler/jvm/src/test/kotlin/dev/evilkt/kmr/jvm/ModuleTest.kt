package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import java.io.File
import kotlin.test.*

class ModuleTest {
    private val platforms = installedPlatforms()
    private val frontend = Frontend(platforms, K2Frontend())

    private fun sample(name: String) = loadModule(File("examples/$name/kmr.json"))

    @Test fun serviceLoaderFindsTheIndependentDartJar() {
        assertEquals(setOf("jvm", "kjs", "kgo", "kdart"), platforms.ids)
        val model = frontend.analyze(sample("kdart"))
        assertTrue(model.result.successful, model.result.diagnostics.toString())
        val results = model.report().declarations.associate { it.name to it.type }
        assertEquals("kotlin.String?", results["findTitle"])
        assertEquals("kotlin.String", results["read"])
        assertEquals("kotlin.Boolean", results["checkCode"])
    }

    @Test fun kjsHintsResolveAndRejectWrongArgumentsInAnUnsavedDocument() {
        val input = sample("kjs")
        val model = frontend.analyze(input)
        assertTrue(model.result.successful, model.result.diagnostics.toString())
        val report = model.report()
        val scope = ResolutionContext(model.result.files.single { it.id == "Main.kt" })
        val lookup = Lookup(NameQuery("greet"), context = scope)
        val text = ClassType(SymbolId("kotlin", "kotlin.String"))
        val binding = assertIs<Resolution.Selected>(model.types.resolve(lookup, listOf(Argument(text)))).binding
        assertEquals("hello", binding.declaration.name)
        assertEquals("greet", binding.name)
        assertTrue(model.result.origins.getValue(binding.declaration.id).path.startsWith("bindings/"))
        assertEquals(listOf("title"), report.declarations.single { it.name == "selected" }.members)
        assertEquals("kotlin.Double", report.declarations.single { it.name == "total" }.type)
        val edited = loadModule(File("examples/kjs/kmr.json"),
            mapOf("Main.kt" to input.sources.single().text.replace("21.0", "false")))
        val failure = frontend.analyze(edited)
        assertTrue(failure.result.diagnostics.any { it.error && it.span?.path == "Main.kt" })
        assertEquals(input, sample("kjs"))
    }

    @Test fun goBindingImportsAreResolvedByFir() {
        val model = frontend.analyze(sample("kgo"))
        assertTrue(model.result.successful, model.result.diagnostics.toString())
        assertEquals("kotlin.String", model.report().declarations.single { it.name == "message" }.type)
        assertTrue(model.result.references.any {
            it.use.path == "Main.kt" && it.target.path.endsWith("/greeting.kt")
        })
    }

    @Test fun preservesGenericOwnersAndInferenceAcrossSourceFiles() {
        val base = Source("a/Source.kt", "package a\nopen class Box<T>(val value:T)")
        val sub = Source("b/Source.kt", "package b\nclass Page<E>(x: List<E>): a.Box<List<E>>(x)\nfun page() = Page(listOf(1))")
        val model = frontend.analyze(ModuleInput("app", "jvm", listOf(base, sub)))
        assertTrue(model.result.successful, model.result.diagnostics.toString())
        val page = model.result.files.single { it.id == sub.path }.declarations.filterIsInstance<FunctionDeclaration>().single()
        val value = model.types.memberScope(page.result).lookup("value").single()
        assertEquals(ClassType(SymbolId("kotlin", "kotlin.collections.List"),
            listOf(ClassType(SymbolId("kotlin", "kotlin.Int")))), value.resultType)
        assertEquals(base.path, model.result.origins[value.declaration.id]?.path)
    }

    @Test fun unsupportedBindingsFailExplicitly() {
        val js = sample("kjs")
        val wrong = js.bindings.single().let { it.copy(text = it.text.replace("): string", "): unknown")) }
        assertFails { platforms["kjs"].prepare(js.copy(bindings = listOf(wrong))) }
        assertFails { platforms["kgo"].prepare(js.copy(bindings = listOf(Source("bad.json", """{"go/../x.kt":""}""")))) }
        val dart = sample("kdart")
        assertFails { platforms["kdart"].prepare(dart.copy(bindings = listOf(Source("x.dart", "class X {}")))) }
    }

    @Test fun doNotExposePrivateMembersOrSettersToOtherFiles() {
        val source = Source("Secrets.kt", """
            private fun hidden() = 1
            class Item(private val key: String) {
                var title: String = key
                    private set
            }
        """.trimIndent())
        val model = frontend.analyze(ModuleInput("app", "jvm", listOf(source)))
        assertTrue(model.result.successful, model.result.diagnostics.toString())
        val file = model.result.files.single()
        assertEquals(listOf("Item"), file.exports.map { it.name })
        val members = model.types.memberScope(ClassType(SymbolId("app", "Item")))
        assertTrue(members.lookup("key").isEmpty())
        assertNull(members.lookup("title").single().writeType)
    }
}
