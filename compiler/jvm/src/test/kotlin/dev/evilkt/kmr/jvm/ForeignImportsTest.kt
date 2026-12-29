package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.Source
import kotlin.test.*

class ForeignImportsTest {
    @Test fun rootPackageClassifiersDoNotAcquireALeadingDot() {
        KotlinSourceSession().use { session ->
            val files = session.files(listOf(
                Source("Rules.kt", "import palette.*\nfun tone() = Ink.blue"),
                Source("Imported.kt", "import palette.Ink\nfun tone() = Ink.blue"),
                Source("Other.kt", "package demo\nfun tone() = Ink.blue"),
            ))
            val classes = mapOf("Ink" to "root", "palette.Ink" to "imported", "demo.Ink" to "own")
            assertEquals("root", files.getValue("Rules.kt").importedClassifier("Ink", classes))
            assertEquals("imported", files.getValue("Imported.kt").importedClassifier("Ink", classes))
            assertEquals("own", files.getValue("Other.kt").importedClassifier("Ink", classes))
            assertNull(files.getValue("Rules.kt").importedClassifier("Other", mapOf(".Other" to "invalid")))
        }
    }

    @Test fun aliasesAreFileLocalAndSourceOffsetsAreUtf16() {
        KotlinSourceSession().use { session ->
            val source = Source("Item.kt", """
                // 📚 import remote.ghost.Book
                import remote.book.Row as Book
                import remote.ui.*
                import kotlin.collections.List
                fun build() = Book(1, title = "import remote.fake.Name") { it.caption }
            """.trimIndent())
            val other = Source("Other.kt", "fun other() = Book(2)")
            val files = session.files(listOf(source, other))
            val uses = collectForeignUses(files.values, setOf("remote"))
            assertEquals(listOf("remote.book.Row", "remote.ui"), uses.imports.map { it.path })
            val first = uses.imports.first()
            assertEquals("import remote.book.Row as Book",
                source.text.substring(first.origin.start, first.origin.end))
            assertTrue(uses.imports.last().wildcard)
            assertTrue("caption" in uses.selectors)
            assertFalse("Book" in uses.wildcardNames.getValue("remote.ui"))
            assertTrue("Row" in uses.wildcardNames.getValue("remote.ui"))
            val call = uses.calls.single { it.name == "Row" }
            assertEquals(listOf("title"), call.named)
            assertEquals(1, call.positional)
            assertTrue(call.trailingLambda)
            assertTrue(uses.calls.any { it.name == "Book" })
            assertEquals("target", files.getValue("Item.kt").importedClassifier("Book", mapOf(
                "remote.book.Row" to "target", "remote.ui.Book" to "wrong")))
            val edited = session.files(listOf(source.copy(text = source.text.replace("Book(1", "Book(42")), other))
            assertSame(files["Other.kt"], edited["Other.kt"])
            assertTrue(uses.covers(collectForeignUses(edited.values, setOf("remote"))))
            assertFalse(uses.covers(uses.copy(selectors = uses.selectors + "author")))
            val plain = Source("Plain.kt","import remote.book.Row\nfun model() = localName")
            fun request(value: Source) = collectForeignUses(session.files(listOf(value)).values, setOf("remote"))
            val firstRequest = request(plain)
            assertTrue(firstRequest.covers(request(plain.copy(text = plain.text.replace("localName","renamed")))))
        }
    }
}
