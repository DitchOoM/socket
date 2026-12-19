package com.ditchoom.conventions

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.nio.file.Files

/** A throwaway multi-project build that applies the plugin under test. */
class Fixture {
    val dir: File = Files.createTempDirectory("conventions-fixture").toFile()

    init {
        write("settings.gradle.kts", "rootProject.name = \"fixture\"\n")
    }

    fun write(
        path: String,
        text: String,
    ) {
        val file = dir.resolve(path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    fun include(vararg paths: String) {
        val existing = dir.resolve("settings.gradle.kts").readText()
        write("settings.gradle.kts", existing + paths.joinToString("") { "include(\":$it\")\n" })
    }

    /** A module build file: the plugin, java-library, a `layer` block and plain dependency lines. */
    fun module(
        name: String,
        layer: String,
        dependencies: String = "",
        extraPlugins: String = "",
    ) {
        write(
            "$name/build.gradle.kts",
            """
            import com.ditchoom.conventions.LayerGroup
            plugins {
                `java-library`
                $extraPlugins
                id("com.ditchoom.conventions")
            }
            $layer
            dependencies {
            $dependencies
            }
            """.trimIndent(),
        )
    }

    fun source(
        module: String,
        pkg: String,
        set: String = "main",
    ) {
        val prefix = if (module.isEmpty()) "" else "$module/"
        write("${prefix}src/$set/java/${pkg.replace('.', '/')}/Marker.java", "package $pkg;\npublic class Marker {}\n")
    }

    private fun runner(vararg args: String) =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withTestKitDir(File(System.getProperty("conventions.testkit.dir")))
            .withArguments(*args, "--console=plain")

    fun run(vararg args: String): BuildResult = runner(*args).build()

    fun fail(vararg args: String): BuildResult = runner(*args).buildAndFail()
}
