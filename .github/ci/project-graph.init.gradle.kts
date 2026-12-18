// Prints every project-to-project dependency Gradle itself declares, one `EDGE <from> <to> api|main|test` line per pair,
// read from every configuration of every project (a Kotlin Multiplatform project's per-target ones included). The kind is
// the widest one: `api` when a configuration that exposes the dependency to consumers carries it (its name ends in Api or
// ApiElements, or is `api`), `main` when a non-test configuration does, `test` when only configurations whose name mentions
// "test" do. Used by .github/scripts/affected-modules.py:
//   ./gradlew -q --init-script .github/ci/project-graph.init.gradle.kts help
gradle.projectsEvaluated {
    val kinds = sortedMapOf<String, Int>() // "from to" -> 0 test, 1 main, 2 api
    val names = listOf("test", "main", "api")
    gradle.rootProject.allprojects.forEach { p ->
        p.configurations.forEach { c ->
            val n = c.name
            val kind =
                when {
                    Regex("(^|[a-z])(Api|ApiElements(-published)?)$").containsMatchIn(n) || n == "api" -> 2
                    n.contains("test", ignoreCase = true) -> 0
                    else -> 1
                }
            c.allDependencies.withType(org.gradle.api.artifacts.ProjectDependency::class.java).forEach { d ->
                @Suppress("DEPRECATION")
                val key = "${p.path} ${d.path}"
                kinds[key] = maxOf(kinds[key] ?: 0, kind)
            }
        }
    }
    kinds.forEach { (k, v) -> println("EDGE $k ${names[v]}") }
}
