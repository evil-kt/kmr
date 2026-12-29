package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LookupTest {
    @Test fun invalidPayloadVersionRebuildsAndBodyEditsMoveUseSites() {
        val dir = createTempDirectory().toFile()
        val cache = dir.resolve("bindings.json")
        val codec = PayloadCodec("runtime.test", 1) { it.getValue("owner") }
        val provider = ProjectionProvider { module, headers, facts ->
            val entries = mutableListOf<ExternalBinding>()
            facts.forEachHeader(headers) { _, _, declaration, span ->
                val id = ExternalId("jvm", "default", LinkName(module.name, "library", emptyList(), "fn", declaration.name))
                entries += ExternalBinding(BindingId(id, "direct"), declaration.name, span,
                    DeclarationOrigin("Lookup"), codec.payload(mapOf("owner" to "A")))
            }
            ExternalSnapshot.link(facts, entries)
        }
        try {
            fun analyze(padding: String = ""): K2Incremental {
                val input = ModuleInput("test", "jvm", listOf(Source("Use.kt", "fun test() = $padding"+"lookup()")))
                val phase = K2Incremental(cache, cache, "same", projections = provider, payloads = PayloadRegistry(codec))
                val facts = K2Frontend(phase).analyze(input, listOf(Source("Header.kt", "external fun lookup(): Int")))
                assertTrue(facts.successful)
                assertEquals(input.sources.single().text.indexOf("lookup"), facts.external.uses.single().use.start)
                return phase
            }
            assertFalse(analyze().reusedBindings)
            assertTrue(analyze().reusedBindings)
            val data = com.google.gson.JsonParser.parseString(cache.readText()).asJsonObject
            data["external"].asJsonObject["bindings"].asJsonArray[0].asJsonObject["payload"].asJsonObject.addProperty("version", 100)
            cache.writeText(data.toString())
            assertEquals("invalid-bindings", analyze().reason)
            assertTrue(analyze().reusedBindings)
            assertFalse(analyze("  ").reusedBindings)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun previouslyLosingOverloadAndNegativeScopesSurviveDiskReuse() {
        val dir = createTempDirectory().toFile()
        try {
            val cache = dir.resolve("cache")
            fun run(type: String, variant: String = "vm"): K2Incremental {
                val input = ModuleInput("m", "jvm", listOf(
                    Source("Use.kt", "package demo\nimport ext.*\nfun run() = pick(1)"),
                    Source("Root.kt", "package demo\nfun other() = 42"),
                    Source("Lib.kt", "package ext\nfun pick(n: Number) = 0\nfun pick(n: $type) = true")),
                    environment = TargetEnvironment(variant))
                val phase = K2Incremental(cache, cache, "env")
                val actual = K2Frontend(phase).analyze(input, emptyList())
                assertTrue(actual.successful, actual.diagnostics.toString())
                assertEquals(K2Frontend().analyze(input, emptyList()), actual)
                return phase
            }
            val queries = run("String").lookups.getValue("Use.kt")
            assertContains(queries, LookupName("ext", "pick"))
            assertContains(queries, LookupName("demo", "pick"))
            assertEquals(queries, run("String").lookups.getValue("Use.kt"))
            assertEquals(setOf("Root.kt"), run("Int").reused)
            assertEquals("environment", run("Int", "js").reason)
        } finally {
            dir.deleteRecursively()
        }
    }
}
