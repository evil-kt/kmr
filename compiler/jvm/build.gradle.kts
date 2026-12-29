plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":compiler:k2"))
    implementation(project(":ide"))
    implementation(kotlin("compiler-embeddable"))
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
    inputs.dir(rootProject.file("examples"))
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
