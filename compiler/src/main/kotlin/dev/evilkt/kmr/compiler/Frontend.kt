package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.*

/** Paths are logical, relative to a module. Offsets are zero-based UTF-16, end exclusive. */
data class Source(val path: String, val text: String)
data class Span(val path: String, val start: Int, val end: Int)
data class Diagnostic @JvmOverloads constructor(
    val message: String,
    val error: Boolean,
    val span: Span? = null,
    /** Stable identifier when supplied by the native compiler. */
    val code: String? = null
)
data class Reference(val use: Span, val target: Span)
/** An external call or property access with no source span to navigate to in the module. */
data class LibraryAccess(
    val use: Span,
    val callable: String,
    val result: KType,
    val parameters: List<KType>
)

/** Executable signatures also cover private/local members and lambda bodies.
 * They are backend facts and do not add declarations to a public scope. */
data class FunctionShape(
    val origin: Span,
    val parameters: List<KType>,
    val result: KType,
    val suspending: Boolean = false,
    val lambda: Boolean = false
)

data class CallSite(
    val use: Span,
    val target: Span?,
    val callable: String?,
    val result: KType,
    val receiver: KType?,
    val suspending: Boolean,
    val typeArguments: List<KType> = emptyList()
)

data class ModuleInput(
    val name: String,
    val target: String,
    val sources: List<Source>,
    val bindings: List<Source> = emptyList(),
    val languageVersion: String? = null,
    val apiVersion: String? = null,
    val environment: TargetEnvironment = TargetEnvironment()
)

/** Per-module contribution. Headers enter the native frontend before body resolution. */
data class Contribution(
    val headers: List<Source> = emptyList(),
    val files: List<KFile> = emptyList(),
    val providers: List<ScopeProvider> = emptyList(),
    val relations: List<TypeRelation> = emptyList(),
    val inference: List<InferenceRule> = emptyList(),
    val names: NameResolutionRule = NameResolutionRule { _, defaults -> defaults },
    val projections: ProjectionProvider? = null
)

interface Platform {
    val id: String
    val apiVersion: Int get() = 1
    fun prepare(input: ModuleInput): Contribution
}

/**
 * Optional native capabilities supplied by trusted application code. These are
 * selected before language analysis, unlike Contribution's detached query rules.
 * Version and configurationKey must change when the extension's semantics change.
 */
interface FrontendExtension {
    val id: String
    val version: String
    val configurationKey: String get() = ""
}

interface PlatformWithExtensions : Platform {
    fun extensions(input: ModuleInput): List<FrontendExtension>
}

class Platforms(providers: Iterable<Platform>) {
    private val byId = buildMap {
        for (provider in providers) {
            require(provider.apiVersion == 1) { "Unsupported Platform API ${provider.apiVersion} for ${provider.id}" }
            require(provider.id.isNotBlank() && put(provider.id, provider) == null) {
                "Missing or duplicate Platform id '${provider.id}'"
            }
        }
    }
    val ids get() = byId.keys
    operator fun get(id: String): Platform =
        requireNotNull(byId[id]) { "Unknown Platform '$id'. Available: ${ids.sorted()}" }
}

/** A frontend may hold native state, but must detach all results before returning. */
fun interface LanguageFrontend {
    fun analyze(input: ModuleInput, headers: List<Source>): FrontendResult
}

/** Opt in explicitly. A plain LanguageFrontend must never silently drop native rules. */
interface ExtensibleFrontend : LanguageFrontend {
    fun analyze(input: ModuleInput, headers: List<Source>, extensions: List<FrontendExtension>): FrontendResult

    override fun analyze(input: ModuleInput, headers: List<Source>): FrontendResult =
        analyze(input, headers, emptyList())
}

data class FrontendResult(
    val files: List<KFile>,
    val diagnostics: List<Diagnostic> = emptyList(),
    val origins: Map<SymbolId, Span> = emptyMap(),
    val references: List<Reference> = emptyList(),
    val properties: List<PropertyInfo> = emptyList(),
    val propertyReferences: List<PropertyReference> = emptyList(),
    val libraryAccesses: List<LibraryAccess> = emptyList(),
    val functions: List<FunctionShape> = emptyList(),
    val calls: List<CallSite> = emptyList(),
    /** Result types of source expressions, including stable smart casts at a use site. */
    val expressionTypes: Map<Span, KType> = emptyMap(),
    /** Upper bounds are declaration facts, available even when a function body is reused. */
    val typeParameterBounds: Map<TypeParameter, List<KType>> = emptyMap(),
    val external: ExternalSnapshot = ExternalSnapshot.EMPTY
) {
    val successful get() = diagnostics.none { it.error }
}

class ModuleAnalysis(val input: ModuleInput, val result: FrontendResult, val types: TypeSystem,
                     val headers: List<Source> = emptyList())

class Frontend(private val platforms: Platforms, private val engine: LanguageFrontend) {
    fun analyze(input: ModuleInput): ModuleAnalysis {
        val provider = platforms[input.target]
        val platform = provider.prepare(input)
        val sources = input.sources + platform.headers
        require(input.sources.isNotEmpty()) { "No Kotlin sources for ${input.name}" }
        require(sources.distinctBy { it.path }.size == sources.size) { "Duplicate source path in ${input.name}" }
        val extensions = (provider as? PlatformWithExtensions)?.extensions(input).orEmpty()
        val data = if (extensions.isEmpty()) engine.analyze(input, platform.headers)
        else {
            require(engine is ExtensibleFrontend) { "Frontend for ${input.target} cannot install native extensions" }
            engine.analyze(input, platform.headers, extensions.toList())
        }
        val files = data.files + platform.files
        val types = TypeSystem(files, platform.providers, platform.names, platform.relations, platform.inference)
        val external = if (data.external !== ExternalSnapshot.EMPTY) data.external
            else platform.projections?.project(input, platform.headers, data) ?: data.external
        return ModuleAnalysis(input, data.copy(files = files, external = external), types, platform.headers)
    }
}
