pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") {
            content { includeModule("org.jetbrains", "syntax-api-jvm") }
        }
    }
}

rootProject.name = "kmr"
include("type", "compiler", "ide")
include("compiler:k2", "compiler:jvm", "compiler:dart-sample")
if (providers.gradleProperty("ideaHome").isPresent) include("ide:intellij")
