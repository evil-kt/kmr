package dev.evilkt.kmr.compiler

import kotlin.test.*

class ContentTest {
    private val child = ContentSlot("child", ContentKind.SINGLE, "Node", true)
    private val title = ContentSlot("title", ContentKind.SINGLE, "Heading", true)
    private val rows = ContentSlot("items", ContentKind.MANY, "Node", false)
    private val build = ContentSlot("itemBuilder", ContentKind.BUILDER, "Node", true, listOf("Context", "Int"))
    private val directNames = setOf("child", "children")

    @Test fun selectsPrimaryContentOnlyIfOtherInputsAreOptional() {
        assertSame(child, ContentShape(listOf(child), directNames).direct)
        assertSame(build, ContentShape(listOf(build, child.copy(required = false)), directNames).direct)
        assertNull(ContentShape(listOf(child, title), directNames).direct)
    }

    @Test fun bindsSlotsInCallOrderAndChecksRequiredInputs() {
        val shape = ContentShape(listOf(title, rows), directNames)
        val args = listOf("items" to 1, "title" to 2)
        assertEquals(listOf(rows to 1, title to 2), shape.bind(emptySet(), args))
        assertFailsWith<IllegalArgumentException> { shape.bind(emptySet(), args.take(1)) }
        assertFailsWith<IllegalArgumentException> { shape.bind(setOf("title"), args) }
        assertFailsWith<IllegalArgumentException> { shape.bind(emptySet(), args + ("title" to 3)) }
        assertFailsWith<IllegalArgumentException> { shape.bind(emptySet(), args + ("missing" to 3)) }
    }
}
