package com.ditchoom.conventions

import org.gradle.api.Project

/** What `layer(group) { ... }` collects, read by the checks. */
@DslMarker
annotation class LayerDsl

/** A published artifact named as a peer: `group:name`. */
data class PublishedModule(
    val group: String,
    val name: String,
) {
    override fun toString(): String = "$group:$name"

    companion object {
        fun parse(coordinate: String): PublishedModule {
            val parts = coordinate.split(':')
            require(parts.size == 2 && parts.all { it.isNotBlank() }) { "expected 'group:name', got '$coordinate'" }
            return PublishedModule(parts[0], parts[1])
        }
    }
}

/** How a module's own `check` treats its published runtime graph. */
sealed interface RuntimeGraphPolicy {
    /** The graph is recorded in `runtime-graph.txt` and any difference fails (today's `verifyRuntimeGraph`). */
    data object Recorded : RuntimeGraphPolicy

    /** No dependency beyond the Kotlin standard library may reach any main graph (today's `:outcome` check). */
    data object KotlinStdlibOnly : RuntimeGraphPolicy
}

/** Whether a module may declare a main package another module also declares. */
sealed interface PackageSharing {
    data object Exclusive : PackageSharing

    data class Shared(
        val reason: String,
    ) : PackageSharing
}

@LayerDsl
class LayerSpec internal constructor(
    private val project: Project,
) {
    internal val peers = linkedSetOf<String>()
    internal val publishedPeers = linkedSetOf<PublishedModule>()
    internal val noRuntimeEdgeTo = linkedSetOf<String>()
    internal val noRuntimePathTo = linkedSetOf<String>()
    internal var packageSharing: PackageSharing = PackageSharing.Exclusive
    internal var runtimeGraph: RuntimeGraphPolicy = RuntimeGraphPolicy.Recorded

    /** A same-group peer project this module may depend on, by project path (`":io-loop"`). */
    fun mayUse(projectPath: String) {
        require(projectPath.startsWith(":")) { "mayUse expects a project path such as ':io-loop', got '$projectPath'" }
        peers += projectPath
    }

    /** A same-group peer that is a published artifact (`"com.ditchoom:name"`), for modules in other repos. */
    fun mayUsePublished(coordinate: String) {
        publishedPeers += PublishedModule.parse(coordinate)
    }

    /** The published runtime graph of this module has no direct edge to [projectPath] (the monitor-free rule). */
    fun runtimeNeverDependsOn(projectPath: String) {
        noRuntimeEdgeTo += projectPath
    }

    /** No published runtime path of this module, however long, reaches [projectPath] (the no-TCP rule). */
    fun runtimeNeverReaches(projectPath: String) {
        noRuntimePathTo += projectPath
    }

    /** This module deliberately shares main packages with another one (a simulation of an engine); the reason is required. */
    fun sharesMainPackages(reason: String) {
        require(reason.isNotBlank()) { "sharing main packages needs a reason" }
        packageSharing = PackageSharing.Shared(reason)
    }

    fun runtimeGraph(policy: RuntimeGraphPolicy) {
        runtimeGraph = policy
    }

    override fun toString(): String = "LayerSpec(${project.path})"
}
