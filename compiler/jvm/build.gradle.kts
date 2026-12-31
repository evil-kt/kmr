plugins {
    kotlin("jvm")
    application
}

// The JVM host already gets the matching parser in kotlin-compiler-embeddable.
kotlin {
    jvmToolchain(21)
    sourceSets.main { kotlin.srcDir("../syntax/src/shared/kotlin") }
}

// Keep the optional parser runtime on this application's CLI/test classpaths.
// Composite-build consumers using the default compiler need no extra repository.
val syntaxRuntime = configurations.create("syntaxRuntime") { isTransitive = false }
configurations.runtimeClasspath { extendsFrom(syntaxRuntime) }
configurations.testRuntimeClasspath { extendsFrom(syntaxRuntime) }
dependencies {
    implementation(project(":compiler:k2"))
    implementation(project(":ide"))
    implementation(kotlin("compiler-embeddable"))
    // The 2.5.0 embeddable compiler lacks the fleet.* collections used by its KMP parser.
    syntaxRuntime("org.jetbrains:syntax-api-jvm:0.3.376") { isTransitive = false }
    implementation("com.google.code.gson:gson:2.15.0")
    testImplementation(kotlin("test"))
    testRuntimeOnly(project(":compiler:dart-sample"))
}

application {
    mainClass.set("dev.evilkt.kmr.jvm.MainKt")
    applicationName = "kmr"
}

tasks.test {
    maxHeapSize = "1g"
    workingDir = rootProject.projectDir
    inputs.files(rootProject.fileTree("examples") { exclude("sources/**") })
    val archive = rootProject.tasks.named<Zip>("kmrSourcesZip").flatMap { it.archiveFile }
    inputs.file(archive)
    systemProperty("kmr.archive", archive.get().asFile.absolutePath)
}

tasks.register<JavaExec>("example") {
    group = "verification"
    description = "Run the reference frontend with an external Dart provider on the classpath."
    dependsOn(":compiler:dart-sample:jar")
    classpath(sourceSets.main.get().runtimeClasspath, project(":compiler:dart-sample").tasks.named("jar"))
    mainClass.set(application.mainClass)
    workingDir = rootProject.projectDir
    args(providers.gradleProperty("module").getOrElse("examples/kdart/kmr.json"))
}
