package com.ditchoom.conventions

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

// verifyRuntimeGraph generalized from gradle/runtime-graph.gradle.kts and :outcome's own check. It keeps every rule they
// have: the recorded `runtime-graph.txt` compare (with -PupdateRuntimeGraph), the per-module "never depends on" and
// "never reaches" rules (now `runtimeNeverDependsOn` / `runtimeNeverReaches` in the layer block) and the Kotlin-standard-
// library-only policy. Registered only where `maven-publish` is applied; a task already named verifyRuntimeGraph wins, so
// the script it replaces can be deleted module by module.

private fun Project.artifactName(): String = findProperty("artifactName")?.toString() ?: name

private fun Project.runtimeGraphElements(): List<Configuration> {
    val elements =
        configurations.filter {
            it.isCanBeConsumed && !it.name.startsWith("debug") && Regex("([rR]untimeElements|[aA]piElements)$").containsMatchIn(it.name)
        }
    val runtime = Regex("[rR]untimeElements$")
    val api = Regex("[aA]piElements$")
    val withRuntime = elements.filter { runtime.containsMatchIn(it.name) }.map { it.name.replace(runtime, "") }.toSet()
    return elements.filterNot { api.containsMatchIn(it.name) && it.name.replace(api, "") in withRuntime }
}

private fun Project.runtimeGraphLines(elements: List<Configuration>): List<String> =
    elements
        .flatMap { configuration ->
            configuration.allDependencies.map { dependency ->
                val name =
                    when (dependency) {
                        is ProjectDependency -> rootProject.project(dependency.path).artifactName()
                        else -> "${dependency.group}:${dependency.name}"
                    }
                "${configuration.name} $name"
            }
        }.distinct()
        .sorted()

private fun Project.runtimeProjectClosure(): Set<String> {
    val reached = linkedSetOf<String>()
    val queue = ArrayDeque(listOf(this))
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        current.runtimeGraphElements().forEach { configuration ->
            configuration.allDependencies.filterIsInstance<ProjectDependency>().forEach { dependency ->
                if (reached.add(dependency.path)) queue.addLast(rootProject.project(dependency.path))
            }
        }
    }
    return reached
}

internal fun registerRuntimeGraph(project: Project) {
    project.pluginManager.withPlugin("maven-publish") {
        project.afterEvaluate {
            val spec = extensions.getByType(LayerExtension::class.java).declaration?.spec ?: return@afterEvaluate
            if (tasks.names.contains("verifyRuntimeGraph") || plugins.hasPlugin("java-platform")) return@afterEvaluate
            when (spec.runtimeGraph) {
                RuntimeGraphPolicy.Recorded -> registerRecorded(spec)
                RuntimeGraphPolicy.KotlinStdlibOnly -> registerStdlibOnly()
            }
        }
    }
}

private fun Project.registerRecorded(spec: LayerSpec) {
    val elements = runtimeGraphElements()
    val actual = runtimeGraphLines(elements)
    val built = elements.map { it.name }.toSet()
    val artifact = artifactName()
    val recordedFile = layout.projectDirectory.file("runtime-graph.txt").asFile
    val update = providers.gradleProperty("updateRuntimeGraph").isPresent
    val forbiddenEdges = spec.noRuntimeEdgeTo.map { rootProject.project(it).artifactName() }
    val edgeViolations = actual.filter { line -> forbiddenEdges.any { line.endsWith(" $it") } }
    val forbiddenReach = spec.noRuntimePathTo
    val verify =
        tasks.register("verifyRuntimeGraph") {
            group = "verification"
            description = "Fails if the published runtime dependencies of $artifact differ from runtime-graph.txt"
            inputs.property("actual", actual)
            inputs.property("built", built.sorted())
            inputs.property("update", update)
            inputs.property("edgeViolations", edgeViolations)
            outputs.upToDateWhen { false }
            doLast {
                val closure = if (forbiddenReach.isEmpty()) emptySet() else runtimeProjectClosure()
                forbiddenReach.filter { it in closure }.forEach {
                    throw GradleException("verifyRuntimeGraph: $artifact's runtime graph must not reach $it")
                }
                if (edgeViolations.isNotEmpty()) {
                    throw GradleException(
                        "verifyRuntimeGraph: $artifact must not depend on ${spec.noRuntimeEdgeTo.joinToString()}:\n" +
                            edgeViolations.joinToString("") { "  $it\n" },
                    )
                }
                val recorded = if (recordedFile.exists()) recordedFile.readLines().filter { it.isNotBlank() } else emptyList()
                if (update) {
                    val kept = recorded.filter { it.substringBefore(' ') !in built }
                    recordedFile.writeText((kept + actual).sorted().joinToString("\n", postfix = "\n"))
                    return@doLast
                }
                val comparable = recorded.filter { it.substringBefore(' ') in built }
                val added = actual - comparable.toSet()
                val removed = comparable - actual.toSet()
                if (added.isNotEmpty() || removed.isNotEmpty()) {
                    throw GradleException(
                        "verifyRuntimeGraph: $artifact's published runtime dependencies differ from ${recordedFile.path}\n" +
                            added.joinToString("") { "  + $it\n" } +
                            removed.joinToString("") { "  - $it\n" } +
                            "If the change is intended, regenerate with -PupdateRuntimeGraph on a macOS and a Linux host.",
                    )
                }
            }
        }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(verify) }
}

private fun Project.registerStdlibOnly() {
    val mainGraphs = Regex("^(jvm|release|js|wasmJs|ios|macos|tvos|watchos|linux)\\w*(RuntimeClasspath|CompileKlibraries)$")
    val skipped = Regex("Test|Benchmark")
    val graphs =
        configurations
            .filter { it.isCanBeResolved && mainGraphs.matches(it.name) && !skipped.containsMatchIn(it.name) }
            .map { config ->
                config.name to
                    provider {
                        config.incoming.resolutionResult.allComponents
                            .filter { it.id !is ProjectComponentIdentifier }
                            .mapNotNull { it.moduleVersion }
                            .map { "${it.group}:${it.name}" }
                            .sorted()
                    }
            }
    val verify =
        tasks.register("verifyRuntimeGraph") {
            group = "verification"
            description = "Fails if any main runtime graph of $path has a dependency beyond kotlin-stdlib."
            doLast {
                val violations = mutableListOf<String>()
                graphs.forEach { (name, components) ->
                    components.get().forEach { module ->
                        // kotlin-dom-api-compat is added by the Kotlin/JS plugin itself.
                        val allowed =
                            module.startsWith("org.jetbrains.kotlin:kotlin-stdlib") ||
                                module == "org.jetbrains.kotlin:kotlin-dom-api-compat" ||
                                module == "org.jetbrains:annotations"
                        if (!allowed) violations += "$name: $module"
                    }
                }
                check(graphs.isNotEmpty()) { "verifyRuntimeGraph found no runtime graph to check; its configuration filter is stale." }
                check(violations.isEmpty()) {
                    "A runtime dependency beyond kotlin-stdlib reached $path:\n" + violations.joinToString("\n") { "  $it" }
                }
                println("verifyRuntimeGraph: ${graphs.size} graphs checked (${graphs.joinToString { it.first }})")
            }
        }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(verify) }
}
