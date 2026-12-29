package dev.evilkt.kmr.dart

import dev.evilkt.kmr.compiler.*

/** A separate example provider. Consumes a deliberately small Dart declaration subset. */
class DartPlatform : Platform {
    override val id = "kdart"
    override fun prepare(input: ModuleInput) = Contribution(input.bindings.map { source ->
        val packageName = source.path.substringAfterLast('/').removeSuffix(".dart")
        require(source.path.endsWith(".dart") && identifier.matches(packageName))
        val signatures = source.text.lineSequence().mapIndexedNotNull { index, line ->
            val text = line.substringBefore("//").trim()
            if (text.isEmpty()) return@mapIndexedNotNull null
            val (result, name, args) = declaration.matchEntire(text)?.destructured
                ?: error("${source.path}:${index + 1}: expected 'external Type name(Type arg);'")
            val params = if (args.isBlank()) "" else args.split(',').joinToString { argument ->
                val (type, param) = parameter.matchEntire(argument.trim())?.destructured
                    ?: error("kdart: unsupported parameter '$argument'")
                "`$param`: ${mapType(type)}"
            }
            "external fun `$name`($params): ${mapType(result)}"
        }
        Source("bindings/$packageName.kt", "package dart.`$packageName`\n" + signatures.joinToString("\n"))
    })

    private fun mapType(type: String): String {
        val mapped = when (type.removeSuffix("?")) {
            "String" -> "String"
            "int" -> "Long"
            "double" -> "Double"
            "bool" -> "Boolean"
            "void" -> "Unit"
            else -> error("kdart: unsupported type '$type'")
        }
        return if (type.endsWith("?")) "$mapped?" else mapped
    }

    private val identifier = Regex("[A-Za-z][A-Za-z0-9_]*")
    private val declaration = Regex("""external\s+(\w+\??)\s+([A-Za-z]\w*)\s*\(([^()]*)\)\s*;""")
    private val parameter = Regex("""(\w+\??)\s+([A-Za-z_]\w*)""")
}
