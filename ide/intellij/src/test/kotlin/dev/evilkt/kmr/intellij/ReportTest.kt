package dev.evilkt.kmr.intellij

import kotlin.test.*

class ReportTest {
    private val target = Span("Catalog.kt", 20, 62)
    private val use = Reference(Span("Use.kt", 0, 4), target)
    private val report = Report("kjs", listOf(Signature("book", "Book", target, listOf("title"))),
        emptyList(), listOf(use))

    @Test fun matchesExactReceiverAndSourceFile() {
        assertEquals(listOf("title"), report.membersAt("Use.kt", "book().ti", 6))
        assertEquals(listOf("title"), report.membersAt("Use.kt", "book.", 4))
        assertTrue(report.membersAt("Else.kt", "book.", 4).isEmpty())
        assertTrue(report.membersAt("Use.kt", "book(1).", 7).isEmpty())
    }

    @Test fun rejectsAmbiguousLocations() {
        val ambiguous = report.copy(references = listOf(use, use.copy(target = Span("Other.kt", 1, 2))))
        assertTrue(ambiguous.membersAt("Use.kt", "book.", 4).isEmpty())
    }
}
