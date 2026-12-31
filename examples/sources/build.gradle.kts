import groovy.json.JsonSlurper
import java.util.zip.ZipFile

plugins { kotlin("multiplatform") version "2.5.0" }

// A standalone consumer. The only input from KMR is a pinned source ZIP.
val archive = file(providers.gradleProperty("kmrArchive").getOrElse(
    "../../build/distributions/kmr-sources-0.1.0-kjs.5-SNAPSHOT.zip"
))
require(archive.isFile) { "Build kmrSourcesZip first or pass -PkmrArchive=/path/to/kmr-sources.zip" }
val manifest = ZipFile(archive).use { zip ->
    val entry = requireNotNull(zip.getEntry("kmr-sources.json"))
    zip.getInputStream(entry).use { JsonSlurper().parse(it) as Map<*, *> }
}
require(manifest["format"] == 1)
val fragments = manifest["fragments"] as Map<*, *>
val modules = providers.gradleProperty("kmrModules").getOrElse("editing,projection,session")
val selected = linkedSetOf<String>()
val visiting = mutableSetOf<String>()
fun select(name: String) {
    if (name in selected) return
    require(visiting.add(name)) { "Cyclic source dependency: $name" }
    val unit = requireNotNull(fragments[name] as? Map<*, *>) { "Unknown KMR source module: $name" }
    for (dependency in unit["requires"] as List<*>) select(dependency as String)
    visiting.remove(name)
    selected.add(name)
}
if (modules == "all") fragments.keys.forEach { select(it as String) }
else modules.split(',').forEach { select(it.trim()) }

val extractKmrSources = tasks.register<Sync>("extractKmrSources") {
    inputs.property("modules", selected.sorted())
    inputs.file(archive)
    from(zipTree(archive)) {
        for (id in selected) {
            val root = (fragments[id] as Map<*, *>)["root"] as String
            require(root.matches(Regex("[a-z][a-z0-9-]*")))
            include("$root/**/*.kt")
        }
    }
    duplicatesStrategy = DuplicatesStrategy.FAIL
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("kmr/commonMain"))
}

kotlin {
    jvmToolchain(21)
    jvm()
    js { nodejs() }
    sourceSets {
        commonMain { kotlin.srcDir(extractKmrSources) }
        if ("sync" in selected) {
            jvmMain { kotlin.srcDir("actual/jvm") }
            jsMain { kotlin.srcDir("actual/js") }
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        if ("session" in selected) commonTest { kotlin.srcDir("checks") }
    }
}
