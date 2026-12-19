import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // No version: the Kotlin Gradle plugin jar is already on the build classpath (root applies the
    // multiplatform plugin, same jar) so the jvm plugin id must be requested version-less.
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support)

// :quic-quiche-diag is the diagnostic flavour of quiche, for tests, the interop gate, device probes and walks. It is NEVER
// published: it applies no publishing plugin, and the root build's `checkSimNeverPublished` fails if a published module can
// reach it outside a test configuration.
//
// The shipped `libquiche` is built WITHOUT quiche's cargo `qlog` feature (size and speed: the qlog crate, serde_json and the
// event plumbing are not in what users run). qlog is a diagnostic, so it lives here:
//   * natives: `libquiche_diag`, built from the same quiche source and patches as :quic-quiche's `libquiche` but WITH qlog,
//     and its JNI shim `libquiche_diag_jni`. The recipe is :quic-quiche's build script (one patch list, one cargo
//     invocation); the clone, the cargo target directory and the outputs (libs/quiche-diag/) are this module's.
//   * `image`: the natives as classpath resources (and :udp-natives' `libditchoom_qnet`, which has no diag flavour: it
//     carries no quiche), and `com.ditchoom.quic.quiche.QuicheNativeNames` naming them. A test task that puts this source
//     set's output ahead of :quic-quiche's classes runs the engine on `libquiche_diag`; every other test task has neither
//     the class nor the natives and runs the published library.
//
// JVM hosts only (macOS, Linux), as :quic-quiche-sim. Android, Kotlin/Native and Windows have no diagnostic library: Android
// and Apple/Linux static builds that must carry qlog (a probe or walk app) take `-PquicheQlog=true`.

evaluationDependsOn(":quic-quiche")

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

@Suppress("UNCHECKED_CAST")
val registerQuicheDiagNatives =
    project(":quic-quiche").extra["registerQuicheDiagNatives"] as (Project) -> List<TaskProvider<Task>>
val diagNativeTasks = registerQuicheDiagNatives(project)

val hostOs =
    when {
        org.jetbrains.kotlin.konan.target.HostManager.hostIsMac -> "macos"
        System.getProperty("os.name") == "Linux" -> "linux"
        else -> "unsupported"
    }
val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
val hostPlatform = "$hostOs-$hostArch"
val libExtension = if (hostOs == "macos") "dylib" else "so"
val diagNativeNames = listOf("libquiche_diag", "libquiche_diag_jni").map { "$it.$libExtension" }

// Every arch the diagnostic natives were registered for: the host's, or both of the host OS's under -PquicEchoAllArches.
val diagPlatforms =
    diagNativeTasks.map { task ->
        val suffix = task.name.removePrefix("buildJvmDiagJniShim" + hostOs.replaceFirstChar { it.uppercase() })
        "$hostOs-${suffix.replaceFirstChar { it.lowercase() }}"
    }
val stagedImageDir = layout.buildDirectory.dir("generated-native-resources/image")

val stageQuicheDiagNatives =
    tasks.register<Sync>("stageQuicheDiagNatives") {
        group = "build"
        description = "Copy this host's diagnostic natives into the image resources (META-INF/native/<platform>/...)"
        dependsOn(diagNativeTasks)
        // The test task drops the published natives from its classpath, and with them the production libditchoom_qnet.
        if (diagNativeTasks.isNotEmpty()) {
            dependsOn(
                project(
                    ":udp-natives",
                ).tasks.named("buildQnet${hostOs.replaceFirstChar { it.uppercase() }}${hostArch.replaceFirstChar { it.uppercase() }}"),
            )
        }
        into(stagedImageDir)
        for (platform in diagPlatforms) {
            into("META-INF/native/$platform") {
                from(projectDir.resolve("libs/quiche-diag/$platform/lib")) { include(diagNativeNames) }
            }
        }
        into("META-INF/native/$hostPlatform") {
            from(
                project(":udp-natives").projectDir.resolve("libs/qnet/$hostPlatform/lib"),
            ) { include("libditchoom_qnet.$libExtension") }
        }
        val staged = stagedImageDir
        val expected =
            (
                diagPlatforms.flatMap { platform -> diagNativeNames.map { "META-INF/native/$platform/$it" } } +
                    "META-INF/native/$hostPlatform/libditchoom_qnet.$libExtension"
            ).filter { diagNativeTasks.isNotEmpty() }
        doLast {
            val missing =
                expected.filterNot {
                    staged
                        .get()
                        .file(it)
                        .asFile.isFile
                }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "stageQuicheDiagNatives staged no ${missing.joinToString()}: the diagnostic native build produced nothing",
                )
            }
        }
    }

val image =
    sourceSets.create("image") {
        resources.srcDir(files(stagedImageDir).builtBy(stageQuicheDiagNatives))
    }

// The image for another module's diagnostic test task: the names class and the natives, to go first on its classpath.
configurations.create("diagImageElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "quic-quiche-diag-image"))
    }
    outgoing.artifact(
        tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileImageKotlin").flatMap { it.destinationDirectory },
    )
    outgoing.artifact(stagedImageDir) { builtBy(stageQuicheDiagNatives) }
}
