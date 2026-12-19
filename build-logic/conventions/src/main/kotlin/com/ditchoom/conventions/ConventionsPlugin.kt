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
