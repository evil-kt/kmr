package dev.evilkt.kmr.jvm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.*
import java.util.ServiceLoader
import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kmr.type.PropertyDeclaration

/** Only load installed providers. A workspace never supplies class names or jars. */
fun installedPlatforms(loader: ClassLoader = Platform::class.java.classLoader) =
    Platforms(ServiceLoader.load(Platform::class.java, loader))

class JvmPlatform : Platform {
    override val id = "jvm"
    override fun prepare(input: ModuleInput) = Contribution(input.bindings)
}

/** Reads the hints table from kjs generate(..., {idea:true}). Reject lossy projections. */
class KjsPlatform : Platform {
    override val id = "kjs"

    private data class Member(val path: String, val owner: String?, val name: String)
    private data class Fact(val library: String, val offset: Int, val writable: Boolean)

    override fun prepare(input: ModuleInput): Contribution {
        val facts = mutableMapOf<Member, Fact>()
        val headers = input.bindings.flatMap { source ->
            if (source.path.endsWith(".kt")) return@flatMap listOf(source)
            val data = JsonParser.parseString(source.text).asJsonObject
            if (!data.has("format")) return@flatMap hints(source)
            require(data["format"].asString == "kjs.members/1")
            val pkg = data["package"].asString
            require(pkg.split('.').all(identifier::matches))
            val path = "bindings/${source.path}/$pkg.kt"
            val library = data["library"].asString
            fun record(item: JsonObject, owner: String?): String {
                val name = item["name"].asString
                val start = item["offset"].asInt
                require(identifier.matches(name) && start >= 0)
                require(facts.put(Member(path, owner, name), Fact(library, start, item.flag("writable"))) == null)
                return name
            }
            listOf(Source(path, buildString {
                appendLine("package $pkg")
                for (element in data["interfaces"].asJsonArray) {
                    val item = element.asJsonObject
                    val owner = record(item, null)
                    appendLine("interface `$owner` {")
                    for (member in item["properties"].asJsonArray) {
                        val property = member.asJsonObject
                        val name = record(property, owner)
                        val keyword = if (property.flag("writable")) "var" else "val"
                        appendLine("    $keyword `$name`: ${scalar(property["type"].asString)}")
                    }
                    appendLine("}")
                }
            }))
        }
        return Contribution(headers, projections = ProjectionProvider { module, files, result ->
            val entries = mutableListOf<ExternalBinding>()
            result.forEachHeader(files) { file, owners, d, span ->
                val fact = facts[Member(file.path, owners.lastOrNull(), d.name)] ?: return@forEachHeader
                val kind = if (d is ClassDeclaration) "interface" else "property"
                val symbol = LinkName(module.name, fact.library, owners, kind, d.name)
                val id = BindingId(ExternalId(module.target, module.environment.variant, symbol), d.name)
                val location = Span(fact.library, fact.offset, fact.offset + d.name.length)
                val writable = fact.writable && d is PropertyDeclaration && d.writeType != null
                entries += ExternalBinding(id, d.name, span, DeclarationOrigin(d.name, location),
                    PlatformPayload("ts.member", 1, mapOf("kind" to kind, "writable" to writable.toString())), writable)
            }
            ExternalSnapshot.link(result, entries)
        })
    }

    private fun hints(source: Source): List<Source> {
        val table = JsonParser.parseString(source.text).asJsonObject
        return table.entrySet().groupBy { it.key.substringBeforeLast('.') }.map { (pkg, entries) ->
            require(pkg.split('.').all { identifier.matches(it) }) { "Invalid kjs package: $pkg" }
            val text = buildString {
                appendLine("package $pkg")
                for ((key, values) in entries) for (item in values.asJsonArray) {
                    val fn = item.asJsonObject
                    val name = key.substringAfterLast('.')
                    require(identifier.matches(name)) { "Invalid kjs name: $name" }
                    val parameters = fn["parameters"].asJsonArray.mapIndexed { index, arg ->
                        val p = arg.asJsonObject
                        require(!p.flag("rest") && !p.flag("optional")) { "Unsupported optional/rest parameter: $key" }
                        "p$index: " + scalar(p["type"].asString)
                    }
                    val result = scalar(fn["signature"].asString.substringAfterLast("): ").trim())
                    appendLine("external fun `$name`(${parameters.joinToString()}): $result")
                }
            }
            Source("bindings/${source.path}/$pkg.kt", text)
        }
    }

    private fun JsonObject.flag(key: String) = get(key)?.asBoolean == true

    private fun scalar(type: String) = when (type) {
        "string" -> "kotlin.String"
        "number" -> "kotlin.Double"
        "boolean" -> "kotlin.Boolean"
        "void" -> "kotlin.Unit"
        else -> error("kjs: unsupported TypeScript signature '$type'")
    }

    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
}

/** go kgobind (without -model) emits a map from logical filenames to Kotlin headers. */
class KgoPlatform : Platform {
    override val id = "kgo"
    override fun prepare(input: ModuleInput) = Contribution(input.bindings.flatMap { source ->
        if (source.path.endsWith(".kt")) listOf(source) else {
            // GoDecls*.kt and GoStruct.kt belong to the Go backend and its custom stdlib.
            val packages = JsonParser.parseString(source.text).asJsonObject.entrySet()
                .filter { it.key.startsWith("go/") }
            require(packages.isNotEmpty()) { "Expected go/*.kt entries from go kgobind (without -model)" }
            packages.map { (path, value) ->
                require(path.endsWith(".kt") && path.split('/').none { it.isBlank() || it == ".." || it == "." })
                val header = value.asString.lineSequence().joinToString("\n") { line ->
                    if (line.trimStart().startsWith("@gokotlin.GoName(") || line.startsWith("@file:Suppress(")) "" else line
                }
                Source("bindings/$path", header)
            }
        }
    })
}
