package com.ditchoom.conventions

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.Serializable

/** One module's main source roots, as the task reads them. */
data class ModuleSources(
    val path: String,
    val roots: List<File>,
    val sharing: PackageSharing,
) : Serializable

/** Fails when two modules declare the same main package: no package is shipped by two jars. */
abstract class CheckSplitPackages : DefaultTask() {
    @get:Input
    abstract val modules: ListProperty<ModuleSources>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @TaskAction
    fun check() {
        val owners = sortedMapOf<String, MutableSet<String>>()
        modules.get().filter { it.sharing is PackageSharing.Exclusive }.forEach { module ->
            module.roots.forEach { root ->
                root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { file ->
                    val pkg = PACKAGE.find(file.readText())?.groupValues?.get(1)
                    if (!pkg.isNullOrEmpty()) owners.getOrPut(pkg) { sortedSetOf() } += module.path
                }
            }
        }
        val split = owners.filterValues { it.size > 1 }
        if (split.isNotEmpty()) {
            throw GradleException(
                "Split packages (${split.size}): a main package is declared by more than one module.\n" +
                    split.entries.joinToString("\n") { (pkg, paths) -> "  - $pkg in ${paths.joinToString(", ")}" },
            )
        }
        logger.lifecycle("checkSplitPackages: ${owners.size} packages, none split")
    }

    private companion object {
        val PACKAGE = Regex("^\\s*package\\s+([\\w.]+)", RegexOption.MULTILINE)
    }
}

/**
 * Source sets that are not shipped, and have no "test" in the name: the folders a build file adds to a test source set, a benchmark, an
 * image. scripts/CoreDefaultsCheck.java (SET_REGISTRY) holds the same classification and fails when the two disagree.
 */
private val NOT_MAIN =
    setOf(
        "acceptedSocketScope",
        "browserInterop",
        "browserInteropShared",
        "browserSmoke",
        "checkerPin",
        "commonTestSupport",
        "handwrittenCodec",
        "http3SendRig",
        "image",
        "jvmBenchmark",
        "loopbackShared",
        "scopedIoModel",
        "seamFakes",
        "stackShared",
        "wholeResponse",
    )

private fun mainSourceRoots(project: Project): List<File> {
    val src = project.projectDir.resolve("src")
    val sets = src.listFiles { file -> file.isDirectory } ?: return emptyList()
    return sets
        .filter { !it.name.contains("test", ignoreCase = true) && it.name !in NOT_MAIN }
        .flatMap { set -> listOf(set.resolve("kotlin"), set.resolve("java")) }
        .filter { it.isDirectory }
        .sortedBy { it.path }
}

internal fun registerSplitPackages(root: Project) {
    val task =
        root.tasks.register("checkSplitPackages", CheckSplitPackages::class.java) {
            group = "verification"
            description = "Fails if two modules declare the same main package."
        }
    root.gradle.projectsEvaluated {
        val participants = root.allprojects.filter { it.extensions.findByType(LayerExtension::class.java) != null }
        task.configure {
            modules.set(
                participants.map { project ->
                    val sharing =
                        project.extensions
                            .getByType(LayerExtension::class.java)
                            .declaration
                            ?.spec
                            ?.packageSharing
                    ModuleSources(project.path, mainSourceRoots(project), sharing ?: PackageSharing.Exclusive)
                },
            )
            participants.forEach { sources.from(mainSourceRoots(it)) }
        }
    }
    root.tasks.matching { it.name == "check" }.configureEach { dependsOn(task) }
}
