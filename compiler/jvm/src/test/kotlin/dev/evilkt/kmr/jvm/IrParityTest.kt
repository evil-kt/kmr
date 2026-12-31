@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source
import org.jetbrains.kotlin.cli.common.diagnosticsCollector
import org.jetbrains.kotlin.cli.common.messages.GroupingMessageCollector
import org.jetbrains.kotlin.cli.pipeline.ArgumentsPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmConfigurationPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFir2IrPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManager
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.*

class IrParityTest {
    // Use the stock disk-based compiler entry, independent of KMR's in-memory
    // session construction. Stop at the same point, before the first lowering.
    private fun reference(input: ModuleInput): String {
        val disposable = Disposer.newDisposable()
        try {
            val args = jvmArguments(input, K2LibrarySettings()).apply {
                freeArgs = input.sources.map { it.path }
                verifyIr = "error"
            }
            val messages = Messages(input.sources.associateBy { it.path })
            val collector = GroupingMessageCollector(messages, false, false)
            val performance = object : PerformanceManager(JvmPlatforms.defaultJvmPlatform, "Reference") {}
            val config = JvmConfigurationPipelinePhase.executePhase(
                ArgumentsPipelineArtifact(args, Services.EMPTY, disposable, collector, performance)
            )
            val frontend = assertNotNull(JvmFrontendPipelinePhase.executePhase(config))
            assertFalse(config.configuration.diagnosticsCollector.hasErrors || collector.hasErrors())
            val ir = assertNotNull(JvmFir2IrPipelinePhase.executePhase(frontend))
            assertFalse(config.configuration.diagnosticsCollector.hasErrors || collector.hasErrors())
            return ir.result.irModuleFragment.dump()
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun dump(input: ModuleInput, parser: K2IrParser): String {
        val results = mutableListOf<String>()
        val diagnostics = K2IrCompiler(parser).compile(input) { results += it.dump() }
        assertTrue(diagnostics.none { it.error }, "$parser: $diagnostics")
        return results.single()
    }

    @Test fun commandLineAndInMemoryFrontendsAgree() {
        val sources = listOf("Library.kt", "Use.kt").map {
            val file = File("examples/ir", it).canonicalFile
            Source(file.path, file.readText())
        }
        val input = ModuleInput("sample", "jvm", sources)
        val expected = reference(input)
        for (parser in K2IrParser.entries) assertEquals(expected, dump(input, parser), parser.name)
    }

    @Test fun publishedCommonCodeProducesIdenticalDumps() {
        val archive = File(System.getProperty("kmr.archive"))
        val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive.readBytes()))
        val sources = kmrSources(archive, sha, listOf(
            "analysis", "content", "expression", "flow", "incremental", "projection", "query", "editing"
        ))
        val input = ModuleInput("shared", "jvm", sources)
        val expected = dump(input, K2IrParser.LIGHT_TREE)
        val actual = dump(input, K2IrParser.MULTIPLATFORM)
        assertTrue(expected.isNotBlank())
        if (expected != actual) {
            val offset = expected.commonPrefixWith(actual).length
            fail("IR differs at $offset. LightTree: ${expected.drop(offset).take(200)}. KMP: ${actual.drop(offset).take(200)}")
        }
    }
}
