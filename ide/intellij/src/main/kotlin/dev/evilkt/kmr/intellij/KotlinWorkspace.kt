package dev.evilkt.kmr.intellij

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import java.io.File
import com.intellij.openapi.components.Service
import com.intellij.openapi.application.PathManager
import java.security.MessageDigest

/** Track only roots we added. Existing project sources and dependencies always belong to the user. */
@Service(Service.Level.PROJECT)
internal class WorkspaceRoots {
    val owned = mutableMapOf<Module, Set<String>>()
    val content = mutableMapOf<Module, Set<String>>()
    val roots = mutableMapOf<Module, Set<String>>()
}

/**
 * Expose the same detached Kotlin declarations used by a platform compiler to
 * the IDE's own Kotlin plugin. No compiler classes or FIR objects cross processes.
 */
object KotlinWorkspace {
    private const val RUNTIME = "KMR Kotlin runtime"

    private fun runtime(): File {
        val owner = requireNotNull(PluginManagerCore.getPlugin(PluginId.getId("org.jetbrains.kotlin")))
        return owner.pluginPath.resolve("kotlinc/lib/kotlin-stdlib.jar").toFile().also {
            require(it.isFile) { "Cannot find Kotlin standard library in ${owner.pluginPath}" }
        }
    }

    /** Use the same generated source root across IDEs. Never index the compiler's copies of application code. */
    fun headers(root: File, target: String): File {
        require(target.matches(Regex("[A-Za-z0-9_-]+")))
        val path = root.resolve("build/kmr-ide/$target")
        require(path.canonicalFile == root.canonicalFile.resolve("build/kmr-ide/$target")) {
            "Refusing redirected header directory $path"
        }
        return path
    }

    /** Called without the IDE read lock. [files] is a complete set, including removal of retired bindings. */
    fun prepare(root: File, target: String, files: Map<String, ByteArray>): File {
        val folder = headers(root, target)
        val inventory = folder.resolve(".kmr-sources")
        folder.mkdirs()
        require(!java.nio.file.Files.isSymbolicLink(inventory.toPath()))
        val managed = if (inventory.isFile) inventory.readLines().toSet() else emptySet()
        for ((name, bytes) in files) {
            require(name.endsWith(".kt") && name.split('/').all { it.matches(Regex("[a-zA-Z0-9_@.-]+")) && it !in setOf(".", "..") })
            val path = File(folder, name)
            require(path.canonicalFile.toPath().startsWith(folder.canonicalFile.toPath()))
            if (!path.isFile || !bytes.contentEquals(path.readBytes())) {
                check(!path.exists() || name in managed) { "Unmanaged declaration at $path" }
                path.parentFile.mkdirs()
                path.writeBytes(bytes)
            }
        }
        for (name in managed - files.keys) {
            val file = folder.resolve(name)
            require(name.endsWith(".kt") && file.canonicalFile.toPath().startsWith(folder.canonicalFile.toPath()))
            if (file.exists()) check(file.delete())
        }
        if (files.keys != managed || !inventory.isFile)
            inventory.writeText(files.keys.sorted().joinToString("\n"))
        return folder
    }

    /** Editor analysis never writes headers into an application source or build tree. */
    fun analysisRoot(root: File, environment: String): File {
        val raw = root.canonicalPath + "\u0000" + environment
        val key = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()))
        return File(PathManager.getSystemPath(), "kmr/workspaces/$key")
    }

    /** Refresh disk files off EDT and commit all roots together. Preserve existing project SDK and dependencies. */
    fun attach(project: Project, name: String, source: File, headers: File): Module =
        attach(project, name, listOf(source), headers, emptyList())

    fun attach(project: Project, name: String, sources: List<File>, headers: File,
               libraries: List<File>, defaultRuntime: Boolean = true, current: () -> Boolean = { true }): Module {
        require(sources.isNotEmpty() && name.matches(Regex("[a-zA-Z0-9_.-]+")) && name !in setOf(".", ".."))
        val app = ApplicationManager.getApplication()
        check(!app.isReadAccessAllowed) { "Call attach from a background task without a read lock" }
        val stdlib = if (defaultRuntime) VfsUtil.getUrlForLibraryRoot(runtime()) else null
        val extra = libraries.map { require(it.exists()); VfsUtil.getUrlForLibraryRoot(it) }.distinct()
        fun directory(file: File): VirtualFile =
            requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)) { "Missing $file" }
        val projectDir = directory(File(requireNotNull(project.basePath)))
        val sourceRoots = sources.map(::directory).distinct()
        val src = sourceRoots.first()
        val generated = directory(headers)
        generated.refresh(false, true)
        lateinit var result: Module
        app.invokeAndWait {
            check(!project.isDisposed && current()) { "Obsolete workspace revision" }
            WriteAction.run<RuntimeException> {
                val modules = ModuleManager.getInstance(project)
                val candidates = modules.modules.flatMap { module ->
                    com.intellij.openapi.roots.ModuleRootManager.getInstance(module).contentRoots.map { it to module }
                }
                val ownership = project.getService(WorkspaceRoots::class.java)
                val urls = sourceRoots.map { it.url }.toSet()
                val existing = ownership.roots.filter { (m, roots) -> !m.isDisposed && roots.any { it in urls } }.keys
                require(existing.size <= 1) { "Conflicting workspace source roots" }
                val candidate = candidates.filter { VfsUtil.isAncestor(it.first, src, false) && it.second !in ownership.roots }
                    .maxByOrNull { it.first.path.length }?.second
                val named = modules.findModuleByName(name)
                val module = existing.singleOrNull() ?: candidate ?: named?.takeIf { it !in ownership.roots }
                    ?: run {
                        val distinct = if (named == null) name else "$name-${src.url.hashCode().toUInt().toString(16)}"
                        modules.newModule(File(project.basePath, ".idea/$distinct.iml").toPath(), "JAVA_MODULE")
                    }
                val projectModel = ProjectRootManager.getInstance(project)
                // Keep an existing project SDK. Never register an SDK globally on import.
                if (projectModel.projectSdkName == null) {
                    val jdks = ProjectJdkTable.getInstance(project).allJdks.filter { it.sdkType.name == "JavaSDK" }
                    val jdk = jdks.firstOrNull { it.homePath == System.getenv("JAVA_HOME") }
                        ?: jdks.firstOrNull { it.versionString?.contains("\"21.") == true }
                        ?: jdks.firstOrNull()
                    if (jdk != null) projectModel.projectSdk = jdk
                }
                require(sourceRoots.none { folder -> candidates.any { it.first == folder && it.second != module } }) {
                    "Source roots belong to different modules. Register one workspace per module."
                }
                val managed = ownership.owned[module].orEmpty().toMutableSet()
                val content = ownership.content[module].orEmpty().toMutableSet()
                val wanted = (sourceRoots + generated).map { it.url }.toSet()
                ModuleRootModificationUtil.updateModel(module) { model ->
                    for (entry in model.contentEntries) {
                        val stale = entry.sourceFolders.filter { it.url in managed && it.url !in wanted }
                        for (folder in stale) entry.removeSourceFolder(folder)
                        if (entry.url in content && entry.url !in wanted && entry.sourceFolders.isEmpty() &&
                            entry.excludeFolderUrls.isEmpty() && entry.file != projectDir) model.removeContentEntry(entry)
                    }
                    managed.retainAll(wanted)
                    content.retainAll(wanted)
                    if (model.contentEntries.isEmpty() && candidates.isEmpty()) {
                        val root = model.addContentEntry(projectDir)
                        for (relative in listOf("build", ".dart_tool", ".gradle", ".kotlin"))
                            root.addExcludeFolder(projectDir.url + "/" + relative)
                    }
                    for (folder in sourceRoots + generated) {
                        val entry = model.contentEntries.firstOrNull { it.file?.let { f -> VfsUtil.isAncestor(f, folder, false) } == true }
                            ?: model.addContentEntry(folder).also { content += it.url }
                        if (entry.sourceFolders.none { it.file == folder }) {
                            entry.addSourceFolder(folder, false)
                            managed += folder.url
                        }
                        if (folder == src && entry.file == projectDir) {
                            val build = src.url + "/build"
                            if (build !in entry.excludeFolderUrls) entry.addExcludeFolder(build)
                        }
                    }
                    val table = model.moduleLibraryTable
                    val library = table.getLibraryByName(RUNTIME) ?: table.createLibrary(RUNTIME)
                    val hasStdlib = model.orderEntries.filterIsInstance<com.intellij.openapi.roots.LibraryOrderEntry>()
                        .filterNot { it.libraryName == RUNTIME }
                        .any { entry -> entry.library?.getUrls(OrderRootType.CLASSES)?.any { "/kotlin-stdlib" in it } == true }
                    val roots = buildList {
                        if (!hasStdlib && stdlib != null && extra.none { "/kotlin-stdlib" in it }) add(stdlib)
                        addAll(extra)
                        if (model.sdk == null && projectModel.projectSdk == null)
                            add("jrt://" + File(System.getProperty("java.home")).invariantSeparatorsPath + "!/java.base")
                    }
                    if (library.getUrls(OrderRootType.CLASSES).toList() != roots) {
                        val edit = library.modifiableModel
                        for (url in library.getUrls(OrderRootType.CLASSES)) edit.removeRoot(url, OrderRootType.CLASSES)
                        roots.forEach { edit.addRoot(it, OrderRootType.CLASSES) }
                        edit.commit()
                    }
                    if (model.sdk == null) model.inheritSdk()
                }
                ownership.owned[module] = managed
                ownership.content[module] = content
                ownership.roots[module] = urls
                result = module
            }
        }
        return result
    }
}
