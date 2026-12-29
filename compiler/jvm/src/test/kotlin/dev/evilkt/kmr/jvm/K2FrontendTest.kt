package dev.evilkt.kmr.jvm

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import kotlin.test.*

class K2FrontendTest {
    @Test fun realFir() {
        val header = Source("catalog.kt", "package local.catalog\nclass Book(val title:String)\nexternal fun load(id: Int): Book")
        val source = Source("Main.kt", "import local.catalog.load as read\nfun title() = read(5).title")
        val input = ModuleInput("sample", "js", listOf(source))
        val result = K2Frontend().analyze(input, listOf(header))
        assertTrue(result.successful, result.diagnostics.toString())
        val fn = result.files.single { it.id == "Main.kt" }.declarations.single() as FunctionDeclaration
        assertEquals(ClassType(SymbolId("kotlin", "kotlin.String")), fn.result)
        assertTrue(result.references.any { it.use.path == "Main.kt" && it.target.path == "catalog.kt" })
        val broken = source.copy(text = source.text.replace(".title", ".missing"))
        val errors = K2Frontend().analyze(input.copy(sources = listOf(broken)), listOf(header))
        assertTrue(errors.diagnostics.any { it.error && it.span?.start == broken.text.indexOf("missing") }, errors.toString())
    }
}
