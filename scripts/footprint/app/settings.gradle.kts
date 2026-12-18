pluginManagement { repositories { google(); gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositories { google(); mavenCentral(); providers.gradleProperty("mavenRepoPath").orNull?.let { maven(url = uri(file(it))) } } }
rootProject.name = "fpapp"
