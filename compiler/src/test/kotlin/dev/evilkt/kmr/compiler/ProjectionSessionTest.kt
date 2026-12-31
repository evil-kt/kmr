package dev.evilkt.kmr.compiler

import dev.evilkt.kmr.type.*
import kotlin.test.*

class ProjectionSessionTest {
    private val book = LinkName("app", "models", emptyList(), "class", "Book")
    private val text = ClassType(SymbolId("core", "String"))
    private val id = BindingId(ExternalId("one", "window", book), "call")

    @Test fun scopesKeepReceiverAndOverloadsSeparate() {
        val title = ProjectedMember("title", "raw", text)
        val setter = ProjectedMember("size", "number", text, text)
        val a = ProjectionScope(book, listOf(title, setter))
        val b = ProjectionScope(book.copy(name = "Album"), listOf(title))
        assertNotEquals(a.lookup("title").single().declaration.id, b.lookup("title").single().declaration.id)
        assertNull(a.lookup("title").single().writeType)
        assertEquals(text, a.lookup("size").single().writeType)
        assertEquals(listOf("title"), a.lookup(NameQuery("ti",true)).map { it.name })
        val overloaded = ProjectionScope(book, listOf(title, title.copy(discriminator = "other")))
        assertEquals(2, overloaded.lookup("title").size)
        assertNull(overloaded.single("title"))
        assertFailsWith<IllegalArgumentException> { ProjectionScope(book,listOf(title,title)) }
    }

    @Test fun queriesAreBindingAndEnvironmentSpecificAndOnlyCacheCompletedAnswers() {
        val s = ProjectionSession<String,String>("one","window",2)
        assertEquals("ok", s.resolve(id,"x", { "miss" }, { if (it == "miss") "ok" else null }))
        assertEquals("ok", s.resolve(id,"x",{ error("cached") }))
        assertEquals("retry",s.resolve(id,"y",{"retry"},reusable={ false }))
        assertEquals("fixed",s.resolve(id,"y",{"fixed"}))
        assertEquals("other",s.resolve(id.copy(entry="setter"),"x",{"other"}))
        assertEquals("evicted",s.resolve(id,"x",{"evicted"}))
        assertFailsWith<IllegalArgumentException> {
            s.resolve(id.copy(source=id.source.copy(variant="worker")),"x",{error("wrong target")})
        }
        assertFailsWith<IllegalStateException> { s.resolve(id,"bad",{error("host unavailable")}) }
        assertEquals("ok",s.resolve(id,"bad",{"ok"}))
    }

    @Test fun aReadRefreshesTheEntryBeforeEviction() {
        val session = ProjectionSession<String, String>("one", "window", 2)
        session.resolve(id, "a", { "original" })
        session.resolve(id, "b", { "older" })
        assertEquals("original", session.resolve(id, "a", { error("Expected a cache hit") }))
        session.resolve(id, "c", { "third" })
        assertEquals("original", session.resolve(id, "a", { error("Reading a must refresh it") }))
        assertEquals("new", session.resolve(id, "b", { "new" }))
    }

    @Test fun replacementAndRemovalDropOnlyAffectedLookups() {
        val index = LookupIndex<String>()
        val a = LookupName("a","title")
        val b = LookupName("b","title")
        index.replace("one",listOf(a,a,b))
        index.replace("two",listOf(b))
        index.replace("one",listOf(a))
        assertEquals(setOf("two"),index.users(setOf(b)))
        index.remove("two")
        assertEquals(setOf("one"),index.users(listOf(a,b)))
        assertTrue(index.users(listOf(b)).isEmpty())
    }
}
