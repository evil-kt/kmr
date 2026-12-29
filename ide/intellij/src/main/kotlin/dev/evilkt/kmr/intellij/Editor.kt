package dev.evilkt.kmr.intellij

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lang.annotation.*
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.psi.*

private fun PsiFile.snapshot(): Pair<String, Published>? {
    val file = originalFile.virtualFile ?: return null
    return project.getService(ChecksService::class.java).current(file)
}

class Checks : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val file = element as? PsiFile ?: return
        val (path, model) = file.snapshot() ?: return
        for (d in model.report.diagnostics) {
            val span = d.span ?: continue
            if (span.path != path || span.start !in 0 until file.textLength) continue
            val level = if (d.error) HighlightSeverity.ERROR else HighlightSeverity.WARNING
            holder.newAnnotation(level, d.message).range(TextRange(span.start, span.end)).create()
        }
    }
}

class Navigation : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val file = sourceElement?.containingFile ?: return null
        val (path, model) = file.snapshot() ?: return null
        val binding = model.report.external?.bindingAt(path, offset)
        val origin = binding?.origin
        val token = origin?.location
        if (token != null) {
            val tracked = model.input.inputs[token.path] ?: return null
            if (!tracked.current() || !tracked.document.text.startsWith(origin.spelling, token.start)) return null
            val targetPsi = PsiManager.getInstance(file.project).findFile(tracked.file) ?: return null
            return arrayOf(OriginElement(targetPsi, origin.spelling, token.start))
        }
        val target = model.report.references.singleOrNull {
            it.use.path == path && offset in it.use.start until it.use.end
        }?.target ?: return null
        if (target.path !in model.input.edits) return null
        val destination = model.input.inputs[target.path]?.file ?: return null
        val psi = PsiManager.getInstance(file.project).findFile(destination) ?: return null
        val leaf = psi.findElementAt(target.start) ?: return null
        val declaration = generateSequence(leaf) { it.parent }.filterIsInstance<PsiNamedElement>().firstOrNull()
        return arrayOf(declaration ?: leaf)
    }
}

/** Offer members only for a receiver resolved to a unique declaration by FIR. */
class Members : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile
        val (path, model) = file.snapshot() ?: return
        val before = file.text.take(parameters.offset)
        val dot = before.indexOfLast { it == '.' }
        if (dot < 0 || before.substring(dot + 1).any { !it.isLetterOrDigit() && it != '_' }) return
        model.report.membersAt(path, before, dot).forEach { name ->
            result.addElement(LookupElementBuilder.create(name).withTypeText("KMR"))
        }
    }
}
