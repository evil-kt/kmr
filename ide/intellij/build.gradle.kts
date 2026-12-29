plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }

val home = file(providers.gradleProperty("ideaHome").get())
val sdk = files(
    fileTree(home.resolve("lib")) {
        include("jps-model.jar", "intellij.platform.*.jar", "intellij.libraries.gson.jar", "util*.jar", "annotations.jar")
        exclude("intellij.platform.lang.impl.jar")
    },
    home.resolve("plugins/java/lib/intellij.java.psi.jar"),
    fileTree(home.resolve("plugins/Kotlin/lib")) { include("*kotlin.compiler.common.jar", "kotlinc.kotlin-compiler-common.jar") }
)
dependencies {
    implementation(project(":ide"))
    compileOnly(sdk)
    testCompileOnly(sdk)
    testImplementation(kotlin("test"))
}

tasks.register<Zip>("buildPlugin") {
    group = "distribution"
    dependsOn(":compiler:jvm:installDist", ":compiler:dart-sample:jar")
    archiveFileName = "kmr.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    into("kmr/lib") {
        from(tasks.jar)
        for (module in listOf(":type", ":compiler", ":ide")) from(project(module).tasks.named("jar"))
    }
    // Only the isolated worker gets the compiler, providers and their Kotlin runtime.
    into("kmr/frontend") {
        from(rootProject.file("compiler/jvm/build/install/kmr/lib"))
        from(project(":compiler:dart-sample").tasks.named("jar"))
    }
}

tasks.register<Jar>("probeJar") {
    archiveFileName = "kmr-probe.jar"
    from(sourceSets.test.get().output)
    exclude("**/*Test*.class")
}

// Local extraction experiment. The user supplies a KSharp-built PSI/FIR library.
val fir = providers.gradleProperty("ksharpFir")
tasks.register<Jar>("evilDescriptor") {
    archiveFileName = "evil-kt-host.jar"
    from("src/evil")
}
tasks.register<Zip>("buildEvilKt") {
    group = "distribution"
    archiveFileName = "evil-kt-local.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    doFirst { require(fir.isPresent && file(fir.get()).isFile) { "Pass -PksharpFir=/path/to/KSharp/standalone/build/fir.jar" } }
    into("evil-kt/lib") {
        from(tasks.named("evilDescriptor"))
        from(fir)
    }
}
