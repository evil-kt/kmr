package dev.evilkt.kmr.intellij

import com.intellij.openapi.application.ModernApplicationStarter
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lang.LanguageAnnotators
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.openapi.project.ProjectManager
import com.intellij.psi.PsiFileFactory
import java.io.File
import kotlin.system.exitProcess

class Probe : ModernApplicationStarter() {
    override suspend fun start(args: List<String>) {
        try {
            val root = File(args.last())
            check(ActionManager.getInstance().getAction("KMR.Analyze") is AnalyzeAction)
            val original = root.resolve("Main.kt").readText()
            val overlay = original + "\nfun draft() = selected().title.length\n"
            val snapshot = ReadAction.computeBlocking<DocumentSnapshot, RuntimeException> {
                val project = ProjectManager.getInstance().defaultProject
                val type = FileTypeManager.getInstance().getFileTypeByFileName("Main.kt")
                val psi = PsiFileFactory.getInstance(project).createFileFromText("Main.kt", type, overlay)
                check(LanguageAnnotators.INSTANCE.allForLanguage(psi.language).any { it is Checks })
                check(GotoDeclarationHandler.EP_NAME.extensionList.any { it is Navigation })
                check(CompletionContributor.forLanguage(psi.language).any { it is Members })
                val highlighter = SyntaxHighlighterFactory.getSyntaxHighlighter(psi.language, project, null)
                val lexer = highlighter.highlightingLexer
                lexer.start("fun greet() = 42")
                check(lexer.tokenText == "fun" && highlighter.getTokenHighlights(lexer.tokenType!!).isNotEmpty())
                requireNotNull(KotlinHost.read(psi)) {
                    "No unique Kotlin owner for ${psi.javaClass} (${KotlinHost.EP.extensionList})"
                }
            }
            check("draft" in snapshot.declarations)
            val report = Worker.analyze(root.resolve("kmr.json"), mapOf("Main.kt" to snapshot.text))
            check(report.diagnostics.none { it.error }) { report.diagnostics.toString() }
            check(report.declarations.single { it.name == "draft" }.type == "kotlin.Int")
            check("title" in report.declarations.single { it.name == "selected" }.members)
            val dot = overlay.indexOf(".title")
            check("title" in report.membersAt("Main.kt", overlay, dot))
            check(report.references.any { it.use.path == "Main.kt" && it.target.path == "Main.kt" })
            val document = EditorFactory.getInstance().createDocument(overlay)
            val file = LightVirtualFile("Main.kt", overlay)
            val input = Snapshot(root.resolve("kmr.json"), mapOf("Main.kt" to Tracked(file, document)),
                mapOf("Main.kt" to overlay), snapshot.owner,
                dev.evilkt.kmr.ide.EnvironmentId(root.path, "probe", report.target, "default"))
            val cache = ChecksService()
            val first = cache.begin(input)
            val next = cache.begin(input)
            check(!cache.publish(first, input, report))
            check(cache.publish(next, input, report))
            check(cache.current(file) != null)
            check(ActionManager.getInstance().getAction("KMR.RenameExternal") is RenameExternal)
            val alternate = root.resolve("kmr.jvm.json")
            alternate.writeText("""{"name":"probe","target":"jvm","sources":["Main.kt"]}""")
            val other = input.copy(config = alternate, environment = input.environment.copy(target = "jvm"))
            val jvm = cache.begin(other)
            check(cache.current(file) == null && !cache.publish(next, input, report))
            val rejected = Worker.analyze(alternate, input.edits)
            check(rejected.diagnostics.any { it.error } && cache.publish(jvm, other, rejected))
            check(cache.current(file)?.second?.report?.target == "jvm")
            val restored = cache.begin(input)
            check(cache.publish(restored, input, report))
            check(cache.current(file)?.second?.report?.diagnostics?.none { it.error } == true)
            println("PASS same Kotlin PSI document switched kjs -> jvm -> kjs without stale rules")
            val app = ApplicationManager.getApplication()
            app.invokeAndWait {
                WriteCommandAction.runWriteCommandAction(ProjectManager.getInstance().defaultProject, Runnable {
                    document.insertString(0, "// newer\n")
                })
            }
            check(cache.current(file) == null)
            check(original == root.resolve("Main.kt").readText())
            if (System.getenv("KMR_SMOKE_KGO") == "1") checkGoDocuments(root.resolve("mixed"))
            root.resolve("verified").writeText("${snapshot.owner} ${report.target} draft=kotlin.Int")
            exitProcess(0)
        } catch (t: Throwable) {
            t.printStackTrace()
            exitProcess(1)
        }
    }
}

/** Opt-in integration with the Go worker. Keep the two in-memory documents
 * different from both the saved source and the (deliberately missing) old header. */
private fun checkGoDocuments(root: File) {
    val go = root.resolve("values/api.go")
    go.parentFile.mkdirs()
    val kotlin = root.resolve("Main.kt")
    val config = root.resolve("kmr.go.json")
    root.resolve("go.mod").writeText("module example.test/editor\n\ngo 1.26.0\n")
    config.writeText("""{"target":"kgo","engine":"kgo","sources":["Main.kt"],
        "bindings":["kgobind.json"],"foreignSources":["values/api.go"]}""")
    val original = "package values\nfunc Echo(n string) string {return n}\n"
    val saved = "import go.example.test.editor.values.echo\nfun draft() = echo(\"A\")\n"
    go.writeText(original)
    kotlin.writeText(saved)
    val vfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
    val files = listOf(go, kotlin, config).map { requireNotNull(vfs.refreshAndFindFileByIoFile(it)) }
    val project = ProjectManager.getInstance().defaultProject
    lateinit var input: Snapshot
    ApplicationManager.getApplication().invokeAndWait {
        val docs = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        val goDoc = requireNotNull(docs.getDocument(files[0]))
        val ktDoc = requireNotNull(docs.getDocument(files[1]))
        WriteCommandAction.runWriteCommandAction(project, Runnable {
            goDoc.setText(original.replace("string", "int"))
            ktDoc.setText(saved.replace("\"A\"", "42"))
        })
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        input = capture(project, files[1], files[2])
        check(input.foreignEdits["values/api.go"] == goDoc.text && input.edits["Main.kt"] == ktDoc.text)
    }
    val report = Worker.analyze(input.config, input.edits + input.foreignEdits, input.engine)
    check(report.diagnostics.none { it.error }) { report.diagnostics }
    check(report.declarations.single { it.name == "draft" }.type == "kotlin.Int")
    check(report.origins(input).any { it.file.canonicalFile == go.canonicalFile && it.name == "Echo" })
    val cache = ChecksService()
    check(cache.publish(cache.begin(input), input, report))
    val docs = input.inputs.mapValues { (_, source) ->
        dev.evilkt.kmr.ide.DocumentVersion(source.document.modificationStamp, source.document.text)
    }
    val at = input.edits.getValue("Main.kt").lastIndexOf("echo")
    val external = requireNotNull(report.external)
    val token = requireNotNull(external.bindingAt("Main.kt", at)?.origin?.location)
    check(token.path == "values/api.go" && token.start == original.indexOf("Echo"))
    val preview = PlatformEdits.plan(external, docs, "Main.kt", at, "Reply")
    check(preview.changes["Main.kt"] == input.edits.getValue("Main.kt").replace("echo", "reply"))
    check(preview.changes["values/api.go"] == input.foreignEdits.getValue("values/api.go").replace("Echo", "Reply"))
    check(cache.current(files[1]) != null)
    ApplicationManager.getApplication().invokeAndWait {
        WriteCommandAction.runWriteCommandAction(project, Runnable {
            input.inputs.getValue("values/api.go").document.insertString(0, "// edited again\\n")
        })
    }
    check(cache.current(files[1]) == null)
    check(runCatching { preview.verify { path ->
        input.inputs[path]?.document?.let { dev.evilkt.kmr.ide.DocumentVersion(it.modificationStamp, it.text) }
    } }.isFailure)
    println("PASS Kotlin call -> Go declaration, rename preview and invalidation on next Go edit")
    check(go.readText() == original && kotlin.readText() == saved && !root.resolve("kgobind.json").exists())
    println("PASS unsaved Kotlin + Go documents, fresh binding, source origin and no file writes")
}
