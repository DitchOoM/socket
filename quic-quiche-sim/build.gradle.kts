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

// :quic-quiche-sim is the simulation flavour of quiche, for tests only. It is NEVER published: it applies no
// publishing plugin, and the root build's `checkSimNeverPublished` fails if a published module can reach it
// outside a test configuration.
//
// What it holds:
//   * natives: `libquiche_sim`, built from the same quiche source and patches as :quic-quiche's
//     `libquiche` plus the entropy pin (`0005-for-sim-entropy.patch`, compiled with `--cfg socket_sim`), its JNI
//     shim `libquiche_sim_jni` and the pin library `libquiche_sim_pin` (src/jni/quiche_sim_pin.c). The recipe is
//     :quic-quiche's build script, so both flavours are one patch list; the clone, the cargo target
//     directory and the outputs (libs/quiche-sim/) are this module's.
//   * `main`: the seeding API (QuicheRandomPin, QuicheEntropy, QuicheEntropySource, QuicheSimLibrary).
//   * `image`: the natives as classpath resources (and :udp-natives' `libditchoom_qnet`, the network I/O library,
//     which draws no randomness and so has no simulation flavour: the image carries the production one beside them), and `com.ditchoom.quic.quiche.QuicheNativeNames` naming them.
//     A test task that puts this source set's output ahead of :quic-quiche's classes runs the engine on
//     `libquiche_sim`; every other test task has neither the class nor the natives and runs the published library.
//
// JVM hosts only (macOS, Linux). Android, Kotlin/Native and Windows have no simulation library.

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
val registerQuicheSimNatives =
    project(":quic-quiche").extra["registerQuicheSimNatives"] as (Project) -> List<TaskProvider<Task>>
val simNativeTasks = registerQuicheSimNatives(project)

val hostOs =
    when {
        org.jetbrains.kotlin.konan.target.HostManager.hostIsMac -> "macos"
        System.getProperty("os.name") == "Linux" -> "linux"
        else -> "unsupported"
    }
val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
val hostPlatform = "$hostOs-$hostArch"
val simLibExtension = if (hostOs == "macos") "dylib" else "so"
val simNativeNames = listOf("libquiche_sim", "libquiche_sim_jni", "libquiche_sim_pin").map { "$it.$simLibExtension" }
val stagedSimImageDir = layout.buildDirectory.dir("generated-native-resources/image")

val stageQuicheSimNatives =
    tasks.register<Sync>("stageQuicheSimNatives") {
        group = "build"
        description = "Copy this host's simulation natives into the image resources (META-INF/native/<platform>/...)"
        dependsOn(simNativeTasks)
        // The test task drops the published natives from its classpath, and with them the production libditchoom_qnet.
        if (simNativeTasks.isNotEmpty()) {
            dependsOn(
                project(
                    ":udp-natives",
                ).tasks.named("buildQnet${hostOs.replaceFirstChar { it.uppercase() }}${hostArch.replaceFirstChar { it.uppercase() }}"),
            )
        }
        into(stagedSimImageDir)
        into("META-INF/native/$hostPlatform") {
            from(projectDir.resolve("libs/quiche-sim/$hostPlatform/lib")) { include(simNativeNames) }
            from(
                project(":udp-natives").projectDir.resolve("libs/qnet/$hostPlatform/lib"),
            ) { include("libditchoom_qnet.$simLibExtension") }
        }
        val staged = stagedSimImageDir
        val expected =
            (simNativeNames + "libditchoom_qnet.$simLibExtension")
                .map {
                    "META-INF/native/$hostPlatform/$it"
                }.filter { simNativeTasks.isNotEmpty() }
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
                    "stageQuicheSimNatives staged no ${missing.joinToString()}: the simulation native build produced nothing",
                )
            }
        }
    }

val image =
    sourceSets.create("image") {
        resources.srcDir(files(stagedSimImageDir).builtBy(stageQuicheSimNatives))
    }

// The image for another module's simulation test task: the names class and the natives, to go first on its classpath.
configurations.create("simImageElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "quic-quiche-sim-image"))
    }
    outgoing.artifact(
        tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileImageKotlin").flatMap { it.destinationDirectory },
    )
    outgoing.artifact(stagedSimImageDir) { builtBy(stageQuicheSimNatives) }
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(project(":quic-quiche"))
    testImplementation(project(":testkit"))
}

tasks.test {
    useJUnitPlatform()
    onlyIf("simulation natives exist for macOS and Linux hosts only") { simNativeTasks.isNotEmpty() }
    // The image first: its QuicheNativeNames is the one :quic-quiche's loaders read.
    classpath = image.output + classpath
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}
