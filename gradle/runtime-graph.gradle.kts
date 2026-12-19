// verifyRuntimeGraph: what each published artifact declares as its runtime dependencies is checked in, per module, in
// `<module>/runtime-graph.txt`. A dependency that appears or disappears turns `check` red until the file is changed in
// the same commit, so a graph change is always a reviewed one. `-PupdateRuntimeGraph` rewrites the lines of the
// targets the host builds and keeps the others as they were.
//
// Read from the declared dependencies of each target's consumable runtime (native: api) elements configuration, which
// is what the published module metadata carries. Nothing is resolved, so a host without the Apple or Linux
// toolchain reads the targets it has: a target the host does not build is not compared and is never reported missing.

fun Project.publishedArtifactName(): String = property("artifactName").toString()

// The consumable elements of every target this host builds. Where a target has both, the runtime one is its graph.
fun Project.runtimeGraphElements(): List<Configuration> {
    val elements = configurations.filter { it.isCanBeConsumed && !it.name.startsWith("debug") && Regex("([rR]untimeElements|[aA]piElements)$").containsMatchIn(it.name) }
    val runtime = Regex("[rR]untimeElements$")
    val api = Regex("[aA]piElements$")
    val withRuntime = elements.filter { runtime.containsMatchIn(it.name) }.map { it.name.replace(runtime, "") }.toSet()
    return elements.filterNot { api.containsMatchIn(it.name) && it.name.replace(api, "") in withRuntime }
}

fun Project.runtimeGraphLines(elements: List<Configuration>): List<String> =
    elements
        .flatMap { configuration ->
            configuration.allDependencies.map { dependency ->
                val name =
                    when (dependency) {
                        is ProjectDependency -> rootProject.project(dependency.path).publishedArtifactName()
                        else -> "${dependency.group}:${dependency.name}"
                    }
                "${configuration.name} $name"
            }
        }.distinct()
        .sorted()

// The projects `from` reaches through its published runtime dependencies, directly or through others (by project path).
fun Project.runtimeProjectClosure(): Set<String> {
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

allprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
        afterEvaluate {
            // :outcome carries its own, stricter check (the Kotlin standard library only); a BOM has no runtime.
            if (tasks.names.contains("verifyRuntimeGraph") || plugins.hasPlugin("java-platform")) return@afterEvaluate
            val elements = runtimeGraphElements()
            val actual = runtimeGraphLines(elements)
            val builtConfigurations = elements.map { it.name }.toSet()
            val artifact = publishedArtifactName()
            val recordedFile = layout.projectDirectory.file("runtime-graph.txt").asFile
            val update = providers.gradleProperty("updateRuntimeGraph").isPresent
            // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is
            // :transport-network, which they do not depend on either. A new edge from one of them to either is a red build.
            val monitorFree = path in setOf(":", ":tcp", ":udp", ":io", ":io-loop")
            val monitorEdges = if (monitorFree) actual.filter { it.endsWith(" network-monitor") || it.endsWith(" transport-network") } else emptyList()
            val reachesNoTcp = path in setOf(":udp", ":quic", ":quic-quiche")
            val verify =
                tasks.register("verifyRuntimeGraph") {
                    group = "verification"
                    description = "Fails if the published runtime dependencies of $artifact differ from runtime-graph.txt"
                    inputs.property("actual", actual)
                    inputs.property("built", builtConfigurations.sorted())
                    inputs.property("update", update)
                    inputs.property("monitorEdges", monitorEdges)
                    outputs.upToDateWhen { false }
                    doLast {
                        // UDP and QUIC are datagram transports: no runtime path of theirs, however long, may reach :tcp.
                        if (reachesNoTcp && ":tcp" in runtimeProjectClosure()) {
                            throw GradleException(
                                "verifyRuntimeGraph: $artifact's runtime graph must not reach :tcp (UDP and QUIC are independent of TCP and TLS-over-TCP)",
                            )
                        }
                        if (monitorEdges.isNotEmpty()) {
                            throw GradleException(
                                "verifyRuntimeGraph: $artifact must not depend on the network monitor or :transport-network " +
                                    "(only modules above them may):\n" + monitorEdges.joinToString("") { "  $it\n" },
                            )
                        }
                        val recorded =
                            if (recordedFile.exists()) recordedFile.readLines().filter { it.isNotBlank() } else emptyList()
                        if (update) {
                            val kept = recorded.filter { it.substringBefore(' ') !in builtConfigurations }
                            recordedFile.writeText((kept + actual).sorted().joinToString("\n", postfix = "\n"))
                            return@doLast
                        }
                        val comparable = recorded.filter { it.substringBefore(' ') in builtConfigurations }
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
    }
}
