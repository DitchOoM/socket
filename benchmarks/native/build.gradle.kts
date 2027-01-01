import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

// Kotlin/Native benchmark executable: the same shapes as benchmarks/jvm (QUIC long-lived round trip at 64 B and 1 KiB, stream
// per request, bulk; TCP round trip and burst), in COMMON code, linked as a RELEASE binary per native target. Nothing depends on
// this project and it is never published.
//
//   ./gradlew :benchmark-native:linkReleaseExecutableMacosArm64 -PlinuxTargets=false   (the Mac)
//   ./gradlew :benchmark-native:linkReleaseExecutableLinuxX64 -PappleTargets=false     (a Linux host)
//
// then <build>/bin/<target>/releaseExecutable/knbench.kexe --list | --bench <name> ...; scripts/native-bench/ab.sh drives
// interleaved rounds of two builds. See docs/perf-log.md ("Native benchmark").
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // UdpBenchmarks and WireBench use testkit CopiedReceive (receiveCopied)
    mayUse(":testkit")
}

val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)

repositories {
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.android")
            includeGroupAndSubgroups("com.google")
        }
    }
    mavenCentral()
}

// The host's quiche natives staged by :quic-quiche (META-INF/native/<os>-<arch>/), put on the JVM runtime classpath the way
// :quic-quiche:jvmTest and benchmarks/jvm do: the published jvm jar carries none.
val stagedQuicheNatives =
    files(project(":quic-quiche").layout.buildDirectory.dir("generated-native-resources/jvmMain"))
        .builtBy(":quic-quiche:stageQuicheNativeResources")

kotlin {
    jvmToolchain(25)
    jvm()
    val entry = "com.ditchoom.benchmark.native.main"
    if (appleTargets) {
        macosArm64 {
            binaries {
                executable(listOf(NativeBuildType.RELEASE)) {
                    entryPoint = entry
                    baseName = "knbench"
                }
            }
        }
    }
    if (linuxTargets) {
        linuxX64 {
            binaries {
                executable(listOf(NativeBuildType.RELEASE)) {
                    entryPoint = entry
                    baseName = "knbench"
                }
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":"))
            implementation(project(":tcp"))
            implementation(project(":udp"))
            implementation(project(":io-loop"))
            implementation(project(":testkit"))
            implementation(project(":quic-quiche"))
            implementation(libs.buffer)
            implementation(libs.buffer.crypto)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            runtimeOnly(stagedQuicheNatives)
        }
    }
}

// The JVM harness as a directory that runs anywhere there is a JDK 21+ (FFM) or 17+ (JNI): `<dir>/knbench-jvm.sh <knbench args>`.
// jars/ holds the runtime classpath, natives/ the staged quiche libraries of THIS host (build the Linux one on the Linux box).
//   ./gradlew :benchmark-native:jvmBenchDist -PlinuxTargets=false      -> benchmarks/native/build/jvmbench
tasks.register<Sync>("jvmBenchDist") {
    group = "benchmark"
    val jvmRuntime =
        kotlin
            .jvm()
            .compilations
            .getByName("main")
            .runtimeDependencyFiles
    from(tasks.named("jvmJar")) { into("jars") }
    into(layout.buildDirectory.dir("jvmbench"))
    from(jvmRuntime.filter { it.isFile }) { into("jars") }
    from(stagedQuicheNatives) { into("natives") }
    from(layout.projectDirectory.file("jvm-run.sh")) { rename { "knbench-jvm.sh" } }
    dependsOn(":quic-quiche:stageQuicheNativeResources")
}
