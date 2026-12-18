pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositories { mavenCentral(); providers.gradleProperty("mavenRepoPath").orNull?.let { maven(url = uri(file(it))) } } }
rootProject.name = "fpkmp"
