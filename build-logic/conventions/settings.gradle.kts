rootProject.name = "conventions"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    // ktlint lints this build's sources (the root build's ktlintCheck runs this one). Same version as every other module, read from
    // the root catalog, and resolved from its module, never through the plugin marker (as the root settings.gradle.kts does).
    val ktlintVersion =
        settingsDir
            .resolve("../../gradle/libs.versions.toml")
            .readLines()
            .first { it.startsWith("ktlint = ") }
            .substringAfter('"')
            .substringBefore('"')
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.jlleitschuh.gradle.ktlint") useModule("org.jlleitschuh.gradle:ktlint-gradle:$ktlintVersion")
        }
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
