@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)

package dev.evilkt.kmr.jvm

import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import dev.evilkt.kmr.type.ProjectionKind
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.jetbrains.kotlin.KtRealSourceElementKind
import org.jetbrains.kotlin.incremental.components.LookupTracker
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
import org.jetbrains.kotlin.fir.declarations.*
import org.jetbrains.kotlin.fir.types.*

private fun hash(s: String) = hash(s.toByteArray())

private fun hash(bytes: ByteArray) =
    java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private data class ExpressionFact(val site: Span, val type: KType)

private data class Facts(
    val references: List<Reference>,
    val properties: List<PropertyInfo>,
    val handles: List<PropertyReference>,
    val accesses: List<LibraryAccess>,
    val functions: List<FunctionShape>,
    val calls: List<CallSite>,
    val returns: List<ReturnSite>,
    val expressions: List<ExpressionFact>,
    val diagnostics: List<Diagnostic>
)

private data class Region(val span: Span, val name: String?, val signature: String)

private data class FileShape(
    val content: String, val structure: String, val regions: List<Region>,
    val namespace: String, val queries: Set<LookupName> = emptySet()
)

private const val SNAPSHOT_VERSION = 16
private data class SavedAnalysis(
    val version: Int, val key: String, val files: Map<String, FileShape>, val facts: Map<String, Facts>,
    val external: ExternalSnapshot?
)

/** Partition by use site. A moved target in another file also changes the referring shard. */
private fun FrontendResult.facts(paths: Set<String>): Map<String, Facts> {
    val refs = references.groupBy { it.use.path }
    val props = properties.groupBy { it.origin.path }
    val handles = propertyReferences.groupBy { it.use.path }
    val accesses = libraryAccesses.groupBy { it.use.path }
    val shapes = functions.groupBy { it.origin.path }
    val sites = calls.groupBy { it.use.path }
    val exits = returns.groupBy { it.use.path }
    val expressions = expressionTypes.entries.groupBy({ it.key.path }, { ExpressionFact(it.key, it.value) })
    val warnings = diagnostics.groupBy { it.span?.path.orEmpty() }
    return (paths + warnings.keys).associateWith { path ->
        Facts(refs[path].orEmpty(), props[path].orEmpty(), handles[path].orEmpty(), accesses[path].orEmpty(),
            shapes[path].orEmpty(), sites[path].orEmpty(), exits[path].orEmpty(), expressions[path].orEmpty(), warnings[path].orEmpty())
    }
}

/** K2 has already inferred each return type. Keep every token outside the permitted regions significant. */
private fun shape(file: FirFile, source: Source): FileShape {
    val parts = mutableListOf<Region>()
    val properties = mutableListOf<String>()
    fun index(declarations: List<FirDeclaration>, topLevel: Boolean) {
        for (item in declarations) when (item) {
            is FirRegularClass -> index(item.declarations, false)
            is FirProperty -> properties += item.returnTypeRef.coneTypeOrNull.toString()
            is FirNamedFunction -> {
                val definition = item.source ?: continue
                val body = item.body?.source ?: continue
                val result = item.returnTypeRef.coneTypeOrNull ?: continue
                if (definition.kind != KtRealSourceElementKind ||
                    item.status.isInline ||
                    result is ConeErrorType ||
                    item.contractDescription != null)
                    continue
                if (body.startOffset !in definition.startOffset until body.endOffset ||
                    body.endOffset > definition.endOffset ||
                    definition.endOffset > source.text.length)
                    continue
                // Ordinary top-level functions can be tracked by name. Members, operators,
                // annotations and extensions have additional lookup and override rules.
                val named =
                    topLevel &&
                        item.receiverParameter == null &&
                        item.annotations.isEmpty() &&
                        !item.status.isOperator &&
                        !item.status.isInfix &&
                        item.typeParameters.isEmpty()
                val span =
                    if (named) Span(source.path, definition.startOffset, definition.endOffset)
                    else Span(source.path, body.startOffset, body.endOffset)
                val signature = buildString {
                    append(result).append('\u0000')
                    if (named) {
                        append(source.text, definition.startOffset, body.startOffset)
                        append('\u0000').append(source.text, body.endOffset, definition.endOffset)
                    }
                }
                parts += Region(span, if (named) item.name.asString() else null, hash(signature))
            }
            else -> Unit
        }
    }
    index(file.declarations, true)
    parts.sortBy { it.span.start }
    val structure = buildString {
        var previous = 0
        for ((range, name) in parts) {
            require(previous <= range.start)
            append(range.start - previous).append(':').append(source.text, previous, range.start)
            append(name?.length ?: -1).append(':').append(name)
            previous = range.end
        }
        append(source.text.length - previous).append(':').append(source.text, previous, source.text.length)
        for (type in properties) append(type.length).append(':').append(type)
    }
    return FileShape(hash(source.text), hash(structure), parts, file.packageDirective.packageFqName.asString())
}

/**
 * A single compilation transaction. Only use a previous snapshot from a successful build. The caller supplies an
 * environment key that covers the toolchain, platform and library dependencies.
 */
class K2Incremental(
    private val previous: File?,
    private val output: File,
    private val environment: String,
    internal val live: K2LiveSession? = null,
    private val projections: ProjectionProvider? = null,
    private val payloads: PayloadRegistry = PayloadRegistry()
) {
    private var saved: SavedAnalysis? = null
    private var serialized = mapOf<String, String>()
    private var savedHash: String? = null
    private var resumed = false
    var parsed: List<String> = emptyList()
        internal set
    var reusedFir: Int = 0
        internal set

    private val json =
        GsonBuilder().registerTypeHierarchyAdapter(KType::class.java, FactTypeAdapter).disableHtmlEscaping().create()
    private var prior: SavedAnalysis? = null
    private var key = ""
    private var current = mapOf<String, FileShape>()
    var reused: Set<String> = emptySet()
        private set

    var reason: String = "initial"
        private set

    var reusedBindings: Boolean = false
        private set

    private val queried = linkedMapOf<String, MutableSet<LookupName>>()
    val lookups: Map<String, Set<LookupName>> get() = current.mapValues { it.value.queries }

    internal fun tracker(sources: Map<String, Source>): LookupTracker = object : LookupTracker {
        override val requiresPosition = false
        override fun clear() { queried.clear() }
        override fun record(filePath: String, position: Position, scopeFqName: String, scopeKind: ScopeKind, name: String) {
            val source = sources[filePath] ?: return
            queried.getOrPut(source.path) { linkedSetOf() } += LookupName(scopeFqName, name)
        }
    }

    internal fun start(input: ModuleInput, headers: List<Source>, extensions: List<List<String>>) {
        live?.flush()
        queried.clear()
        reusedBindings = false
        require(environment.isNotEmpty())
        key =
            hash(
                json.toJson(
                    listOf(
                        environment,
                        extensions,
                        input.name,
                        input.target,
                        input.environment.key(),
                        projections != null, payloads.versions,
                        input.languageVersion,
                        input.apiVersion,
                        input.sources.map { it.path },
                        input.bindings,
                        headers)))
        reused = emptySet()
        resumed = false
        parsed = emptyList()
        reusedFir = 0
        reason = "initial"
        prior =
            if (previous?.isFile != true) null
            else {
                val saved =
                    try {
                        val memory = live?.last
                        if (memory?.savedHash != null && memory.savedHash == hash(previous.readBytes())) {
                            resumed = true
                            memory.saved
                        } else previous.bufferedReader().use { json.fromJson(it, SavedAnalysis::class.java) }
                    } catch (_: IOException) {
                        null
                    } catch (_: com.google.gson.JsonParseException) {
                        null
                    }
                when {
                    saved == null -> {
                        reason = "invalid-cache"
                        null
                    }
                    saved.version != SNAPSHOT_VERSION || saved.key != key -> {
                        reason = "environment"
                        null
                    }
                    projections != null && !valid(saved.external, input) -> {
                        reason = "invalid-bindings"
                        null
                    }
                    else -> saved
                }
            }
    }

    private fun valid(snapshot: ExternalSnapshot?, input: ModuleInput): Boolean {
        if (snapshot == null) return false
        return try {
            payloads.restore(snapshot) != null && snapshot.bindings.all {
                val key = it.id.source
                key.variant == input.environment.variant && key.target == input.target &&
                    key.declaration.module == input.name
            }
        } catch (_: NullPointerException) {
            // Gson may return absent, non-nullable fields from a truncated cache.
            false
        }
    }

    /** Include edits since the anchor and since the last confirmed snapshot (including undo). */
    internal fun retain(sources: List<Source>): Map<String, FirFile> {
        val old = prior ?: return emptyMap()
        val anchor = live?.anchor?.takeIf { resumed } ?: return emptyMap()
        val keep = sources.filter { source ->
            source.path !in anchor.rebound && anchor.sources[source.path] == source &&
                old.files[source.path]?.content == hash(source.text)
        }.mapTo(hashSetOf()) { it.path }
        return if (keep.isEmpty() || keep.size == sources.size) emptyMap()
        else anchor.files.filterKeys { it in keep }
    }

    internal fun select(files: Map<FirFile, Source>, retained: Set<String>) {
        current = files.entries.associate { (file, source) ->
            source.path to if (source.path in retained) requireNotNull(prior).files.getValue(source.path)
                else shape(file, source)
        }
        val old = prior ?: return
        reason = "signature-or-context"
        if (current.keys != old.files.keys) return
        val dirty = linkedSetOf<String>()
        val changedNames = linkedSetOf<LookupName>()
        for ((path, shape) in current) {
            val before = old.files.getValue(path)
            if (shape.structure != before.structure || shape.regions.size != before.regions.size) return
            if (shape.content != before.content) dirty += path
            for ((i, region) in shape.regions.withIndex()) {
                if (region.signature == before.regions[i].signature) continue
                changedNames += LookupName(shape.namespace, region.name ?: return)
                dirty += path
            }
        }
        if (changedNames.isNotEmpty()) {
            // K2 records searched scopes, including misses. Keep the textual fallback
            // for plugins and compiler versions that do not report every lookup.
            for (source in files.values) {
                val searched = old.files.getValue(source.path).queries
                if (changedNames.any { it in searched || source.text.contains(it.name) }) dirty += source.path
            }
        }
        reused = current.keys - dirty
        reason =
            when {
                dirty.isEmpty() -> "unchanged"
                changedNames.isEmpty() -> "function-bodies"
                else -> "top-level-signature"
            }
    }

    /**
     * A new call can close an inference cycle through a retained declaration, even
     * via another local top-level function. Compare the edges of each body, not
     * just the set of files it references. Local variables cannot cross bodies.
     */
    internal fun checkEdges(result: FrontendResult) {
        val old = requireNotNull(prior)
        data class Edge(val path: String, val region: Int, val target: Span)
        fun edges(refs: Iterable<Reference>, before: Boolean): Set<Edge> = buildSet {
            val shapes = if (before) old.files else current
            for ((use, target) in refs) {
                if (use.path in reused) continue
                val regions = shapes.getValue(use.path).regions
                fun owner(site: Span) = regions.indexOfFirst { site.start >= it.span.start && site.end <= it.span.end }
                val caller = owner(use)
                if (caller >= 0 && use.path == target.path && owner(target) == caller) continue
                val dest = if (!before) target else try {
                    relocate(target)
                } catch (_: IllegalArgumentException) {
                    throw RebuildFir()
                }
                add(Edge(use.path, caller, dest))
            }
        }
        val earlier = old.facts.filterKeys { it !in reused }.values.flatMap { it.references }
        if (!edges(earlier, true).containsAll(edges(result.references, false))) throw RebuildFir()
    }

    /** An edit in a callee can move its end and every later declaration, even when its type stays the same. */
    private fun relocate(span: Span): Span {
        if (span.path in reused) return span
        val now = current.getValue(span.path).regions
        val old = requireNotNull(prior).files.getValue(span.path).regions
        fun translate(position: Int): Int {
            var delta = 0
            for ((i, region) in old.withIndex()) {
                val body = region.span
                if (position <= body.start) break
                require(position >= body.end) { "Reference into an edited function body" }
                delta = now[i].span.end - body.end
            }
            return position + delta
        }
        return Span(span.path, translate(span.start), translate(span.end))
    }

    private fun restore(result: FrontendResult): FrontendResult {
        if (reused.isEmpty()) return result
        val last = requireNotNull(prior).facts
        fun <T> merge(fresh: List<T>, cached: (Facts) -> List<T>, site: (T) -> Span, move: (T) -> T = { it }): List<T> {
            val items = fresh.groupBy { site(it).path }
            return buildList {
                for (path in current.keys) {
                    if (path in reused) cached(last.getValue(path)).mapTo(this, move)
                    else addAll(items[path].orEmpty())
                }
            }
        }
        fun local(op: PropertyOperator?) = op?.copy(target = op.target?.let(::relocate))
        val expressions = result.expressionTypes.toMutableMap()
        for (path in reused) for (e in last.getValue(path).expressions) expressions[e.site] = e.type
        val warnings = reused.flatMap { last.getValue(it).diagnostics }.filterNot { it.error }
        return result.copy(
            diagnostics = (result.diagnostics + warnings).distinct().sortedBy { it.span?.path },
            references =
                merge(result.references, Facts::references, Reference::use) { it.copy(target = relocate(it.target)) },
            properties =
                merge(result.properties, Facts::properties, PropertyInfo::origin) { p ->
                    val d = p.delegate
                    if (d == null) p
                    else
                        p.copy(
                            delegate =
                                d.copy(
                                    provideDelegate = local(d.provideDelegate),
                                    getValue = local(d.getValue),
                                    setValue = local(d.setValue)))
                },
            propertyReferences =
                merge(result.propertyReferences, Facts::handles, PropertyReference::use) {
                    it.copy(target = it.target?.let(::relocate))
                },
            libraryAccesses = merge(result.libraryAccesses, Facts::accesses, LibraryAccess::use),
            functions = merge(result.functions, Facts::functions, FunctionShape::origin),
            calls = merge(result.calls, Facts::calls, CallSite::use) { it.copy(target = it.target?.let(::relocate)) },
            returns = merge(result.returns, Facts::returns, ReturnSite::use),
            expressionTypes = expressions)
    }

    internal fun finish(result: FrontendResult, input: ModuleInput, headers: List<Source>): FrontendResult {
        if (!result.successful) return result
        current = current.mapValues { (path, shape) ->
            if (path in reused) shape.copy(queries = requireNotNull(prior).files.getValue(path).queries)
            else shape.copy(queries = queried[path].orEmpty().toSet())
        }
        var restored = restore(result)
        if (projections != null) {
            // Use sites carry offsets. Recompute these on every edit, even if no ABI changed.
            val saved = prior?.external?.takeIf { reused == current.keys }
            val external = saved ?: projections.project(input, headers, restored)
            require(valid(external, input)) { "Unregistered or mismatched platform payload" }
            reusedBindings = saved != null
            restored = restored.copy(external = external)
        }
        if (live == null) writeSnapshot(restored) else live.persist { writeSnapshot(restored) }
        return restored
    }

    private fun writeSnapshot(restored: FrontendResult) {
        val facts = restored.facts(current.keys)
        val parent = output.absoluteFile.parentFile
        parent.mkdirs()
        val temp = File.createTempFile("kmr-fir-", ".tmp", parent)
        try {
            val snapshot = SavedAnalysis(SNAPSHOT_VERSION, key, current, facts,
                restored.external.takeIf { projections != null })
            val digest = MessageDigest.getInstance("SHA-256")
            if (live == null) temp.bufferedWriter().use { json.toJson(snapshot, it) }
            else {
                // Keep a normal, independently readable disk snapshot. Copy the
                // exact JSON only when the entire detached file result matches.
                val last = live.last.takeIf { resumed }
                val encoded = linkedMapOf<String, String>()
                val stream = DigestOutputStream(temp.outputStream(), digest)
                json.newJsonWriter(stream.bufferedWriter()).use { out ->
                    out.beginObject().name("version").value(SNAPSHOT_VERSION).name("key").value(key)
                    if (snapshot.external != null) {
                        out.name("external")
                        json.toJson(snapshot.external, ExternalSnapshot::class.java, out)
                    }
                    out.name("files")
                    json.toJson(current, current.javaClass, out)
                    out.name("facts").beginObject()
                    for ((path, value) in facts) {
                        val text = last?.serialized?.get(path)?.takeIf { prior?.facts?.get(path) == value }
                            ?: json.toJson(value)
                        encoded[path] = text
                        out.name(path).jsonValue(text)
                    }
                    out.endObject().endObject()
                }
                serialized = encoded
            }
            try {
                Files.move(temp.toPath(), output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), output.toPath(), REPLACE_EXISTING)
            }
            if (live != null) {
                savedHash = java.util.HexFormat.of().formatHex(digest.digest())
                saved = snapshot
                prior = null
                live.last = this
            }
        } finally {
            temp.delete()
        }
    }
}

/** Only the detached types emitted by FirSnapshots are accepted. No class names are loaded from the cache. */
private object FactTypeAdapter : TypeAdapter<KType>() {
    override fun write(out: JsonWriter, value: KType?) {
        if (value == null) {
            out.nullValue()
            return
        }
        out.beginArray()
        when (value) {
            is ClassType -> {
                out.value("c").value(value.classifier.module).value(value.classifier.key)
                value.arguments.forEach { write(out, it) }
            }
            is TypeParameter -> out.value("t").value(value.owner.module).value(value.owner.key).value(value.index)
            is NullableType -> {
                out.value("?")
                write(out, value.element)
            }
            is FlexibleType -> {
                out.value("flex")
                write(out, value.lower)
                write(out, value.upper)
            }
            is DefinitelyNotNull -> {
                out.value("!")
                write(out, value.element)
            }
            is Intersection -> {
                out.value("&")
                value.conjuncts.forEach { write(out, it) }
            }
            is ProjectedType -> {
                out.value(value.kind.name)
                write(out, value.element)
            }
            is UnsupportedType -> out.value("x").value(value.description)
            StarProjection -> out.value("*")
            else -> error("Unsupported FIR fact $value")
        }
        out.endArray()
    }

    override fun read(input: JsonReader): KType {
        input.beginArray()
        fun id() = SymbolId(input.nextString(), input.nextString())
        val value =
            when (val kind = input.nextString()) {
                "c" -> ClassType(id(), buildList { while (input.hasNext()) add(read(input)) })
                "t" -> TypeParameter(id(), input.nextInt())
                "?" -> NullableType(read(input))
                "flex" -> FlexibleType(read(input), read(input))
                "!" -> DefinitelyNotNull(read(input))
                "&" -> Intersection(buildList { while (input.hasNext()) add(read(input)) })
                "IN" -> ProjectedType(ProjectionKind.IN, read(input))
                "OUT" -> ProjectedType(ProjectionKind.OUT, read(input))
                "x" -> UnsupportedType(input.nextString())
                "*" -> StarProjection
                else -> throw com.google.gson.JsonParseException("Unknown FIR type $kind")
            }
        input.endArray()
        return value
    }
}
