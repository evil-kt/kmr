package dev.evilkt.kmr.jvm

import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.ide.EditorQueries
import dev.evilkt.kmr.type.*
import java.io.File

/** Explicit paths only. The project manifest cannot select executables, classpaths or compiler plugins. */
fun loadModule(config: File, overlays: Map<String, String> = emptyMap()): ModuleInput {
    val root = config.absoluteFile.parentFile.canonicalFile
    val manifest = JsonParser.parseString(config.readText()).asJsonObject
    fun read(key: String): List<Source> = manifest.get(key)?.asJsonArray?.toList().orEmpty().map { entry ->
        val path = entry.asString
        require(path.split('/').none { it.isBlank() || it == "." || it == ".." } &&
            !File(path).isAbsolute && '\\' !in path) { "Invalid relative path $path" }
        val file = root.resolve(path).canonicalFile
        require(file.toPath().startsWith(root.toPath()) && file.isFile) { "Invalid input $path" }
        val text = overlays[path] ?: file.readText()
        Source(path, text.replace("\r\n", "\n").replace('\r', '\n'))
    }
    val sources = read("sources")
    val bindings = read("bindings")
    require((sources + bindings).map { it.path }.distinct().size == sources.size + bindings.size) { "Repeated input" }
    require(overlays.keys.all { path -> sources.any { it.path == path } }) { "Overlay outside source set" }
    return ModuleInput(
        manifest.get("name")?.asString ?: root.name, requireNotNull(manifest.get("target")) { "Missing target" }.asString,
        sources, bindings, manifest.get("languageVersion")?.asString, manifest.get("apiVersion")?.asString,
        TargetEnvironment(variant = manifest.get("variant")?.asString ?: "default")
    )
}

data class Signature(val name: String, val type: String?, val origin: Span?, val members: List<String>)
data class Report(
    val module: String,
    val target: String,
    val declarations: List<Signature>,
    val diagnostics: List<Diagnostic>,
    val references: List<Reference>,
    val properties: List<PropertyInfo> = emptyList(),
    val propertyReferences: List<PropertyReference> = emptyList(),
    val external: ExternalSnapshot? = null
)

fun ModuleAnalysis.report(): Report {
    val editor = EditorQueries(types)
    val declarations = result.files.flatMap { it.declarations }.map { declaration ->
        val type = (declaration as? CallableDeclaration)?.result
        val members = if (type is ClassType && result.successful) {
            editor.complete("", type).map { it.binding.name }.distinct()
        } else emptyList()
        Signature(declaration.name, type?.render(), result.origins[declaration.id], members)
    }
    return Report(input.name, input.target, declarations, result.diagnostics, result.references,
        result.properties, result.propertyReferences, result.external.takeIf { it.bindings.isNotEmpty() })
}

private fun KType.render(): String = when (this) {
    is ClassType -> classifier.key + if (arguments.isEmpty()) "" else
        arguments.joinToString(", ", "<", ">") { it.render() }
    is FlexibleType -> if (upper == NullableType(lower)) lower.render() + "!" else "(${lower.render()}..${upper.render()})"
    is DefinitelyNotNull -> element.render() + " & kotlin.Any"
    is Intersection -> conjuncts.joinToString(" & ") { it.render() }
    is ProjectedType -> kind.name.lowercase() + " " + element.render()
    is NullableType -> element.render() + "?"
    is TypeParameter -> "T$index"
    is UnsupportedType -> description
    else -> toString()
}
