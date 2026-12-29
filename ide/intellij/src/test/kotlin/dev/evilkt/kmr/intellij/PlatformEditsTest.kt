package dev.evilkt.kmr.intellij

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.compiler.Span as Site
import dev.evilkt.kmr.ide.DocumentVersion
import kotlin.test.*

class PlatformEditsTest {
    private fun entry(target: String, language: String, native: String, name: String, offset: Int = 0): ExternalBinding {
        val id = ExternalId(target, "dev", LinkName("app", "api", listOf(), "function", native))
        return ExternalBinding(BindingId(id, name), name, Site("generated.kt", offset, offset+1),
            DeclarationOrigin(native, Site(language, 0, native.length)), PlatformPayload("test", 1, emptyMap()))
    }

    @Test fun goFamilyProducesOneNativeEditAndThreeDistinctKotlinEdits() {
        val code = "parse(); parseOrThrow(); parseResult()"
        val bindings = listOf("parse", "parseOrThrow", "parseResult").mapIndexed { i, name ->
            entry("kgo", "api.go", "Parse", name, i)
        }
        val snapshot = ExternalSnapshot(bindings, bindings.map {
            val start = code.indexOf(it.name)
            BoundUse(Site("Use.kt", start, start + it.name.length), it.id)
        })
        val docs = mapOf("Use.kt" to DocumentVersion(0, code), "api.go" to DocumentVersion(0, "Parse"))
        val preview = PlatformEdits.plan(snapshot, docs, "Use.kt", 11, "Decode")
        assertEquals("Decode", preview.changes["api.go"])
        assertEquals("decode(); decodeOrThrow(); decodeResult()", preview.changes["Use.kt"])
        assertEquals(4, preview.edits.size)
        val ambiguous = bindings.first().copy(origin = DeclarationOrigin("Parse", Site("b.go", 0, 5)))
        assertFailsWith<IllegalArgumentException> {
            PlatformEdits.plan(snapshot.copy(bindings = bindings + ambiguous), docs, "Use.kt", 0, "Decode")
        }
    }

    @Test fun keepTheDartAliasAndRenameTheImport() {
        val code = "import dart.api.lookup as findBook\nfun use() = findBook(7)"
        val binding = entry("kdart", "api.dart", "lookup", "lookup")
        val start = code.lastIndexOf("findBook")
        val snapshot = ExternalSnapshot(listOf(binding), listOf(BoundUse(Site("Book.kt", start, start+8), binding.id)))
        val docs = mapOf("Book.kt" to DocumentVersion(0, code), "api.dart" to DocumentVersion(0, "lookup"))
        val edits = PlatformEdits.plan(snapshot, docs, "Book.kt", start, "find")
        assertEquals(code.replace("lookup", "find"), edits.changes["Book.kt"])
        assertEquals("find", edits.changes["api.dart"])
    }

    @Test fun typescriptMemberFromTheOtherOwnerIsUntouched() {
        val a = entry("kjs", "m.ts", "title", "title")
        val b = a.copy(id = BindingId(a.id.source.copy(declaration = a.id.source.declaration.copy(owners = listOf("B"))), "title"),
            origin = DeclarationOrigin("title", Site("m.ts", 6, 11)))
        val snapshot = ExternalSnapshot(listOf(a, b), listOf(BoundUse(Site("m.kt", 2, 7), a.id),
            BoundUse(Site("m.kt", 12, 17), b.id)))
        val docs = mapOf("m.ts" to DocumentVersion(1, "title title"), "m.kt" to DocumentVersion(2, "a.title + b.title"))
        assertEquals(mapOf("m.kt" to "a.label + b.title", "m.ts" to "label title"),
            PlatformEdits.plan(snapshot, docs, "m.kt", 3, "label").changes)
    }
}
