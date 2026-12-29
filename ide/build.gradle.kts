plugins {
    kotlin("jvm")
    `java-library`
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":type"))
    testImplementation(kotlin("test"))
    api(project(":compiler"))
}
