package com.ditchoom.conventions

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `com.ditchoom.conventions`: applied in every module build file, with a `layer(group) { }` block. Registers, once per
 * build, the layering check (runs at configuration time of every build), the split-package task and, per publishing module,
 * the runtime-graph check.
 */
class ConventionsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.extensions.create("layer", LayerExtension::class.java, project)
        project.rootProject.pluginManager.apply(ConventionsRootPlugin::class.java)
        registerRuntimeGraph(project)
        applyPoko(project)
    }
}

/** The build-wide half, applied to the root project by the first module that applies [ConventionsPlugin]. */
class ConventionsRootPlugin : Plugin<Project> {
    override fun apply(root: Project) {
        root.extensions.create("publishedLayers", PublishedLayers::class.java)
        registerSplitPackages(root)
        root.gradle.projectsEvaluated {
            val violations = LayerCheck.violations(root)
            if (violations.isNotEmpty()) {
                throw org.gradle.api.GradleException(
                    "Layering violations (${violations.size}):\n" + violations.joinToString("\n") { "  - $it" },
                )
            }
        }
    }
}

/**
 * Poko with OUR marker annotation (`com.ditchoom.outcome.Value`): with a custom annotation Poko adds no `poko-annotations`
 * dependency, so nothing of Poko reaches a consumer. The annotation has SOURCE retention; only the generated members remain.
 */
private fun applyPoko(project: Project) {
    // Kotlin modules only (the plugin's own test builds are plain Java).
    project.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        project.pluginManager.apply("dev.drewhamilton.poko")
        project.extensions.configure(dev.drewhamilton.poko.gradle.PokoPluginExtension::class.java) {
            pokoAnnotation.set("com/ditchoom/outcome/Value")
        }
        // The marker lives in :outcome. Compile-only: its retention is SOURCE, so it is never in a runtime graph or a published
        // dependency list (a module's own `api(project(":outcome"))` is unaffected).
        // Every compilation needs it (Poko fails a compilation that cannot find its marker, the Java 21 jar's among them).
        if (project.path != ":outcome") {
            project.configurations.configureEach {
                if (name == "commonMainCompileOnly" || name.endsWith("CompilationCompileOnly")) {
                    project.dependencies.add(name, project.project(":outcome"))
                }
            }
        }
    }
}
