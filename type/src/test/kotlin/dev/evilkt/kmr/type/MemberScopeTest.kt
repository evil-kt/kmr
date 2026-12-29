package dev.evilkt.kmr.type

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

internal fun id(key: String) = SymbolId("fixture", key)
internal val string = ClassType(id("String"))
internal val int = ClassType(id("Int"))
internal fun type(name: String, vararg arguments: KType) = ClassType(id(name), arguments.toList())

private val boxT = TypeParameter(id("Box"), 0)
private val pageE = TypeParameter(id("Page"), 0)
private val mapR = TypeParameter(id("Box.map"), 0)
private val value = PropertyDeclaration(id("Box.value"), "value", boxT, writeType = boxT)
private val box = ClassDeclaration(id("Box"), "Box", 1, declarations = listOf(
    value,
    FunctionDeclaration(id("Box.get"), "get", boxT),
    FunctionDeclaration(id("Box.map"), "map", mapR, listOf(FunctionType(listOf(boxT), mapR)), 1)
))
private val page = ClassDeclaration(id("Page"), "Page", 1, listOf(type("Box", type("List", pageE))))
private val stringPage = type("Page", string)
private val stringList = type("List", string)

private val itemT = TypeParameter(id("firstItem"), 0)
private val firstItem = FunctionDeclaration(
    id("firstItem"), "firstItem", NullableType(itemT), typeParameterCount = 1,
    extensionReceiver = type("Box", type("List", itemT))
)
private val toolsP = TypeParameter(id("Tools"), 0)
private val taggedT = TypeParameter(id("Tools.tagged"), 0)
private val tools = ClassDeclaration(id("Tools"), "Tools", 1, declarations = listOf(
    FunctionDeclaration(
        id("Tools.tagged"), "tagged", type("Pair", toolsP, taggedT),
        typeParameterCount = 1, extensionReceiver = type("Box", taggedT)
    )
))

class MemberScopeTest {
    private val source = KFile("Model.kt", listOf(box, page, firstItem, tools))
    private val types = TypeSystem(listOf(source))

    @Test fun zeroArgumentCallIsDistinctFromPropertyAccess() {
        val lookup = Lookup(NameQuery("get"), stringPage)
        assertIs<Resolution.NotFound>(types.resolve(lookup))
        assertEquals(stringList, assertIs<Resolution.Selected>(types.resolve(lookup, emptyList())).type)
    }

    @Test fun openGenericTypeCanBeSubstitutedAndMatched() {
        data class Slice(val element: KType) : AppliedType {
            override val arguments get() = listOf(element)
            override fun withArguments(arguments: List<KType>) = Slice(arguments.single())
        }
        val t = TypeParameter(id("head"), 0)
        val head = FunctionDeclaration(id("head"), "head", t, listOf(Slice(t)), 1)
        val lookup = Lookup(NameQuery("head"), context = ResolutionContext(KFile("lib.go", listOf(head))))
        assertEquals(Slice(string), TypeSubstitution(mapOf(t to string)).apply(Slice(t)))
        val result = types.resolve(lookup, listOf(Argument(Slice(string))))
        assertEquals(string, assertIs<Resolution.Selected>(result).type)
        assertIs<Resolution.Invalid>(types.resolve(lookup, listOf(Argument(stringList))))
    }

    @Test fun inheritedPropertyPreservesOriginAndDoesNotLeakArguments() {
        val text = types.memberScope(stringPage).lookup("value").single()
        val numbers = types.memberScope(type("Page", int)).lookup("value").single()

        assertSame(value, text.declaration)
        assertSame(value, numbers.declaration)
        assertEquals(stringPage, text.dispatchReceiver)
        assertEquals(stringList, text.resultType)
        assertEquals(stringList, text.writeType)
        assertEquals(type("List", int), numbers.resultType)
        assertEquals(boxT, value.result)
    }

    @Test fun methodParameterSurvivesClassSubstitutionUntilCall() {
        val lookup = Lookup(NameQuery("map"), stringPage)
        val method = types.candidates(lookup).first().single()
        assertEquals(mapR, method.resultType)
        assertEquals(listOf(FunctionType(listOf(stringList), mapR)), method.parameterTypes)

        val call = types.resolve(lookup, listOf(Argument(FunctionType(listOf(stringList), int))))
        assertEquals(int, assertIs<Resolution.Selected>(call).type)
        val wrong = types.resolve(lookup, listOf(Argument(FunctionType(listOf(int), string))))
        assertIs<Resolution.Invalid>(wrong)
    }

    @Test fun extensionMatchesInstantiatedSupertypeOnlyWhereVisible() {
        val query = Lookup(NameQuery("firstItem"), stringPage)
        assertIs<Resolution.NotFound>(types.resolve(query, emptyList()))
        val imported = KFile("Use.kt", imports = listOf(Binding(firstItem)))
        val local = query.copy(context = ResolutionContext(file = imported))
        val call = assertIs<Resolution.Selected>(types.resolve(local, emptyList()))
        assertEquals(NullableType(string), call.type)
        assertNull(call.binding.dispatchReceiver)
        assertEquals(stringPage, call.binding.extensionReceiver)
        assertIs<Resolution.NotFound>(types.resolve(local.copy(receiver = type("Box", int)), emptyList()))
    }

    @Test fun memberExtensionCombinesTwoReceivers() {
        val dispatch = type("Tools", int)
        val withTools = ResolutionContext(implicitReceivers = listOf(dispatch))
        val lookup = Lookup(NameQuery("tagged"), stringPage, withTools)
        val found = assertIs<Resolution.Selected>(types.resolve(lookup, emptyList()))
        assertEquals(type("Pair", int, stringList), found.type)
        assertEquals(dispatch, found.binding.dispatchReceiver)
        assertEquals(stringPage, found.binding.extensionReceiver)
        assertIs<Resolution.NotFound>(types.resolve(lookup.copy(context = ResolutionContext()), emptyList()))
        assertIs<Resolution.NotFound>(types.resolve(Lookup(NameQuery("tagged"), dispatch), emptyList()))
    }

    @Test fun substitutionCompositionUsesParameterIdentity() {
        val inherited = TypeSubstitution(mapOf(boxT to type("List", pageE)))
        val concrete = TypeSubstitution(mapOf(pageE to string))
        assertEquals(stringList, inherited.then(concrete).apply(boxT))
        assertEquals(mapR, inherited.then(concrete).apply(mapR))
    }

    @Test fun diamondKeepsOneOriginAndOverridesOnlyTheNamedSignature() {
        val a = FunctionDeclaration(id("Root.load(Int)"), "load", int, listOf(int))
        val b = FunctionDeclaration(id("Root.load(String)"), "load", string, listOf(string))
        val override = a.copy(id = id("Child.load(Int)"), overrides = setOf(a.id))
        val model = KFile("Diamond.kt", listOf(
            ClassDeclaration(id("Root"), "Root", declarations = listOf(a, b)),
            ClassDeclaration(id("Left"), "Left", supertypes = listOf(type("Root"))),
            ClassDeclaration(id("Right"), "Right", supertypes = listOf(type("Root"))),
            ClassDeclaration(id("Child"), "Child", supertypes = listOf(type("Left"), type("Right")),
                declarations = listOf(override))
        ))
        val members = TypeSystem(listOf(model)).memberScope(type("Child")).lookup("load")
        assertEquals(listOf(override.id, b.id), members.map { it.declaration.id })
    }
}
