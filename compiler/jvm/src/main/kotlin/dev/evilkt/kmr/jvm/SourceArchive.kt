package dev.evilkt.kmr.jvm

import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.Source
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipInputStream

private fun verifiedBytes(archive: File, sha256: String): ByteArray {
    val bytes = archive.readBytes()
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    require(sha256 == digest) { "Source archive checksum mismatch: ${archive.name}" }
    return bytes
}

/** Read the same bytes that were authenticated. Preserve file paths and offsets, including comments. */
fun kotlinSources(archive: File, sha256: String, root: String): List<Source> =
    verifiedBytes(archive, sha256).sources(setOf(root))

/** Select KMR common sources, including each dependency once. The caller supplies platform files. */
fun kmrSources(archive: File, sha256: String, modules: Collection<String>): List<Source> {
    require(modules.isNotEmpty()) { "Select at least one KMR source module" }
    val bytes = verifiedBytes(archive, sha256)
    var manifest: String? = null
    ZipInputStream(bytes.inputStream()).use { stream ->
        while (true) {
            val entry = stream.nextEntry ?: break
            if (entry.name != "kmr-sources.json") continue
            require(manifest == null) { "Duplicate KMR source manifest" }
            manifest = stream.readBytes().decodeToString(throwOnInvalidSequence = true)
        }
    }
    val spec = JsonParser.parseString(requireNotNull(manifest) { "Missing kmr-sources.json" }).asJsonObject
    require(spec["format"]?.asInt == 1) { "Unsupported KMR source archive format" }
    val fragments = requireNotNull(spec.getAsJsonObject("fragments")) { "Missing KMR source modules" }
    val visiting = mutableSetOf<String>()
    val selected = mutableSetOf<String>()
    val roots = mutableSetOf<String>()
    fun select(name: String) {
        if (name in selected) return
        require(visiting.add(name)) { "Cyclic KMR source dependency at $name" }
        val unit = requireNotNull(fragments.getAsJsonObject(name)) { "Unknown KMR source module: $name" }
        for (dependency in requireNotNull(unit.getAsJsonArray("requires"))) select(dependency.asString)
        require(roots.add(requireNotNull(unit["root"]).asString)) { "Duplicate KMR source root for $name" }
        visiting.remove(name)
        selected.add(name)
    }
    modules.forEach(::select)
    return bytes.sources(roots)
}

private fun ByteArray.sources(roots: Set<String>): List<Source> {
    val validRoot = Regex("[A-Za-z0-9_.-]+")
    require(roots.all { it.matches(validRoot) && it !in setOf(".", "..") }) { "Invalid source root" }
    val missing = roots.toMutableSet()
    val files = sortedMapOf<String, Source>()
    ZipInputStream(inputStream()).use { stream ->
        while (true) {
            val entry = stream.nextEntry ?: break
            val path = entry.name
            val root = path.substringBefore('/', "")
            if (entry.isDirectory || root !in roots || !path.endsWith(".kt")) continue
            require('\\' !in path && path.split('/').none { it in setOf("", ".", "..") }) { "Invalid source path $path" }
            val text = stream.readBytes().decodeToString(throwOnInvalidSequence = true)
            require(files.put(path, Source(path, text)) == null) { "Duplicate source path $path" }
            missing.remove(root)
        }
    }
    require(missing.isEmpty()) { "No Kotlin sources in $missing" }
    return files.values.toList()
}
