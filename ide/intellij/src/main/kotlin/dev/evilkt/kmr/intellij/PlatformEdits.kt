package dev.evilkt.kmr.intellij

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.ui.Messages
import dev.evilkt.kmr.compiler.ExternalSnapshot
import dev.evilkt.kmr.compiler.Span as SourceSpan
import dev.evilkt.kmr.ide.*

/** Only redirect to physical files explicitly tracked by the host. */
internal fun Report.origins(input: Snapshot) = external?.bindings.orEmpty().mapNotNull { item ->
    val token = item.origin.location ?: return@mapNotNull null
    val source = input.inputs[token.path] ?: return@mapNotNull null
    if (!source.document.text.startsWith(item.origin.spelling, token.start)) return@mapNotNull null
    val header = item.header
    SourceOrigin(Span(header.path, header.start, header.end), java.io.File(source.file.path), token.start,
        item.origin.spelling)
}

/** Platform spelling rules are applied only after selecting a unique native declaration. */
internal object PlatformEdits {
    private fun String.lowerFirst() = replaceFirstChar { it.lowercaseChar() }
    private val rule = SpellingRule { use, next ->
        val old = use.id.declaration.name.substringAfterLast('.')
        when {
            use.form == EditForm.ALIAS -> null
            use.spelling == old -> next
            use.id.target == "kgo" && use.spelling in listOf(old.lowerFirst(), old.lowerFirst() + "OrThrow",
                old.lowerFirst() + "Result") -> next.lowerFirst() + use.spelling.removePrefix(old.lowerFirst())
            else -> error("Cannot safely rename this projected spelling")
        }
    }

    fun plan(snapshot: ExternalSnapshot, documents: Map<String, DocumentVersion>, path: String, offset: Int,
             next: String): EditPreview {
        require(next.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) &&
            next !in setOf("val", "var", "class", "fun", "return", "object", "interface", "when", "if", "else",
                "true", "false", "null", "this", "super", "as", "is", "in", "package", "import", "for", "while"))
        val selected = requireNotNull(snapshot.bindingAt(path, offset)) { "Select one resolved external reference" }
        val id = selected.id.source
        val declaration = id.declaration
        require(id.target in setOf("kgo", "kdart", "kjs"))
        require(next != selected.origin.spelling && (id.target != "kgo" || next.first().isUpperCase())) {
            "Use a new, exported declaration name"
        }
        require(snapshot.bindings.none { it.id.source != id &&
            it.id.source.declaration.namespace == declaration.namespace &&
            it.id.source.declaration.owners == declaration.owners && it.origin.spelling == next }) {
            "Name already exists in the target scope"
        }
        val definitions = snapshot.entries(id)
        val origin = requireNotNull(definitions.map { it.origin }.distinct().singleOrNull()) { "Ambiguous origin" }
        val location = requireNotNull(origin.location) { "No editable origin" }
        require(snapshot.bindings.none { it.origin.location == location && it.id.source != id }) { "Ambiguous source" }
        val uses = mutableListOf(Usage(id, location, origin.spelling))
        for (ref in snapshot.uses.filter { it.binding.source == id }) {
            val entry = definitions.single { it.id == ref.binding }
            val source = documents.getValue(ref.use.path).text
            val written = source.substring(ref.use.start, ref.use.end)
            if (written == entry.name) uses += Usage(id, ref.use, written)
            else {
                val pattern = Regex("""(?m)^[ \t]*import\s+[\w.`]+\.${Regex.escape(entry.name)}\s+as\s+${Regex.escape(written)}\s*$""")
                require(pattern.findAll(source).singleOrNull() != null) { "Unknown or ambiguous alias" }
                uses += Usage(id, ref.use, written, EditForm.ALIAS)
            }
        }
        // Import selectors need updating even when FIR reports only the aliased call.
        for ((file, doc) in documents) if (file.endsWith(".kt")) {
            for (entry in definitions) {
                val ranges = Regex("""(?m)^[ \t]*import\s+[\w.`]+\.([A-Za-z_]\w*)(?=\s|$)""")
                    .findAll(doc.text).map { it.groups[1]!! }.filter { it.value == entry.name }.toList()
                if (ranges.isEmpty()) continue
                require(ranges.size == 1 && snapshot.bindings.none { it.name == entry.name && it.id.source != id }) {
                    "Ambiguous import"
                }
                val r = ranges.single().range
                uses += Usage(id, SourceSpan(file, r.first, r.last + 1), entry.name)
            }
        }
        require(uses.none { u -> snapshot.uses.any { it.use == u.range && it.binding.source != id } }) {
            "Ambiguous reference"
        }
        return SourceLinks(uses).preview(path, offset, next, documents, rule)
    }
}

/** A single IntelliJ command and undo group spans the entire preview. */
class RenameExternal : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(CommonDataKeys.EDITOR) != null &&
            e.getData(CommonDataKeys.VIRTUAL_FILE)?.extension == "kt"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val active = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val offset = e.getData(CommonDataKeys.EDITOR)?.caretModel?.offset ?: return
        val service = project.getService(ChecksService::class.java)
        try {
            val (path, model) = requireNotNull(service.current(active)) { "Analyze this environment first" }
            require(model.report.diagnostics.none { it.error }) { "Resolve errors before renaming" }
            val external = requireNotNull(model.report.external)
            val at = requireNotNull(external.bindingAt(path, offset)) { "No unique external reference" }
            val next = Messages.showInputDialog(project, "New source name for ${at.origin.spelling}",
                "Rename External Declaration", null) ?: return
            val inputs = model.input.inputs
            val docs = inputs.mapValues { DocumentVersion(it.value.document.modificationStamp, it.value.document.text) }
            val preview = PlatformEdits.plan(external, docs, path, offset, next)
            val lines = preview.edits.joinToString("\n") {
                "${it.range.path}  @${it.range.start}   ${it.expected} → ${it.replacement}"
            }
            if (Messages.showOkCancelDialog(project, lines, "Preview Edits in This Module",
                    "Apply", "Cancel", null) != Messages.OK) return
            val affected = preview.changes.keys.map { inputs.getValue(it) }
            require(affected.all { it.file.isWritable && it.document.isWritable }) { "Read-only source" }
            WorkspaceEdits.apply(project, inputs.mapValues { it.value.document }, preview.changes) {
                check(service.current(active)?.second === model) { "Analysis expired" }
                preview.verify { p -> inputs[p]?.document?.let { DocumentVersion(it.modificationStamp, it.text) } }
            }
        } catch (error: IllegalArgumentException) {
            Messages.showErrorDialog(project, error.message ?: "No editable source", "KMR")
        } catch (error: IllegalStateException) {
            Messages.showErrorDialog(project, error.message ?: "Invalid edit", "KMR")
        }
    }
}

/** Shared command for applications with their own language-specific preview UI. */
object WorkspaceEdits {
    fun apply(project: com.intellij.openapi.project.Project,
              documents: Map<String, com.intellij.openapi.editor.Document>,
              changes: Map<String, String>, verify: () -> Unit) {
        WriteCommandAction.writeCommandAction(project).withName("Rename external declaration")
            .withGlobalUndo()
            .withUndoConfirmationPolicy(com.intellij.openapi.command.UndoConfirmationPolicy.DO_NOT_REQUEST_CONFIRMATION)
            .run<RuntimeException> {
                verify()
                val affected = changes.keys.associateWith { documents.getValue(it) }
                require(affected.values.distinct().size == affected.size && affected.values.all { it.isWritable })
                val before = affected.mapValues { it.value.text }
                val changed = mutableListOf<String>()
                try {
                    for ((file, text) in changes) {
                        changed.add(file)
                        affected.getValue(file).setText(text)
                    }
                } catch (failure: Throwable) {
                    for (file in changed.asReversed()) affected.getValue(file).setText(before.getValue(file))
                    throw failure
                }
            }
    }
}
