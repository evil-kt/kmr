package dev.evilkt.kmr.ide

import dev.evilkt.kmr.compiler.*

/** Canonical roots and the full target variant identify a workspace, not the editor tab. */
data class EnvironmentId(val root: String, val module: String, val target: String, val variant: String) {
    init { require(listOf(root, module, target, variant).none(String::isBlank)) }
}
class AnalysisTicket internal constructor(val id: EnvironmentId, val revision: Long, val documents: Set<String>)

/**
 * Multiple independent roots may remain active. Environments sharing a document are
 * mutually exclusive. Switching invalidates outstanding work even when switching back.
 */
class Workspace<T : Any> {
    private var serial = 0L
    private val current = mutableMapOf<EnvironmentId, AnalysisTicket>()
    private val active = mutableMapOf<String, EnvironmentId>()
    private class Stream<T : Any> {
        val history = Publications<T, T>()
        var revision = 0L
    }
    private val streams = mutableMapOf<EnvironmentId, Stream<T>>()

    @Synchronized fun begin(id: EnvironmentId, documents: Set<String>): AnalysisTicket {
        require(documents.isNotEmpty())
        documents.mapNotNull { active[it] }.distinct().filter { it != id }.forEach(::remove)
        current.remove(id)?.documents?.forEach { active.remove(it, id) }
        val stream = streams.getOrPut(id) { Stream() }
        stream.revision = stream.history.begin()
        val ticket = AnalysisTicket(id, ++serial, documents.toSet())
        current[id] = ticket
        ticket.documents.forEach { active[it] = id }
        return ticket
    }
    @Synchronized fun remove(id: EnvironmentId) {
        current.remove(id)?.documents?.forEach { active.remove(it, id) }
        streams.remove(id)?.let { it.history.cancel(it.revision) }
    }
    @Synchronized fun accepts(ticket: AnalysisTicket) = current[ticket.id] == ticket
    @Synchronized fun cancel(ticket: AnalysisTicket) {
        if (accepts(ticket)) remove(ticket.id)
    }
    @Synchronized fun publish(ticket: AnalysisTicket, view: T, valid: Boolean = true): Boolean {
        if (!accepts(ticket)) return false
        val stream = streams.getValue(ticket.id)
        if (!stream.history.record(stream.revision, view, valid)) return false
        return !valid || stream.history.publish(stream.revision, view)
    }
    @Synchronized fun history(id: EnvironmentId) = streams[id]?.history?.current()
    @Synchronized operator fun get(file: String): T? {
        val stream = streams[active[file]] ?: return null
        return stream.history.current().draft?.takeIf { it.revision == stream.revision }?.value
    }
    @Synchronized fun environments() = current.keys.toSet()
}

data class DocumentVersion(val stamp: Long, val text: String)
data class TokenEdit(val range: Span, val expected: String, val replacement: String)

/** A preview is bound to the entire read set. Reject partial edits, including changes to an untouched input. */
class EditPreview private constructor(
    val documents: Map<String, DocumentVersion>, val edits: List<TokenEdit>, val changes: Map<String, String>
) {
    fun verify(current: (String) -> DocumentVersion?) {
        check(documents.all { (path, before) -> current(path) == before }) { "Document changed. Analyze again." }
    }

    companion object {
        fun prepare(documents: Map<String, DocumentVersion>, edits: List<TokenEdit>): EditPreview {
            require(edits.isNotEmpty()) { "No references to rename" }
            val unique = edits.distinct().sortedWith(compareBy({ it.range.path }, { it.range.start }))
            val changes = unique.groupBy { it.range.path }.mapValues { (path, group) ->
                val before = requireNotNull(documents[path]) { "Missing document $path" }.text
                var cursor = 0
                buildString {
                    for ((span, old, next) in group) {
                        require(span.start >= cursor && span.end > span.start && span.end <= before.length) {
                            "Invalid or conflicting edits in $path"
                        }
                        require(before.substring(span.start, span.end) == old) { "Stale token in $path" }
                        append(before, cursor, span.start)
                        append(next)
                        cursor = span.end
                    }
                    append(before, cursor, before.length)
                }
            }
            return EditPreview(documents.toMap(), unique, changes)
        }
    }
}

enum class EditForm { DIRECT, ALIAS, DESTRUCTURE, UNSUPPORTED }
data class Usage(val id: ExternalId, val range: Span, val spelling: String, val form: EditForm = EditForm.DIRECT)

fun interface SpellingRule {
    /** Return null to keep a local alias unchanged. Reject unsupported language constructs explicitly. */
    fun replace(use: Usage, name: String): String?
}

class SourceLinks(private val uses: List<Usage>) {
    fun at(path: String, offset: Int): Usage? {
        val local = uses.filter { it.range.path == path }
        val matches = local.filter { offset in it.range.start until it.range.end }
        return matches.ifEmpty { local.filter { it.range.end == offset } }.distinct().singleOrNull()
    }

    fun preview(path: String, offset: Int, name: String, documents: Map<String, DocumentVersion>,
                rule: SpellingRule): EditPreview {
        val origin = requireNotNull(at(path, offset)) { "No unique source declaration" }
        val edits = uses.distinct().filter { it.id == origin.id }.mapNotNull { use ->
            require(use.form != EditForm.UNSUPPORTED && at(use.range.path, use.range.start) == use) {
                "Ambiguous or unsupported use in ${use.range.path}"
            }
            val replacement = rule.replace(use, name) ?: return@mapNotNull null
            TokenEdit(use.range, use.spelling, replacement)
        }
        return EditPreview.prepare(documents, edits)
    }
}
