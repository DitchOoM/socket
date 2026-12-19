package com.ditchoom.conventions

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class ConventionsPluginTest {
    private fun layer(
        group: String,
        body: String = "",
    ) = "layer(LayerGroup.$group) { $body }"

    @Test
    fun `a downward dependency passes`() {
        val f = Fixture()
        f.include("contracts", "engine")
        f.module("contracts", layer("Contracts"))
        f.module("engine", layer("Engines"), "api(project(\":contracts\"))")
        f.run("help")
    }

    @Test
    fun `an upward dependency fails and names both modules and groups`() {
        val f = Fixture()
        f.include("engine", "proto")
        f.module("engine", layer("Engines"), "api(project(\":proto\"))")
        f.module("proto", layer("Protocols"))
        val out = f.fail("help").output
        assertContains(out, ":engine (Engines) -> :proto")
        assertContains(out, "upward dependency")
        assertContains(out, "Protocols")
    }

    @Test
    fun `an undeclared same-group peer fails`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines"), "implementation(project(\":b\"))")
        f.module("b", layer("Engines"))
        val out = f.fail("help").output
        assertContains(out, "undeclared peer")
        assertContains(out, ":a (Engines) -> :b")
        assertContains(out, "mayUse(\":b\")")
    }

    @Test
    fun `a declared mayUse peer passes`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines", "mayUse(\":b\")"), "implementation(project(\":b\"))")
        f.module("b", layer("Engines"))
        f.run("help")
    }

    @Test
    fun `a mayUse is not symmetric`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines", "mayUse(\":b\")"), "implementation(project(\":b\"))")
        f.module("b", layer("Engines"), "implementation(project(\":a\"))")
        assertContains(f.fail("help").output, ":b (Engines) -> :a")
    }

    @Test
    fun `a mayUse naming another group fails`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines", "mayUse(\":b\")"))
        f.module("b", layer("Contracts"))
        assertContains(f.fail("help").output, "mayUse names same-group peers only")
    }

    @Test
    fun `a module with the plugin and no layer block fails`() {
        val f = Fixture()
        f.include("a")
        f.module("a", "")
        assertContains(f.fail("help").output, "declares no layer")
    }

    @Test
    fun `a dependency on a module without a layer fails`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines"), "api(project(\":b\"))")
        f.write("b/build.gradle.kts", "plugins { `java-library` }\n")
        assertContains(f.fail("help").output, ":b has no layer declared")
    }

    @Test
    fun `a test dependency is not a layering edge`() {
        val f = Fixture()
        f.include("a", "kit")
        f.module("a", layer("Contracts"), "testImplementation(project(\":kit\"))")
        f.module("kit", layer("Engines"))
        f.run("help")
    }

    @Test
    fun `Support may use a module of every lower group`() {
        val f = Fixture()
        val groups = listOf("Vocabulary", "Contracts", "Engines", "TransportAddOns", "Protocols", "ClientsAndAdapters")
        f.include("kit", *groups.map { it.lowercase() }.toTypedArray())
        groups.forEach { f.module(it.lowercase(), layer(it)) }
        f.module("kit", layer("Support"), groups.joinToString("\n") { "api(project(\":${it.lowercase()}\"))" })
        f.run("help")
    }

    @Test
    fun `a main dependency on Support fails from the highest of the six groups`() {
        val f = Fixture()
        f.include("app", "kit")
        f.module("app", layer("ClientsAndAdapters"), "implementation(project(\":kit\"))")
        f.module("kit", layer("Support"))
        val out = f.fail("help").output
        assertContains(out, ":app (ClientsAndAdapters) -> :kit")
        assertContains(out, "upward dependency")
        assertContains(out, "Support")
    }

    @Test
    fun `a test dependency on Support passes from every group`() {
        val f = Fixture()
        val groups = listOf("Vocabulary", "Contracts", "Engines", "TransportAddOns", "Protocols", "ClientsAndAdapters")
        f.include("kit", *groups.map { it.lowercase() }.toTypedArray())
        f.module("kit", layer("Support"))
        groups.forEach { f.module(it.lowercase(), layer(it), "testImplementation(project(\":kit\"))") }
        f.run("help")
    }

    @Test
    fun `the Kotlin plugin's swiftPM lock-file bucket is not a layering edge`() {
        val f = Fixture()
        f.include("a", "proto")
        f.module(
            "a",
            layer("Contracts"),
            "",
        )
        f.write(
            "a/build.gradle.kts",
            f.dir
                .resolve("a/build.gradle.kts")
                .readText() +
                "\nconfigurations.create(\"swiftPMDependenciesForLockFilesMetadataClasspathDependencies\")\n" +
                "dependencies.add(\"swiftPMDependenciesForLockFilesMetadataClasspathDependencies\", project(\":proto\"))\n",
        )
        f.module("proto", layer("Protocols"))
        f.run("help")
    }

    @Test
    fun `a module declaring two groups does not compile`() {
        val f = Fixture()
        f.include("a")
        f.module("a", "layer(LayerGroup.Engines, LayerGroup.Protocols) { }")
        val out = f.fail("help").output
        assertContains(out, "build.gradle.kts")
        assertFalse("Layering violations" in out, "it must fail in compilation, not in the run-time check")
    }

    @Test
    fun `a second layer call fails at once`() {
        val f = Fixture()
        f.include("a")
        f.module("a", "layer(LayerGroup.Engines)\nlayer(LayerGroup.Protocols)")
        assertContains(f.fail("help").output, "exactly one group")
    }

    private fun publishedRoot(unplaced: String = "") =
        """
        import com.ditchoom.conventions.LayerGroup
        plugins { `java-library`; id("com.ditchoom.conventions") }
        layer(LayerGroup.ClientsAndAdapters)
        publishedLayers {
            place("com.ditchoom:vocab", LayerGroup.Vocabulary)
            place("com.ditchoom:engine-b", LayerGroup.Engines)
            place("com.ditchoom:proto", LayerGroup.Protocols)
            $unplaced
        }
        """.trimIndent()

    @Test
    fun `a published dependency in a lower group passes`() {
        val f = Fixture()
        f.write("build.gradle.kts", publishedRoot())
        f.include("a")
        f.module("a", layer("Engines"), "api(\"com.ditchoom:vocab:1.0\")")
        f.run("help")
    }

    @Test
    fun `a published dependency in a higher group fails`() {
        val f = Fixture()
        f.write("build.gradle.kts", publishedRoot())
        f.include("a")
        f.module("a", layer("Engines"), "api(\"com.ditchoom:proto:1.0\")")
        val out = f.fail("help").output
        assertContains(out, ":a (Engines) -> com.ditchoom:proto")
        assertContains(out, "upward dependency")
    }

    @Test
    fun `an undeclared published peer fails and a declared one passes`() {
        val failing = Fixture()
        failing.write("build.gradle.kts", publishedRoot())
        failing.include("a")
        failing.module("a", layer("Engines"), "api(\"com.ditchoom:engine-b:1.0\")")
        assertContains(failing.fail("help").output, "mayUsePublished(\"com.ditchoom:engine-b\")")

        val passing = Fixture()
        passing.write("build.gradle.kts", publishedRoot())
        passing.include("a")
        passing.module("a", layer("Engines", "mayUsePublished(\"com.ditchoom:engine-b\")"), "api(\"com.ditchoom:engine-b:1.0\")")
        passing.run("help")
    }

    @Test
    fun `an unplaced published com ditchoom dependency fails unless ignored, other groups are never checked`() {
        val f = Fixture()
        f.write("build.gradle.kts", publishedRoot())
        f.include("a")
        f.module("a", layer("Engines"), "api(\"com.ditchoom:mystery:1.0\")\napi(\"org.example:other:1.0\")")
        val out = f.fail("help").output
        assertContains(out, "com.ditchoom:mystery has no group")
        assertFalse("org.example" in out)

        val ignored = Fixture()
        ignored.write("build.gradle.kts", publishedRoot("unplaced = com.ditchoom.conventions.UnplacedPublished.Ignore"))
        ignored.include("a")
        ignored.module("a", layer("Engines"), "api(\"com.ditchoom:mystery:1.0\")")
        ignored.run("help")
    }

    @Test
    fun `a split package fails and names the package and both modules`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("a", layer("Engines"))
        f.module("b", layer("Protocols"))
        f.source("a", "com.example.shared")
        f.source("b", "com.example.shared")
        val out = f.fail("checkSplitPackages").output
        assertContains(out, "com.example.shared in :a, :b")
    }

    @Test
    fun `a package split between the root module and another module fails`() {
        val f = Fixture()
        f.write("build.gradle.kts", publishedRoot())
        f.include("a")
        f.module("a", layer("Engines"))
        f.source("", "com.example.shared")
        f.source("a", "com.example.shared")
        assertContains(f.fail("checkSplitPackages").output, "com.example.shared in :, :a")
    }

    @Test
    fun `distinct packages, test sets and a declared sharing module pass`() {
        val f = Fixture()
        f.include("a", "b", "sim")
        f.module("a", layer("Engines"))
        f.module("b", layer("Protocols"))
        f.module("sim", layer("Protocols", "sharesMainPackages(\"simulates a\")"))
        f.source("a", "com.example.a")
        f.source("b", "com.example.b")
        f.source("b", "com.example.a", set = "test")
        f.source("sim", "com.example.a")
        f.run("checkSplitPackages")
    }

    @Test
    fun `the runtime graph is compared with runtime-graph txt`() {
        val f = Fixture()
        f.include("a", "b")
        f.module("b", "layer(LayerGroup.Contracts)", extraPlugins = "`maven-publish`")
        f.module("a", "layer(LayerGroup.Engines)", "api(project(\":b\"))", extraPlugins = "`maven-publish`")
        f.write("a/runtime-graph.txt", "apiElements b\nruntimeElements b\n")
        f.write("b/runtime-graph.txt", "")
        f.run(":a:verifyRuntimeGraph")
        f.write("a/runtime-graph.txt", "apiElements b\n")
        assertContains(f.fail(":a:verifyRuntimeGraph").output, "differ from")
        f.run(":a:verifyRuntimeGraph", "-PupdateRuntimeGraph")
        f.run(":a:verifyRuntimeGraph")
    }

    @Test
    fun `runtime rules forbid an edge and a path`() {
        val f = Fixture()
        f.include("a", "mid", "monitor")
        f.module("monitor", "layer(LayerGroup.Vocabulary)", extraPlugins = "`maven-publish`")
        f.module("mid", "layer(LayerGroup.Contracts)", "api(project(\":monitor\"))", extraPlugins = "`maven-publish`")
        f.module(
            "a",
            "layer(LayerGroup.Engines) { runtimeNeverDependsOn(\":monitor\"); runtimeNeverReaches(\":monitor\") }",
            "api(project(\":mid\"))",
            extraPlugins = "`maven-publish`",
        )
        f.write("a/runtime-graph.txt", "apiElements mid\nruntimeElements mid\n")
        f.write("mid/runtime-graph.txt", "apiElements monitor\nruntimeElements monitor\n")
        f.write("monitor/runtime-graph.txt", "")
        assertContains(f.fail(":a:verifyRuntimeGraph").output, "must not reach :monitor")
    }
}
