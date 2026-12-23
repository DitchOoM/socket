rootProject.name = "ownership"

// The Kotlin this repository builds with: the checkers are compiled against exactly the compiler that loads them.
val catalog = settingsDir.resolve("../../gradle/libs.versions.toml").readLines()

fun versionOf(name: String) = catalog.first { it.startsWith("$name = ") }.substringAfter('"').substringBefore('"')

gradle.extra["kotlinOfTheRepository"] = providers.gradleProperty("ownership.kotlin").orNull ?: versionOf("kotlin")
gradle.extra["bufferOfTheRepository"] = versionOf("buffer")
gradle.extra["coroutinesOfTheRepository"] = versionOf("kotlinxCoroutines")

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.jetbrains.kotlin.jvm") {
                useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${gradle.extra["kotlinOfTheRepository"]}")
            }
        }
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
