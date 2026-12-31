package dev.evilkt.kmr.jvm

import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.*
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import kotlin.test.*

class KmrSourcesTest {
    private val archive = File(System.getProperty("kmr.archive"))
    private val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive.readBytes()))
    private fun select(vararg modules: String) = kmrSources(archive, sha, modules.toList())

    @Test fun publishedSourcesAreCompleteAndCommonOnly() {
        ZipFile(archive).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("kmr-sources.json")).reader().use {
                JsonParser.parseReader(it).asJsonObject
            }
            val modules = manifest.getAsJsonObject("fragments").keySet()
            val sources = kmrSources(archive, sha, modules)
            val files = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList()
            assertEquals((sources.map { it.path } + listOf("LICENSE", "kmr-sources.json")).sorted(), files.sorted())
            assertTrue(sources.none { Regex("""(?m)^\s*actual\s+fun\b""").containsMatchIn(it.text) })
            assertEquals(1, sources.count { it.text.contains("expect fun <T> withMonitor") })
        }
    }

    @Test fun selectionIsTransitiveDeterministicAndDoesNotPullInSessions() {
        val sources = select("editing", "lookup", "projection", "editing")
        assertEquals(select("projection", "lookup", "editing"), sources)
        assertEquals(setOf("editing", "symbols", "lookup", "projection", "model", "type"),
            sources.map { it.path.substringBefore('/') }.toSet())
        assertEquals(sources.size, sources.distinctBy { it.path }.size)
        assertEquals(setOf("workspace", "publication", "sync"),
            select("workspace").map { it.path.substringBefore('/') }.toSet())
        assertFailsWith<IllegalArgumentException> { select() }
        assertFailsWith<IllegalArgumentException> { select("type", "unknown") }
        assertFailsWith<IllegalArgumentException> { kmrSources(archive, "0".repeat(64), listOf("type")) }
    }

    @Test fun downstreamSuppliesTheOnlyActual() {
        val common = select("publication")
        val frontend = K2Frontend(settings = K2LibrarySettings(commonSources = common.mapTo(hashSetOf()) { it.path }))
        fun analyze(body: String) = frontend.analyze(ModuleInput("consumer", "jvm",
            common + Source("host/Host.kt", "package dev.evilkt.kmr.compiler\n$body")), emptyList())
        val missing = analyze("class Host")
        assertTrue(missing.diagnostics.any { it.code == "NO_ACTUAL_FOR_EXPECT" }, missing.diagnostics.toString())
        val result = analyze("actual fun <T> withMonitor(owner: Any, action: () -> T): T = synchronized(owner, action)")
        assertTrue(result.successful, result.diagnostics.toString())
        val binding = result.actualBindings().single()
        assertTrue(binding.expectation.path.startsWith("sync/"))
        assertEquals("host/Host.kt", binding.implementation.path)
    }
}
