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
            root.resolve("verified").writeText("${snapshot.owner} ${report.target} draft=kotlin.Int")
            exitProcess(0)
        } catch (t: Throwable) {
            t.printStackTrace()
            exitProcess(1)
        }
    }
}
