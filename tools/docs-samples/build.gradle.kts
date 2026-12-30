import com.ditchoom.conventions.LayerGroup
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

// The serialization compiler plugin at the catalog's Kotlin version (samples declare @Serializable types), as http-json has it.
buildscript {
    val kotlinVersion =
        rootDir
            .resolve("gradle/libs.versions.toml")
            .readLines()
            .first { it.startsWith("kotlin = ") }
            .substringAfter('"')
            .substringBefore('"')
    dependencies { classpath("org.jetbrains.kotlin:kotlin-serialization:$kotlinVersion") }
}

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the multiplatform plugin).
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // the samples of the test kits compile against them
    mayUse(":testkit")
    // the samples of the test kits compile against them
    mayUse(":testsuite")
    // the samples of the test kits compile against them
    mayUse(":sans-io-testkit")
    // the samples of the test kits compile against them
    mayUse(":http-testkit")
}

apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

// :docs-samples compiles every ```kotlin block of the guide (docs/docs) and the READMEs, and of the KDoc of the modules an
// app calls (`kdocModules`),
// against the modules a user depends on, so a sample cannot name a call that no longer exists. Never published, and no module depends on it.
// In KDoc every fence says what it is: one with no language is an error here, because nobody would compile it.
//
// How a block is read (the fence's info string, after `kotlin`):
//   (none)          statements. They run inside `suspend fun sampleL<line>(<given>): Outcome<Unit>`, so `return Outcome.failed(it)` and
//                   suspend calls work. The wrapper ends in `return Outcome.Ok`.
//   top             declarations at file level (functions, classes, an object). Also assumed when the first line of code starts one.
//   given="a: A"    the wrapper's parameters: what the sample takes as already in hand (a socket, a buffer, a host name).
//   skip="reason"   not compiled. The reason is required and is listed in the task's output.
// `import` lines inside a block are lifted to the top of the file. Names a block uses without defining or importing come from
// the default imports below, or from Fixtures.kt in this module.
//
// One generated file per Markdown file, with every line at the line it has in the Markdown file: a compile error at
// `docs/docs/core-concepts/client-socket.md.kt:45` is line 45 of docs/docs/core-concepts/client-socket.md. Nothing here
// gets the repository's internal opt-ins: a sample that needs an internal API does not compile, and is wrong.

repositories {
    mavenCentral()
}

// The generated samples are the guide's own text, in its own style: lint reads the build script and Fixtures.kt only.
kotlin {
    jvmToolchain(25)
    compilerOptions {
        suppressWarnings.set(true)
        // The HTTP family (`Origin`, `Url`, the request types) is experimental until its 1.0: a user of it opts in once in their build.
        optIn.add("com.ditchoom.http.ExperimentalHttpApi")
        // A transport and a session are the sans-io family's, experimental until its 1.0: a user of them opts in once in their build.
        optIn.add("com.ditchoom.sansio.ExperimentalSansIoApi")
    }
}

dependencies {
    // Every module a user adds for the code in the guide.
    implementation(project(":"))
    implementation(project(":tcp"))
    implementation(project(":udp"))
    implementation(project(":quic"))
    implementation(project(":quic-quiche"))
    implementation(project(":http"))
    implementation(project(":http-core"))
    implementation(project(":http-json"))
    // The guide's generated APIs are generated here too.
    ksp(project(":http-ksp"))
    implementation(project(":http1"))
    implementation(project(":http2"))
    implementation(project(":http3"))
    implementation(project(":http-quic"))
    implementation(project(":webtransport"))
    implementation(project(":file"))
    implementation(project(":io"))
    implementation(project(":io-loop"))
    implementation(project(":outcome"))
    implementation(project(":sans-io"))
    implementation(project(":sans-io-call"))
    implementation(project(":network-monitor"))
    implementation(project(":transport-network"))
    implementation(project(":trace"))
    implementation(project(":testkit"))
    implementation(project(":testsuite"))
    implementation(project(":sans-io-testkit"))
    implementation(project(":http-testkit"))
    implementation(project(":http-tunnel"))
    implementation(project(":quic-trace-tools"))
    implementation(libs.buffer)
    implementation(libs.buffer.text)
    implementation(libs.buffer.pool)
    implementation(libs.buffer.codec)
    implementation("com.ditchoom:buffer-compression:${libs.versions.buffer.get()}")
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.test)
    implementation(kotlin("test"))
}

// The imports every sample starts with: what a reader has in their file without the guide showing it.
val defaultImports =
    listOf(
        "com.ditchoom.address.*",
        "com.ditchoom.http.Origin",
        "com.ditchoom.http.Url",
        "com.ditchoom.transport.*",
        "com.ditchoom.transport.tls.*",
        "com.ditchoom.tcp.*",
        "com.ditchoom.quic.*",
        "com.ditchoom.quic.quiche.*",
        "com.ditchoom.outcome.*",
        "com.ditchoom.buffer.*",
        "com.ditchoom.buffer.pool.*",
        "com.ditchoom.io.*",
        "kotlinx.coroutines.*",
        "kotlinx.coroutines.flow.*",
        "kotlinx.coroutines.channels.*",
        "kotlin.test.*",
        "kotlinx.coroutines.test.*",
        "kotlin.time.Duration.Companion.seconds",
        "kotlin.time.Duration.Companion.milliseconds",
    )

// The modules whose KDoc samples are compiled, beside the root module.
val kdocModules =
    listOf(
        "http",
        "http-core",
        "http-json",
        "http-testkit",
        "outcome",
        "address",
        "io",
        "tcp",
        "udp",
        "quic",
        "webtransport",
        "file",
        "transport-network",
    )

// What KDoc is read with, beside the package its file is in: a sample there stands beside the types it names.
val kdocImports =
    listOf(
        "com.ditchoom.file.path.*",
        "com.ditchoom.http.*",
        "com.ditchoom.http.api.HttpResult",
        "com.ditchoom.http.api.Unsuccessful",
        "com.ditchoom.http.client.*",
        "com.ditchoom.http.json.*",
        "com.ditchoom.http.testkit.*",
        "com.ditchoom.testkit.app.*",
        "com.ditchoom.testkit.net.*",
        "com.ditchoom.sansio.*",
        "kotlinx.serialization.Serializable",
        "kotlinx.serialization.json.Json",
    )

abstract class GenerateDocSamples : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val markdown: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val sourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val reportDir: DirectoryProperty

    @get:org.gradle.api.tasks.Input
    abstract val imports: org.gradle.api.provider.ListProperty<String>

    @get:org.gradle.api.tasks.Input
    abstract val importsInKdoc: org.gradle.api.provider.ListProperty<String>

    @get:org.gradle.api.tasks.Internal
    abstract val root: DirectoryProperty

    /** Everything in the package of [source]. */
    private fun packageOf(source: File): String =
        source
            .readLines()
            .first { it.startsWith("package ") }
            .removePrefix("package ")
            .trim() + ".*"

    /** The KDoc of a source file with its stars gone, every line at its place, and nothing where there is code. */
    private fun kdocOf(source: List<String>): List<String> {
        var inside = false
        return source.map { line ->
            val text = line.trimStart()
            if (text.startsWith("/**")) inside = true
            val kept = if (inside && text.startsWith("*") && !text.startsWith("*/")) text.removePrefix("*").removePrefix(" ") else ""
            if (line.contains("*/")) inside = false
            kept
        }
    }

    @TaskAction
    fun generate() {
        val out = sourceDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val rootDir = root.get().asFile
        var compiled = 0
        val skipped = sortedMapOf<String, MutableList<String>>()
        val problems = mutableListOf<String>()
        for (file in markdown.files.sortedBy { it.path }) {
            val relative = file.relativeTo(rootDir).path
            val isSource = file.extension == "kt"
            val lines = if (isSource) kdocOf(file.readLines()) else file.readLines()
            val generated = MutableList(lines.size) { "" }
            val hoisted = linkedSetOf<String>()
            var i = 0
            var blocks = 0
            while (i < lines.size) {
                val open = Regex("^(\\s*)(```+|~~~+)\\s*(\\S*)(.*)$").matchEntire(lines[i])
                if (open == null) {
                    i++
                    continue
                }
                val fence = open.groupValues[2]
                val language = open.groupValues[3]
                var end = i + 1
                while (end < lines.size && !(lines[end].trim().startsWith(fence) && lines[end].trim().all { it == fence[0] })) end++
                if (end >= lines.size) {
                    problems += "$relative:${i + 1}: this code fence is never closed"
                    break
                }
                if (isSource && language.isEmpty()) {
                    problems += "$relative:${i + 1}: say what this fence is: ```kotlin (it is compiled) or ```text"
                }
                if (language != "kotlin") {
                    i = end + 1
                    continue
                }
                val at = "$relative:${i + 1}"
                val attributes =
                    Regex("(\\w+)(?:=\"([^\"]*)\")?").findAll(open.groupValues[4]).associate {
                        it.groupValues[1] to
                            it.groups[2]?.value
                    }
                val unknown = attributes.keys - setOf("top", "given", "skip")
                if (unknown.isNotEmpty()) problems += "$at: unknown fence attribute $unknown (known: top, given, skip)"
                if ("skip" in attributes) {
                    val reason = attributes["skip"]
                    if (reason.isNullOrBlank()) {
                        problems += "$at: skip needs a reason, as skip=\"why\""
                    } else {
                        skipped.getOrPut(reason) { mutableListOf() } += at
                    }
                    i = end + 1
                    continue
                }
                val body = lines.subList(i + 1, end)
                val firstCode =
                    body
                        .firstOrNull {
                            it.isNotBlank() &&
                                !it.trimStart().startsWith("//") &&
                                !it.trimStart().startsWith("import ") &&
                                !it.trim().matches(Regex("@\\w+(\\(.*\\))?"))
                        }.orEmpty()
                val declarations =
                    Regex(
                        "^(@\\w+(\\([^)]*\\))?\\s*)*((public|private|internal|abstract|open|sealed|data|enum|value|inline|suspend|fun|class|interface|object|typealias)\\b).*",
                    )
                val top = "top" in attributes || declarations.matches(firstCode)
                for ((n, line) in body.withIndex()) {
                    if (line.trimStart().startsWith("import ")) {
                        hoisted += line.trim()
                        generated[i + 1 + n] = ""
                    } else {
                        generated[i + 1 + n] = line
                    }
                }
                if (!top) {
                    val given = attributes["given"].orEmpty()
                    generated[i] = "suspend fun sampleL${i + 1}($given): Outcome<Unit> {"
                    generated[end] = "return Outcome.Ok }"
                }
                blocks++
                compiled++
                i = end + 1
            }
            if (blocks == 0) continue
            val packageName = "docsamples.p_" + relative.replace(Regex("[^A-Za-z0-9]"), "_")
            val header =
                "package $packageName; import docsamples.*; " +
                    (
                        imports.get() +
                            if (isSource) {
                                importsInKdoc.get() +
                                    packageOf(
                                        file,
                                    )
                            } else {
                                emptyList()
                            }
                    ).joinToString("") { "import $it; " } +
                    hoisted.joinToString("") { "$it; " }
            generated[0] = header + generated[0]
            val target = File(out, "$relative.kt")
            target.parentFile.mkdirs()
            target.writeText(generated.joinToString("\n") + "\n")
        }
        val report = reportDir.get().asFile
        report.mkdirs()
        File(report, "skipped.txt").writeText(
            skipped.entries.joinToString("\n") { (reason, places) -> "$reason\n" + places.joinToString("\n") { "  $it" } } + "\n",
        )
        val skippedCount = skipped.values.sumOf { it.size }
        println("docs-samples: $compiled Kotlin blocks compiled, $skippedCount skipped")
        for ((reason, places) in skipped) println("  skipped ${places.size}: $reason")
        if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n", "docs-samples:\n"))
    }
}

val generateDocSamples =
    tasks.register<GenerateDocSamples>("generateDocSamples") {
        group = "verification"
        description = "Writes one Kotlin file per Markdown file that has Kotlin blocks, each line at its Markdown line."
        val repo = rootProject.layout.projectDirectory
        root.set(repo)
        markdown.from(
            rootProject.fileTree(repo) {
                include("README.md", "*/README.md", "docs/docs/**/*.md")
                for (sources in kdocModules) include("$sources/src/commonMain/**/*.kt")
                include("src/commonMain/**/*.kt")
                // Its one fence says no language yet: an outside pull request is changing this file. Drop this line after it.
                exclude("quic/src/commonMain/kotlin/com/ditchoom/quic/QuicTlsConfig.kt")
            },
        )
        imports.set(defaultImports)
        importsInKdoc.set(kdocImports)
        sourceDir.set(layout.buildDirectory.dir("generated/docs-samples/kotlin"))
        reportDir.set(layout.buildDirectory.dir("reports/docs-samples"))
    }

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generateDocSamples.map { it.sourceDir })
}

tasks.register("checkDocSamples") {
    group = "verification"
    description = "Compiles every Kotlin sample in the guide, the READMEs and the KDoc of the modules an app calls."
    dependsOn(tasks.named("compileKotlin"))
}
tasks.named("check") { dependsOn("checkDocSamples") }
