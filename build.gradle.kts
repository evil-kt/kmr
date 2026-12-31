import groovy.json.JsonOutput
import java.security.MessageDigest
import java.util.HexFormat
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    base
    kotlin("jvm") version "2.5.0" apply false
}

// Source units are independent of the JVM artifacts. Use the same files for both.
data class Fragment(val path: String, val requires: List<String>)
fun fragment(path: String, vararg requires: String) = Fragment(path, requires.toList())

val fragments = linkedMapOf(
    "type" to fragment("type"),
    "model" to fragment("compiler/model", "type"),
    "analysis" to fragment("compiler/analysis", "model"),
    "content" to fragment("compiler/content"),
    "expression" to fragment("compiler/expression", "type"),
    "flow" to fragment("compiler/flow"),
    "lookup" to fragment("compiler/lookup"),
    "incremental" to fragment("compiler/incremental", "model", "lookup"),
    "symbols" to fragment("compiler/symbols", "model"),
    "projection" to fragment("compiler/projection", "model"),
    "sync" to fragment("platform/sync"),
    "session" to fragment("compiler/session", "model", "sync"),
    "publication" to fragment("compiler/publication", "sync"),
    "query" to fragment("ide/query", "type"),
    "editing" to fragment("ide/editing", "symbols"),
    "workspace" to fragment("ide/workspace", "publication")
)

val sourceRoots = fragments.mapValues { (id, fragment) ->
    require(fragment.requires.all { it in fragments }) { "Unknown dependency of $id" }
    file("${fragment.path}/src/commonMain/kotlin").also { require(it.isDirectory) { "Missing $id sources: $it" } }
}
val kmrVersion = providers.gradleProperty("kmrVersion").get()
version = kmrVersion

val kmrSourceManifest = tasks.register("kmrSourceManifest") {
    val json = JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
        "format" to 1,
        "version" to kmrVersion,
        "fragments" to fragments.mapValues { (id, unit) -> mapOf("root" to id, "requires" to unit.requires) }
    ))).replace(Regex("""\[\s*]"""), "[]")
    val output = layout.buildDirectory.file("generated/sources/kmr-sources.json")
    inputs.property("manifest", json)
    outputs.file(output)
    doLast { output.get().asFile.writeText(json + "\n") }
}

val kmrSourcesZip = tasks.register<Zip>("kmrSourcesZip") {
    group = "distribution"
    description = "Bundle selectable common sources, their dependencies and the license."
    archiveBaseName.set("kmr-sources")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from("LICENSE")
    from(kmrSourceManifest)
    for ((id, root) in sourceRoots) {
        from(root) {
            include("**/*.kt")
            into(id)
        }
    }
    val checksum = archiveFile.get().asFile.let { it.resolveSibling(it.name + ".sha256") }
    outputs.file(checksum)
    doLast {
        val file = archiveFile.get().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        checksum.writeText(HexFormat.of().formatHex(digest) + "  " + file.name + "\n")
    }
}
// Host compiler source distribution. These files are compiled against the
// host's official K2, independently of the JVM reference application.
val kmrHostVersion = tasks.register("kmrHostVersion") {
    val destination = layout.buildDirectory.file("generated/k2-sources/kmr-version.txt")
    inputs.property("kmrVersion", kmrVersion)
    outputs.file(destination)
    doLast { destination.get().asFile.writeText(kmrVersion + "\n") }
}
val kmrK2SourcesZip = tasks.register<Zip>("kmrK2SourcesZip") {
    group = "distribution"
    description = "Bundle the native frontend and the minimal common model for an official K2 host."
    archiveBaseName.set("kmr-k2-sources")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from("LICENSE")
    val selected = linkedSetOf<String>()
    fun select(id: String) {
        if (selected.add(id)) fragments.getValue(id).requires.forEach(::select)
    }
    select("analysis")
    for (id in selected) {
        from(sourceRoots.getValue(id)) {
            include("**/*.kt")
            into(id)
        }
    }
    from("compiler/k2/src/main/kotlin") {
        include("**/*.kt")
        into("k2")
    }
    from(kmrHostVersion)
    val checksum = archiveFile.get().asFile.let { it.resolveSibling(it.name + ".sha256") }
    outputs.file(checksum)
    doLast {
        val file = archiveFile.get().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        checksum.writeText(HexFormat.of().formatHex(digest) + "  " + file.name + "\n")
    }
}
tasks.assemble { dependsOn(kmrSourcesZip, kmrK2SourcesZip) }

subprojects {
    group = "com.evil-kt.kmr"
    version = kmrVersion

    val roots = sourceRoots.filterKeys { id ->
        val owner = fragments.getValue(id).path.substringBefore('/')
        path == ":${if (owner == "platform") "compiler" else owner}"
    }.values
    if (roots.isNotEmpty()) pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            sourceSets.getByName("main").kotlin.srcDirs(roots)
        }
    }

    // Only reusable libraries. Neither a standalone frontend nor an IDE plugin
    // should leak onto a consumer's compiler classpath.
    if (path in setOf(":type", ":compiler", ":compiler:k2", ":ide")) {
        val id = "kmr-$name"
        pluginManager.apply("maven-publish")
        pluginManager.withPlugin("java-library") {
            val library = components["java"]
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("kmr") {
                    from(library)
                    artifactId = id
                    pom {
                        name.set("Kotlin MultiRuntime – $id")
                        url.set("https://github.com/evil-kt/kmr")
                        licenses {
                            license {
                                name.set("Apache License, Version 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            }
                        }
                    }
                }
            }
        }
    }
}
