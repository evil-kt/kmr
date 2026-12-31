package dev.evilkt.kmr.intellij

import com.google.gson.JsonParser
import com.google.gson.JsonParseException
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import java.io.File
import dev.evilkt.kmr.ide.AnalysisTicket
import dev.evilkt.kmr.ide.EnvironmentId
import dev.evilkt.kmr.ide.Workspace

internal data class Tracked(val file: VirtualFile, val document: Document) {
    private val stamp = document.modificationStamp
    private val url = file.url
    private val vfsStamp = file.modificationStamp
    fun current() = file.isValid && file.url == url && file.modificationStamp == vfsStamp &&
        document.modificationStamp == stamp
}

internal data class Snapshot(
    val config: File, val inputs: Map<String, Tracked>, val edits: Map<String, String>, val host: String,
    val environment: EnvironmentId = EnvironmentId(config.parent, config.name, "jvm", "default"),
    val engine: String = "standard", val roots: List<File> = emptyList(), val libraries: List<File> = emptyList(),
    val foreignEdits: Map<String, String> = emptyMap()
) {
    fun current() = inputs.values.all { it.current() }
}

internal data class Published(val input: Snapshot, val report: Report)

@Service(Service.Level.PROJECT)
class ChecksService {
    private val workspace = Workspace<Published>()

    internal fun begin(input: Snapshot) = workspace.begin(input.environment,
        input.edits.keys.mapTo(linkedSetOf()) { input.inputs.getValue(it).file.path })
    internal fun active(ticket: AnalysisTicket) = workspace.accepts(ticket)
    internal fun cancel(ticket: AnalysisTicket) = workspace.cancel(ticket)
    internal fun publish(ticket: AnalysisTicket, input: Snapshot, report: Report): Boolean =
        input.current() && ticket.id == input.environment && report.target == input.environment.target &&
            workspace.publish(ticket, Published(input, report), report.diagnostics.none { it.error })

    internal fun current(file: VirtualFile): Pair<String, Published>? {
        val data = workspace[file.path] ?: return null
        val path = data.input.edits.keys.singleOrNull { data.input.inputs[it]?.file == file } ?: return null
        return if (data.input.current()) path to data else null
    }
}

private fun configurations(project: Project, active: VirtualFile): List<VirtualFile> {
    val root = File(requireNotNull(project.basePath)).canonicalFile
    // Support the former Go manifest while migrating projects, without
    // registering older JVM or Dart configurations in the KMR host.
    fun isManifest(file: VirtualFile): Boolean {
        val name = file.name
        if (name == "kmr.json" || name.matches(Regex("kmr[.][a-zA-Z0-9_-]+[.]json"))) return true
        if (name !in setOf("kcore.json", "kcore.go.json")) return false
        if (!File(file.path).canonicalFile.toPath().startsWith(root.toPath())) return false
        return runCatching {
            val config = JsonParser.parseString(com.intellij.openapi.vfs.VfsUtilCore.loadText(file)).asJsonObject
            config["engine"]?.asString == "kgo" && config["target"]?.asString == "kgo"
        }.getOrDefault(false)
    }
    val folder = generateSequence(active.parent) { it.parent }
        .takeWhile { File(it.path).canonicalFile.toPath().startsWith(root.toPath()) }
        .firstOrNull { dir -> dir.children.any(::isManifest) }
        ?: error("No KMR configuration between the current file and project root")
    val relative = File(active.path).relativeTo(File(folder.path)).invariantSeparatorsPath
    return folder.children.filter {
        isManifest(it) &&
            File(it.path).canonicalFile.toPath().startsWith(root.toPath()) &&
            JsonParser.parseString(com.intellij.openapi.vfs.VfsUtilCore.loadText(it)).asJsonObject
                .getAsJsonArray("sources")?.any { entry -> entry.asString == relative } == true
    }.sortedBy { it.name }.also { require(it.isNotEmpty()) { "Source is not in a KMR module" } }
}

internal fun capture(project: Project, active: VirtualFile, manifest: VirtualFile): Snapshot {
    val folder = manifest.parent
    val manager = FileDocumentManager.getInstance()
    val files = mutableMapOf<String, Tracked>()
    val edits = mutableMapOf<String, String>()
    fun track(path: String): Tracked {
        require(path.split('/').none { it == ".." || it == "." || it.isEmpty() } && '\\' !in path)
        val file = requireNotNull(folder.findFileByRelativePath(path)) { "Missing $path" }
        require(File(file.path).canonicalFile.toPath().startsWith(File(folder.path).canonicalFile.toPath()))
        val doc = requireNotNull(manager.getDocument(file)) { "Cannot open $path" }
        return Tracked(file, doc).also { files[path] = it }
    }
    val config = track(manifest.name)
    require(!manager.isDocumentUnsaved(config.document)) { "Save kmr.json before running analysis" }
    val json = JsonParser.parseString(config.document.text).asJsonObject
    val liveGo = json["engine"]?.asString == "kgo" && json["target"]?.asString == "kgo"
    val foreignEdits = mutableMapOf<String, String>()
    // kgo now gets bindings from its own module planner. A saved kgobind
    // snapshot can be stale or absent, including when switching build tags.
    if (!liveGo) json.getAsJsonArray("bindings")?.forEach {
        require(!manager.isDocumentUnsaved(track(it.asString).document)) { "Save binding files first" }
    }
    json.getAsJsonArray("foreignSources")?.forEach {
        val path = it.asString
        val doc = track(path).document
        if (manager.isDocumentUnsaved(doc)) {
            require(liveGo && path.endsWith(".go")) { "Save foreign sources before synchronization" }
            foreignEdits[path] = doc.text
        }
    }
    val owners = mutableSetOf<String>()
    for (item in requireNotNull(json.getAsJsonArray("sources")) { "Missing sources in kmr.json" }) {
        val path = item.asString
        val tracked = track(path)
        val psi = requireNotNull(PsiManager.getInstance(project).findFile(tracked.file))
        val snapshot = requireNotNull(KotlinHost.read(psi)) { "Expected one Kotlin PSI owner for $path" }
        check(snapshot.text == tracked.document.text) { "PSI is out of date for $path" }
        owners.add(snapshot.owner)
        edits[path] = snapshot.text
    }
    require(edits.keys.any { files[it]?.file == active }) { "Current file is outside the selected module" }
    val base = File(folder.path).canonicalFile
    fun paths(key: String): List<File> = json.getAsJsonArray(key)?.map {
        val path = base.resolve(it.asString).canonicalFile
        require(path.toPath().startsWith(base.toPath()) && path.exists()) { "Invalid $key entry" }
        path
    }.orEmpty()
    val id = EnvironmentId(base.path, json["name"]?.asString ?: base.name,
        json["target"].asString, json["variant"]?.asString ?: "default")
    val engine = json["engine"]?.asString ?: "standard"
    require(engine == "standard" || engine == id.target && engine in setOf("kgo", "kdart"))
    val roots = paths("sourceRoots").ifEmpty { listOf(base) }
    require(roots.all { it.isDirectory })
    return Snapshot(File(manifest.path), files, edits, owners.single(), id, engine, roots, paths("analysisLibraries"), foreignEdits)
}

class AnalyzeAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null &&
            e.getData(CommonDataKeys.VIRTUAL_FILE)?.extension == "kt" && KotlinHost.EP.extensionList.size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val active = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val input = try {
            val options = configurations(project, active)
            val index = if (options.size == 1) 0 else Messages.showChooseDialog(project,
                "Choose the module and environment for this file", "KMR Environment", null,
                options.map { it.name }.toTypedArray(), options.first().name)
            if (index < 0) return
            capture(project, active, options[index])
        } catch (error: JsonParseException) {
            return Messages.showErrorDialog(project, error.message, "Invalid kmr.json")
        } catch (error: ClassCastException) {
            return Messages.showErrorDialog(project, "Expected lists of source and binding paths", "Invalid kmr.json")
        } catch (error: IllegalArgumentException) {
            return Messages.showErrorDialog(project, error.message, "KMR")
        } catch (error: IllegalStateException) {
            return Messages.showErrorDialog(project, error.message, "KMR")
        }
        val service = project.getService(ChecksService::class.java)
        val ticket = service.begin(input)
        val origins = project.getService(SourceOrigins::class.java)
        val slot = input.environment.root + "/" + input.environment.module
        origins.remove(slot)
        object : Task.Backgroundable(project, "Analyzing KMR module", true) {
            private lateinit var result: Report
            override fun run(indicator: ProgressIndicator) {
                fun active() = !project.isDisposed && !indicator.isCanceled && service.active(ticket) && input.current()
                result = Worker.analyze(input.config, input.edits + input.foreignEdits, input.engine) { !active() }
                if (!active() || result.target != ticket.id.target) return
                // The classpath and generated roots are isolated from normal build outputs.
                if (result.diagnostics.none { it.error } && input.roots.isNotEmpty() &&
                    com.intellij.ide.plugins.PluginManagerCore.getPlugin(
                        com.intellij.openapi.extensions.PluginId.getId("org.jetbrains.kotlin"))?.isEnabled == true) {
                    val root = KotlinWorkspace.analysisRoot(input.config.parentFile, ticket.id.toString())
                    val generated = KotlinWorkspace.prepare(root, "headers",
                        result.headers.orEmpty().mapValues { it.value.toByteArray() })
                    val name = ticket.id.module.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
                    KotlinWorkspace.attach(project, "KMR-$name", input.roots, generated,
                        input.libraries, defaultRuntime = input.engine != "kgo", current = ::active)
                    origins.publish(generated, result.origins(input), environment = slot, current = ::active)
                }
            }
            override fun onSuccess() {
                if (project.isDisposed || !service.publish(ticket, input, result)) return
                DaemonCodeAnalyzer.getInstance(project).restart(this)
                val errors = result.diagnostics.filter { it.error }
                val details = if (errors.isEmpty()) {
                    result.declarations.filter { it.origin?.path in input.edits }.take(18)
                        .joinToString("\n") { it.name + (it.type?.let { t -> " → $t" } ?: "") }
                } else errors.take(8).joinToString("\n") { it.message }
                Messages.showInfoMessage(project, details, "KMR · ${input.host} · ${result.target}")
            }
            override fun onCancel() = service.cancel(ticket)
            override fun onThrowable(error: Throwable) {
                if (!service.active(ticket)) return
                service.cancel(ticket)
                if (!project.isDisposed) Messages.showErrorDialog(project, error.message ?: error.toString(), "KMR")
            }
        }.queue()
    }
}
