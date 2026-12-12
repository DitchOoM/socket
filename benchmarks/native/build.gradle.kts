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

kotlin {
    jvmToolchain(25)
    val entry = "com.ditchoom.benchmark.native.main"
    if (appleTargets) {
        macosArm64 { binaries { executable(listOf(NativeBuildType.RELEASE)) { entryPoint = entry; baseName = "knbench" } } }
    }
    if (linuxTargets) {
        linuxX64 { binaries { executable(listOf(NativeBuildType.RELEASE)) { entryPoint = entry; baseName = "knbench" } } }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":"))
            implementation(project(":tcp"))
            implementation(project(":udp"))
            implementation(project(":quic-quiche"))
            implementation(libs.buffer)
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}
