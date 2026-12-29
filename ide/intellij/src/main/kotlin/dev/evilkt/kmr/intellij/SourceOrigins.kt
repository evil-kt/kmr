package dev.evilkt.kmr.intellij

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.FakePsiElement
import java.io.File

/** UTF-16 spans in generated declarations mapped to the real platform source. */
data class SourceOrigin(val declaration: Span, val file: File, val offset: Int, val name: String)
data class IncomingReference(
    val source: File, val start: Int, val target: File, val declaration: Span,
    val name: String, val declarationName: String = name
)

@Service(Service.Level.PROJECT)
class SourceOrigins {
    private data class Entry(
        val span: Span, val physical: VirtualFile, val offset: Int, val name: String, val stamp: Long
    )
    private data class Incoming(val link: IncomingReference, val source: VirtualFile, val target: VirtualFile,
                                val sourceStamp: Long, val targetStamp: Long)
    private data class Slice(val entries: Map<String, List<Entry>>, val reverse: Map<String, List<Incoming>>)
    @Volatile private var slices = emptyMap<String, Slice>()

    /** Replace only this module's active environment. Both directions become visible together. */
    fun publish(root: File, origins: List<SourceOrigin>, incoming: List<IncomingReference> = emptyList(),
                environment: String = root.canonicalPath, current: () -> Boolean = { true }) {
        val fs = LocalFileSystem.getInstance()
        val sources = (origins.map { it.file } + incoming.flatMap { listOf(it.source, it.target) })
            .distinct().associateWith { fs.refreshAndFindFileByIoFile(it) }
        val entries = origins.mapNotNull { origin ->
            val file = sources[origin.file] ?: return@mapNotNull null
            Entry(origin.declaration, file, origin.offset, origin.name, file.modificationStamp)
        }.distinct().groupBy { root.resolve(it.span.path).canonicalFile.invariantSeparatorsPath }
        val reverse = incoming.distinct().mapNotNull { link ->
            val from = sources[link.source] ?: return@mapNotNull null
            val to = sources[link.target] ?: return@mapNotNull null
            Incoming(link, from, to, from.modificationStamp, to.modificationStamp)
        }.groupBy { it.source.path }
        synchronized(this) {
            if (current()) slices = slices + (environment to Slice(entries, reverse))
        }
    }

    @Synchronized fun remove(environment: String) { slices = slices - environment }

    private fun fresh(file: VirtualFile, stamp: Long): Boolean {
        if (!file.isValid || file.modificationStamp != stamp) return false
        val files = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        return files.getCachedDocument(file)?.let { !files.isDocumentUnsaved(it) } != false
    }

    fun incoming(file: PsiFile, offset: Int): PsiElement? {
        val path = file.virtualFile?.path ?: return null
        val hit = slices.values.flatMap { it.reverse[path].orEmpty() }.distinct().singleOrNull {
            offset in it.link.start until it.link.start + it.link.name.length
        } ?: return null
        val link = hit.link
        if (!fresh(hit.source, hit.sourceStamp) || !fresh(hit.target, hit.targetStamp) ||
            !file.text.startsWith(link.name, link.start)) return null
        val destination = PsiManager.getInstance(file.project).findFile(hit.target) ?: return null
        val first = destination.findElementAt(link.declaration.start) ?: return null
        return generateSequence(first) { it.parent }
            .filterIsInstance<com.intellij.psi.PsiNamedElement>()
            .firstOrNull { it.name == link.declarationName && it.textRange.startOffset == link.declaration.start &&
                it.textRange.endOffset == link.declaration.end }
    }

    fun redirect(element: PsiElement): PsiElement? {
        val index = slices.values
        if (index.isEmpty() || DumbService.isDumb(element.project)) return null
        val file = element.containingFile ?: return null
        val own = index.any { file.virtualFile?.path in it.entries }
        // Resolve the live reference through the host, so edits above it,
        // import aliases, local shadowing and overloads follow K2.
        val declaration = if (own) element else {
            val reference = file.findReferenceAt(element.textOffset) ?: return null
            reference.resolve() ?: return null
        }
        val generated = declaration.containingFile?.virtualFile?.path ?: return null
        val at = declaration.textOffset
        val candidates = index.flatMap { it.entries[generated].orEmpty() }.distinct()
            .filter { at in it.span.start until it.span.end }
        val size = candidates.minOfOrNull { it.span.end - it.span.start } ?: return null
        val entry = candidates.singleOrNull { it.span.end - it.span.start == size } ?: return null
        if (!fresh(entry.physical, entry.stamp)) return null
        val dest = PsiManager.getInstance(element.project).findFile(entry.physical) ?: return null
        if (entry.offset !in 0 until dest.textLength ||
            !dest.text.startsWith(entry.name, entry.offset)) return null
        return OriginElement(dest, entry.name, entry.offset)
    }
}

internal class OriginElement(private val file: PsiFile, private val symbol: String, private val start: Int) :
    FakePsiElement() {
    override fun getParent(): PsiElement = file
    override fun getContainingFile(): PsiFile = file
    override fun getName() = symbol
    override fun getTextOffset() = start
    override fun getTextRange() = TextRange.from(start, symbol.length)
    override fun canNavigate() = file.isValid
    override fun canNavigateToSource() = canNavigate()
    override fun navigate(requestFocus: Boolean) =
        OpenFileDescriptor(file.project, file.virtualFile, start).navigate(requestFocus)
}

class PlatformNavigation : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val source = sourceElement ?: return null
        val origins = source.project.getService(SourceOrigins::class.java)
        val dest = if (source.language.id == "kotlin") origins.redirect(source)
            else origins.incoming(source.containingFile ?: return null, offset)
        if (dest == null) return null
        return arrayOf(dest)
    }
}
