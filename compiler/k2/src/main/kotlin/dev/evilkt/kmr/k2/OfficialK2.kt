package dev.evilkt.kmr.k2

import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source
import dev.evilkt.kmr.compiler.Span
import org.jetbrains.kotlin.KtInMemoryTextSourceFile
import org.jetbrains.kotlin.KtSourceFile
import org.jetbrains.kotlin.cli.common.SessionWithSources
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.pipeline.AllModulesFrontendOutput
import org.jetbrains.kotlin.fir.pipeline.SingleModuleFrontendOutput
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/** Logical paths identify snapshots. The compiler name may also identify a
 * physical source for a debugger. Never reread that path during analysis. */
class K2Inputs(
    input: ModuleInput, headers: List<Source>, libraries: List<Source> = emptyList(),
    name: (Source) -> String = { it.path },
) {
    private val sources = libraries + headers + input.sources
    private val names = sources.map(name)
    private val named = names.zip(sources).toMap()
    private val users = names.takeLast(input.sources.size)
    private val userNames = users.toSet()
    private val exposed = names.drop(libraries.size).toSet()

    init {
        require(named.size == sources.size && sources.distinctBy { it.path }.size == sources.size) {
            "Duplicate source name in ${input.name}"
        }
    }

    val files: List<KtSourceFile> = names.map { path ->
        KtInMemoryTextSourceFile(path.substringAfterLast('/'), path, named.getValue(path).text)
    }

    fun source(name: String) = named.getValue(name)
    fun isUser(file: FirFile) = file.sourceFile?.path in userNames
    fun logicalPath(file: FirFile): String? =
        file.sourceFile?.path?.takeIf { it in exposed }?.let { named.getValue(it).path }

    fun userFiles(module: IrModuleFragment): List<IrFile> {
        val byName = module.files.associateBy { it.fileEntry.name }
        return users.map { checkNotNull(byName[it]) { "Missing IR file for $it" } }
    }

    /** Convert a 1-based source position to a zero-based logical UTF-16 span. */
    fun span(name: String?, line: Int, column: Int): Span? {
        val source = named[name] ?: return null
        if (line < 1 || column < 1) return null
        var start = 0
        repeat(line - 1) {
            val eol = source.text.indexOf('\n', start)
            if (eol < 0) return null
            start = eol + 1
        }
        val end = source.text.indexOf('\n', start).let { if (it < 0) source.text.length else it }
        val offset = start + column - 1
        if (offset !in start..end) return null
        return Span(source.path, offset, minOf(offset + 1, end))
    }
}

enum class PlatformChecks { BEFORE_IR, AFTER_IR }

/**
 * One official K2 attempt. The platform supplies sessions and conversion.
 * Capture resolved FIR even for a bad edit, before any conversion mutates it.
 * Raw parsing failures may stop earlier by returning null from [resolve].
 */
object OfficialK2 {
    fun <I : Any> run(
        sessions: List<SessionWithSources<KtSourceFile>>,
        checks: PlatformChecks,
        resolve: (SessionWithSources<KtSourceFile>) -> SingleModuleFrontendOutput?,
        checkPlatform: (List<SingleModuleFrontendOutput>) -> Unit,
        failed: () -> Boolean,
        resolved: (List<FirFile>) -> Unit,
        convert: (AllModulesFrontendOutput) -> I?,
    ): I? {
        val outputs = sessions.map { resolve(it) ?: return null }
        if (checks == PlatformChecks.BEFORE_IR) checkPlatform(outputs)
        resolved(outputs.flatMap { it.fir })
        if (failed()) return null
        val ir = try {
            convert(AllModulesFrontendOutput(outputs))
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            if (checks == PlatformChecks.AFTER_IR) {
                checkPlatform(outputs)
                if (failed()) return null
            }
            throw e
        }
        if (checks == PlatformChecks.AFTER_IR) checkPlatform(outputs)
        return ir.takeUnless { failed() }
    }
}
