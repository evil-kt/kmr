plugins {
    kotlin("jvm")
    `java-library`
}

val sync = rootProject.layout.projectDirectory.dir("platform/sync/src")
kotlin {
    jvmToolchain(21)
    sourceSets.main { kotlin.srcDir(sync.dir("jvmMain/kotlin")) }
}

// Keep the Java library component and the existing Maven coordinates for JVM hosts.
tasks.compileKotlin {
    val monitor = sync.file("commonMain/kotlin/dev/evilkt/kmr/compiler/Monitor.kt")
    compilerOptions.freeCompilerArgs.addAll("-Xmulti-platform", "-Xcommon-sources=${monitor.asFile}")
}

dependencies {
    api(project(":type"))
    testImplementation(kotlin("test"))
}
