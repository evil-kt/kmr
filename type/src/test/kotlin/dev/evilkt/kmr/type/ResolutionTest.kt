package dev.evilkt.kmr.type

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ResolutionTest {
    private val book = type("Book")
    private val byId = FunctionDeclaration(id("Book.load"), "load", int, listOf(int))
    private val model = KFile("Book.kt", listOf(
        ClassDeclaration(id("Book"), "Book", declarations = listOf(byId))
    ))

    @Test fun moreSpecificInputWinsInEitherOrder() {
        val base = type("Publication")
        val subclass = ClassDeclaration(id("Book"), "Book", supertypes = listOf(base))
        val broad = FunctionDeclaration(id("read(base)"), "read", int, listOf(base))
        val narrow = FunctionDeclaration(id("read(book)"), "read", string, listOf(book))
        for (functions in listOf(listOf(broad, narrow), listOf(narrow, broad))) {
            val file = KFile("Book.kt", functions + subclass)
            val query = Lookup(NameQuery("read"), context = ResolutionContext(file))
            val result = TypeSystem(listOf(file)).resolve(query, listOf(Argument(book)))
            assertSame(narrow, assertIs<Resolution.Selected>(result).binding.declaration)
        }
    }

    @Test fun explicitRejectionIsNotRetriedAsAnInheritedMatch() {
        val base = type("Publication")
        val file = KFile("Library.kt", listOf(
            ClassDeclaration(id("Book"), "Book", supertypes = listOf(base)),
            FunctionDeclaration(id("write"), "write", int, listOf(base))
        ))
        val reject = TypeRelation { _, _ -> Relation.INCOMPATIBLE }
        val types = TypeSystem(listOf(file), relations = listOf(reject))
        val query = Lookup(NameQuery("write"), context = ResolutionContext(file))
        assertIs<Resolution.Invalid>(types.resolve(query, listOf(Argument(book))))
    }

    @Test fun deferredMemberDoesNotSilentlyFallThroughToAnExtension() {
        val extension = byId.copy(id = id("overload"), extensionReceiver = book)
        val file = KFile("ext.kt", listOf(extension))
        val lookup = Lookup(NameQuery("load"), book, ResolutionContext(file))
        val rule = InferenceRule { context ->
            if (context.binding.declaration === byId) InferenceResult.Deferred("Awaiting input")
            else InferenceResult.NotApplicable
        }
        val result = TypeSystem(listOf(model), inferenceRules = listOf(rule)).resolve(lookup, listOf(Argument(int)))
        assertIs<Resolution.Deferred>(result)
    }

    @Test fun extensionIsLazyAndOnlyWinsWhenTheMemberIsInapplicable() {
        val byName = FunctionDeclaration(id("lib.load"), "load", string, listOf(string), extensionReceiver = book)
        var requests = 0
        val provider = ScopeProvider { request ->
            if (request is ScopeRequest.Extension) {
                requests++
                listOf(Scope.of(listOf(Binding(byName))))
            } else emptyList()
        }
        val types = TypeSystem(listOf(model), listOf(provider))
        val lookup = Lookup(NameQuery("load"), book)
        val first = types.resolve(lookup, listOf(Argument(int)))
        assertSame(byId, assertIs<Resolution.Selected>(first).binding.declaration)
        assertEquals(0, requests)
        val second = types.resolve(lookup, listOf(Argument(string)))
        assertSame(byName, assertIs<Resolution.Selected>(second).binding.declaration)
        assertEquals(1, requests)
        assertIs<Resolution.Invalid>(types.resolve(lookup, emptyList()))
    }

    @Test fun aliasesCanBeReExportedWithoutCreatingALocalName() {
        val original = PropertyDeclaration(id("models.book"), "book", book)
        val barrel = KFile("index.ts", exports = listOf(Binding(original, "volume")))
        val types = TypeSystem()
        assertTrue(types.declaredScope(barrel).lookup("volume").isEmpty())
        val exported = types.exportScope(barrel).lookup("volume").single()
        val use = KFile("Use.kt", imports = listOf(exported.copy(name = "current")))
        val context = ResolutionContext(use)
        val chosen = types.resolve(Lookup(NameQuery("current"), context = context))
        assertSame(original, assertIs<Resolution.Selected>(chosen).binding.declaration)
        assertIs<Resolution.NotFound>(types.resolve(Lookup(NameQuery("volume"), context = context)))
    }

    @Test fun externalNameRuleCanAddAPositionDependentScope() {
        val injected = PropertyDeclaration(id("local"), "entry", string)
        val rule = NameResolutionRule { lookup, defaults ->
            if (lookup.receiver == null && lookup.context.position >= 10) {
                listOf(Scope.of(listOf(Binding(injected)))) + defaults
            } else defaults
        }
        val types = TypeSystem(nameRule = rule)
        fun lookup(position: Int) = Lookup(NameQuery("entry"), context = ResolutionContext(position = position))
        assertIs<Resolution.NotFound>(types.resolve(lookup(9)))
        assertEquals(string, assertIs<Resolution.Selected>(types.resolve(lookup(10))).type)
        assertIs<Resolution.NotFound>(TypeSystem().resolve(lookup(10)))
    }

    @Test fun conflictsInOneGroupAreNotBrokenByProviderOrder() {
        fun provider(key: String) = ScopeProvider { request ->
            if (request is ScopeRequest.Member && request.type == book) {
                listOf(Scope.of(listOf(Binding(PropertyDeclaration(id(key), "title", string)))))
            } else emptyList()
        }
        val types = TypeSystem(scopeProviders = listOf(provider("a"), provider("b")))
        val result = types.resolve(Lookup(NameQuery("title"), book))
        assertEquals(2, assertIs<Resolution.Ambiguous>(result).candidates.size)
    }

    @Test fun relationCanAdaptAnExternalTypeAtTheCallBoundary() {
        val reader = type("GoReader")
        val guest = type("Guest")
        val read = FunctionDeclaration(id("read"), "read", string, listOf(reader))
        val context = ResolutionContext(KFile("api.go", listOf(read)))
        val lookup = Lookup(NameQuery("read"), context = context)
        val adapter = TypeRelation { actual, expected ->
            if (actual == guest && expected == reader) Relation.COMPATIBLE else Relation.UNKNOWN
        }
        assertIs<Resolution.Invalid>(TypeSystem().resolve(lookup, listOf(Argument(guest))))
        val types = TypeSystem(relations = listOf(adapter))
        assertIs<Resolution.Selected>(types.resolve(lookup, listOf(Argument(guest))))
    }
}
