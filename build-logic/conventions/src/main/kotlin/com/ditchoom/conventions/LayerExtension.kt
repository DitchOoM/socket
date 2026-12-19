package com.ditchoom.conventions

import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project

/** A module's declaration: its single group and what it allows. */
class LayerDeclaration internal constructor(
    val group: LayerGroup,
    internal val spec: LayerSpec,
) {
    val peers: Set<String> get() = spec.peers
    val publishedPeers: Set<PublishedModule> get() = spec.publishedPeers
}

/**
 * `layer(LayerGroup.Engines) { mayUse(":io-loop") }`. The group is the call's one argument, so a second group cannot be
 * written in the same declaration (a compile error in the build script); a second `layer(...)` call fails at once.
 */
open class LayerExtension internal constructor(
    private val project: Project,
) {
    var declaration: LayerDeclaration? = null
        private set

    operator fun invoke(
        group: LayerGroup,
        action: Action<LayerSpec> = Action { },
    ) {
        declaration?.let {
            throw GradleException(
                "${project.path} declares layer(${it.group}) and then layer($group): a module belongs to exactly one group.",
            )
        }
        val spec = LayerSpec(project)
        action.execute(spec)
        declaration = LayerDeclaration(group, spec)
    }
}

/**
 * Root-level table of the published `com.ditchoom` artifacts and their groups, for dependencies that arrive as
 * coordinates (every repo but the one that builds them). Declared once, in the root build file.
 */
open class PublishedLayers internal constructor() {
    internal val groups = linkedMapOf<PublishedModule, LayerGroup>()

    /** What a published `com.ditchoom` dependency missing from the table does. */
    var unplaced: UnplacedPublished = UnplacedPublished.Fail

    fun place(
        coordinate: String,
        group: LayerGroup,
    ) {
        val module = PublishedModule.parse(coordinate)
        val before = groups.put(module, group)
        check(before == null || before == group) { "$module is placed in both $before and $group" }
    }
}

enum class UnplacedPublished {
    /** A `com.ditchoom` coordinate with no placement fails the build. */
    Fail,

    /** It is not checked. */
    Ignore,
}
