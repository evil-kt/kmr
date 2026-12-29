pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

rootProject.name = "kmr"
include("type", "compiler", "ide")
include("compiler:k2", "compiler:jvm", "compiler:dart-sample")
if (providers.gradleProperty("ideaHome").isPresent) include("ide:intellij")
