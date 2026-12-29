package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import kotlin.test.*

class PropertySnapshotTest {
    private fun analyze(code: String, extra: String = "") = K2Frontend().analyze(
        ModuleInput("sample", "test", listOf(Source("Example.kt", code), Source("Extra.kt", extra))), emptyList())

    @Test fun privateDelegatesComputedGettersAndBoundReferences() {
        val code = """
            import kotlin.reflect.*
            class ReadWrite<T>(var value: T) {
                operator fun getValue(owner: Any?, key: KProperty<*>) = value
                operator fun setValue(owner: Any?, key: KProperty<*>, v: T) { value = v }
            }
            class Box(val input: KMutableProperty0<String>) {
                private var count by ReadWrite(2)
                private val twice get() = count * 2
                private var line by input
                fun action() = ::count
                fun read() = this::twice
            }
            val externalRef = ::shared
            val unbound = Other::value
        """.trimIndent()
        val result = analyze(code, "var shared: String? = null\nclass Other(val value: String)")
        assertTrue(result.successful, result.diagnostics.toString())
        fun Span.text() = code.substring(start, end)
        val box = result.files.first { it.id == "Example.kt" }.declarations.single { it.name == "Box" } as ClassDeclaration
        assertFalse(box.declarations.any { it.name == "count" })
        val fields = result.properties.associateBy { it.name }
        val count = fields.getValue("count")
        assertEquals("kotlin.Int", (count.type as ClassType).classifier.key)
        val delegate = assertNotNull(count.delegate)
        assertEquals("ReadWrite(2)", delegate.expression.text())
        assertEquals("ReadWrite.getValue", delegate.getValue?.callable)
        assertEquals("ReadWrite.setValue", delegate.setValue?.callable)
        assertNotNull(delegate.setValue?.target)
        assertTrue(fields.getValue("twice").explicitGetter)
        assertTrue(fields.getValue("line").delegate!!.type.propertyReferenceType()!!.writable)
        val refs = result.propertyReferences.associateBy { it.use.text() }
        assertEquals(setOf("::count", "this::twice", "::shared", "Other::value"), refs.keys)
        val ref = refs.getValue("::count")
        assertTrue(ref.type.writable)
        assertEquals(count.origin, ref.target)
        assertEquals(count.type, ref.type.value)
        assertFalse(refs.getValue("this::twice").type.writable)
        assertIs<NullableType>(refs.getValue("::shared").type.value)
        assertEquals("Extra.kt", refs.getValue("::shared").target?.path)
        assertEquals(1, refs.getValue("Other::value").type.receivers.size)
        assertTrue(result.references.any { it.target == count.origin && it.use.start >= ref.use.start && it.use.end <= ref.use.end })
    }

    @Test fun typedDelegatesAndResolvedLibraryCalls() {
        val result = analyze("""
            import kotlin.reflect.KMutableProperty0
            fun update(input: KMutableProperty0<List<String>>) {
                var items by input
                items = items + "hi"
                val copy = listOf(items.size)
                input.set(emptyList())
                val last = input.get()
            }
        """.trimIndent())
        assertTrue(result.successful, result.diagnostics.toString())
        assertEquals("kotlin.setValue", result.properties.first { it.name == "items" }.delegate?.setValue?.callable)
        val targets = result.libraryAccesses.map { it.callable }
        assertTrue("kotlin.collections.plus" in targets, targets.toString())
        assertTrue("kotlin.collections.List.size" in targets, targets.toString())
        assertTrue("kotlin.collections.emptyList" in targets, targets.toString())
        assertTrue("kotlin.reflect.KMutableProperty0.set" in targets, targets.toString())
    }

    @Test fun brokenDelegatesReportDiagnostics() {
        val result = analyze("class Broken { var value by missing(); val link = ::unknown }")
        assertFalse(result.successful)
        assertTrue(result.diagnostics.any { it.error })
    }

    @Test fun providerAndSetterVisibility() {
        val result = analyze("""
            import kotlin.reflect.*
            class SourceDelegate {
                operator fun provideDelegate(x: Any?, p: KProperty<*>) = lazy { 5 }
            }
            class Box {
                val value by SourceDelegate()
                var locked = 3
                    private set
            }
            fun ref(box: Box) = box::locked
        """.trimIndent())
        assertTrue(result.successful, result.diagnostics.toString())
        val delegate = result.properties.single { it.name == "value" }.delegate!!
        assertEquals("SourceDelegate.provideDelegate", delegate.provideDelegate?.callable)
        assertNotNull(delegate.getValue)
        assertNull(delegate.setValue)
        assertFalse(result.propertyReferences.single().type.writable)
    }
}
