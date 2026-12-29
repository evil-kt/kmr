import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

plugins {
    kotlin("jvm") version "2.5.0" apply false
}

subprojects {
    group = "com.evil-kt.kmr"
    version = "0.1.0-kjs.5-SNAPSHOT"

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
