package com.ditchoom.conventions

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ProjectDependency

/** The configuration-time layering check over project dependencies and published `com.ditchoom` dependencies. */
internal object LayerCheck {
    /** Where a declared dependency points, with the group it was placed in (null: not placed). */
    private sealed interface Target {
        val label: String
        val group: LayerGroup?

        data class Local(
            val path: String,
            override val group: LayerGroup?,
        ) : Target {
            override val label get() = path
        }

        data class Published(
            val module: PublishedModule,
            override val group: LayerGroup?,
        ) : Target {
            override val label get() = module.toString()
        }
    }

    private val ditchoomGroup = "com.ditchoom"
    private const val SAME_GROUP_ONLY = "mayUse names same-group peers only"

    fun violations(root: Project): List<String> {
        val participants = root.allprojects.filter { it.extensions.findByType(LayerExtension::class.java) != null }
        val published = root.extensions.getByType(PublishedLayers::class.java)
        val groupOf = linkedMapOf<String, LayerGroup>()
        val out = mutableListOf<String>()
        participants.forEach { project ->
            val declaration = project.extensions.getByType(LayerExtension::class.java).declaration
            if (declaration == null) {
                out += "${project.path} applies com.ditchoom.conventions but declares no layer(group) { } block"
            } else {
                groupOf[project.path] = declaration.group
            }
        }
        participants.forEach { project ->
            val declaration = project.extensions.getByType(LayerExtension::class.java).declaration ?: return@forEach
            out += checkPeers(project, declaration, groupOf, published)
            val seen = hashSetOf<String>()
            declaredDependencies(project).forEach { (configuration, dependency) ->
                val target =
                    when (dependency) {
                        is ProjectDependency -> Target.Local(dependency.path, groupOf[dependency.path])
                        is ExternalModuleDependency ->
                            if (dependency.group == ditchoomGroup) {
                                val module = PublishedModule(ditchoomGroup, dependency.name)
                                Target.Published(module, published.groups[module])
                            } else {
                                null
                            }
                        else -> null
                    } ?: return@forEach
                if (!seen.add(target.label)) return@forEach
                judge(project, declaration, target, configuration, published)?.let { out += it }
            }
        }
        return out
    }

    private fun judge(
        from: Project,
        declaration: LayerDeclaration,
        to: Target,
        configuration: String,
        published: PublishedLayers,
    ): String? {
        val where = "${from.path} (${declaration.group.label}) -> ${to.label}"
        val toGroup = to.group
        if (toGroup == null) {
            return when (to) {
                is Target.Local ->
                    "$where via '$configuration': ${to.path} has no layer declared (apply com.ditchoom.conventions and declare a group)"
                is Target.Published ->
                    if (published.unplaced == UnplacedPublished.Fail) {
                        "$where via '$configuration': published ${to.module} has no group (place it in publishedLayers)"
                    } else {
                        null
                    }
            }
        }
        val own = declaration.group
        return when {
            toGroup > own ->
                "$where via '$configuration': upward dependency, ${from.path} is in ${own.label} and ${to.label} is in ${toGroup.label}, a higher group"
            toGroup == own -> {
                val allowed =
                    when (to) {
                        is Target.Local -> to.path in declaration.peers
                        is Target.Published -> to.module in declaration.publishedPeers
                    }
                if (allowed) {
                    null
                } else {
                    "$where via '$configuration': undeclared peer, both are in ${own.label}; ${from.path} must declare ${if (to is Target.Published) "mayUsePublished" else "mayUse"}(\"${to.label}\") in its layer block"
                }
            }
            else -> null
        }
    }

    private fun checkPeers(
        project: Project,
        declaration: LayerDeclaration,
        groupOf: Map<String, LayerGroup>,
        published: PublishedLayers,
    ): List<String> {
        val out = mutableListOf<String>()
        declaration.peers.forEach { path ->
            val group = groupOf[path]
            when {
                group == null -> out += "${project.path} mayUse(\"$path\"): no such module with a layer declared"
                group != declaration.group ->
                    out += "${project.path} (${declaration.group.label}) mayUse(\"$path\") but it is in ${group.label}; $SAME_GROUP_ONLY"
            }
        }
        declaration.publishedPeers.forEach { module ->
            val group = published.groups[module]
            when {
                group == null -> out += "${project.path} mayUsePublished(\"$module\"): not placed in publishedLayers"
                group != declaration.group ->
                    out +=
                        "${project.path} (${declaration.group.label}) mayUsePublished(\"$module\") but it is in ${group.label}; $SAME_GROUP_ONLY"
            }
        }
        return out
    }

    /** Dependencies declared in the dependency buckets of main (non test, benchmark or processor) configurations. */
    private fun declaredDependencies(project: Project) =
        project.configurations
            .filter { isMainBucket(it) }
            .flatMap { configuration -> configuration.dependencies.map { configuration.name to it } }

    private fun isMainBucket(configuration: Configuration): Boolean {
        if (!configuration.isCanBeDeclared || configuration.isCanBeResolved || configuration.isCanBeConsumed) return false
        val name = configuration.name
        // swiftPM...: the Kotlin plugin's own bucket in the ROOT project that lists every project for the lock-file metadata;
        // it is not a dependency anything declares.
        return !Regex("(?i)test|benchmark").containsMatchIn(name) && !Regex("^(ksp|kapt|swiftPM)").containsMatchIn(name)
    }
}
