package dev.evilkt.kmr.ide

import dev.evilkt.kmr.compiler.*
import kotlin.test.*

class WorkspaceTest {
    private val go = EnvironmentId("/a", "one", "kgo", "linux")
    private val dart = go.copy(target = "kdart", variant = "vm")
    private val shared = "/a/Shared.kt"

    @Test fun switchesInvalidateOverlappingRequestsOnly() {
        val index = Workspace<String>()
        val first = index.begin(go, setOf(shared, "/a/Go.kt"))
        assertTrue(index.publish(first, "Go"))
        val other = index.begin(dart.copy(root = "/b"), setOf("/b/Shared.kt"))
        assertTrue(index.publish(other, "unrelated"))
        val next = index.begin(dart, setOf(shared))
        assertNull(index[shared])
        assertNull(index["/a/Go.kt"])
        assertFalse(index.publish(first, "stale Go"))
        assertTrue(index.publish(next, "Dart"))
        assertEquals("Dart", index[shared])
        assertEquals("unrelated", index["/b/Shared.kt"])
        val back = index.begin(go, setOf(shared))
        index.cancel(first)
        assertTrue(index.publish(back, "fresh Go"))
        assertFalse(index.publish(next, "late Dart"))
    }

    @Test fun staleAmbiguousOrConflictingEditsAreRejectedBeforeAnyWrite() {
        val data = mapOf("x" to DocumentVersion(4, "val a = old + old"))
        val key = ExternalId("kjs", "dev", LinkName("mod", "lib.ts", listOf("Book"), "property", "old"))
        val use = Usage(key, Span("x", 8, 11), "old")
        val other = use.copy(range = Span("x", 14, 17))
        val rule = SpellingRule { _, name -> name }
        val proposal = SourceLinks(listOf(use, other)).preview("x", 9, "new", data, rule)
        assertEquals("val a = new + new", proposal.changes["x"])
        assertEquals("val a = old + old", data["x"]?.text)
        assertFailsWith<IllegalStateException> { proposal.verify { data[it]?.copy(stamp = 5) } }
        assertFailsWith<IllegalArgumentException> {
            val ambiguous = other.copy(id = key.copy(variant = "prod"))
            SourceLinks(listOf(use, other, ambiguous)).preview("x", 8, "new", data, rule)
        }
        assertFailsWith<IllegalArgumentException> {
            EditPreview.prepare(data, proposal.edits + TokenEdit(Span("x", 9, 11), "ld", "v"))
        }
    }
}
