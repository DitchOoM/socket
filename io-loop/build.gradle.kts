import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines) {
    // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is :transport-network,
    // which they do not depend on either. A new edge from one of them to either is a red build.
    runtimeNeverDependsOn(":network-monitor")
    runtimeNeverDependsOn(":transport-network")
}

// :io-loop (com.ditchoom:io-loop, package com.ditchoom.io.loop): the owned I/O loop the transports share.
// The Poller seam (the JDK Selector here; QUIC adds its native poller), the LoopPort that hands a loop work and wakes it
// once per sleep, the work inbox and the allocation-free deadlines. Pure Kotlin, no native library: a TCP-only app
// depends on it without carrying quiche. Everything public is @InternalIoApi.

val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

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

// The io_uring ring every native Linux transport of the process shares (IoUringManager, in linuxMain). Its cinterop is the only one
// that includes liburing.h; the static library is the one root :socket builds, embedded here and so linked once.
fun KotlinNativeTarget.configureUringRingCinterop(arch: String) {
    val liburingDir = rootProject.projectDir.resolve("libs/liburing/linux-$arch")
    val liburingLibDir = liburingDir.resolve("lib")
    val liburingIncludeDir = liburingDir.resolve("include")
    val buildLiburingTask = rootProject.tasks.named(if (arch == "x64") "buildLiburingX64" else "buildLiburingArm64")

    val systemIncludeDirs =
        if (arch == "x64") {
            listOf("/usr/include", "/usr/include/x86_64-linux-gnu")
        } else {
            // ARM64 is cross-compiled from x64.
            val crossRoot = "/usr/aarch64-linux-gnu"
            val crossInclude = "/usr/include/aarch64-linux-gnu"
            when {
                File(crossRoot).exists() -> listOf("$crossRoot/include")
                File(crossInclude).exists() -> listOf(crossInclude)
                else -> listOf("/usr/include/aarch64-linux-gnu")
            }
        }

    val generatedDefFile = projectDir.resolve("build/generated/cinterop/UringRing-$arch.def")
    val generateDefTask =
        tasks.register("generateUringRingDef${arch.replaceFirstChar { it.uppercase() }}") {
            inputs.file("src/nativeInterop/cinterop/UringRing.def")
            outputs.file(generatedDefFile)
            doLast {
                val base = file("src/nativeInterop/cinterop/UringRing.def").readText()
                val modified =
                    base.replace(
                        "linkerOpts.linux = -luring -lpthread",
                        """libraryPaths.linux = ${liburingLibDir.absolutePath}
staticLibraries.linux = liburing.a
linkerOpts.linux = -lpthread""",
                    )
                check(modified != base) { "UringRing.def lost its linkerOpts placeholder" }
                generatedDefFile.parentFile.mkdirs()
                generatedDefFile.writeText(modified)
            }
        }

    compilations["main"].cinterops {
        create("UringRing") {
            defFile(generatedDefFile)
            includeDirs(*(listOf(liburingIncludeDir.absolutePath) + systemIncludeDirs).toTypedArray())
            tasks.named(interopProcessingTaskName) {
                dependsOn(generateDefTask)
                dependsOn(buildLiburingTask)
            }
        }
    }
}

// epoll's wait with a timeout in nanoseconds, which platform.linux does not carry.
fun KotlinNativeTarget.configureEpollWaitCinterop() {
    compilations["main"].cinterops.create("EpollWait") { defFile(file("src/nativeInterop/cinterop/EpollWait.def")) }
}

// liburing.a is linked into the Linux klibs (configureUringRingCinterop above). A klib has no place for loose files (see
// GenerateThirdPartyNoticeHolder), so the Linux klibs carry its licence as `ThirdPartyNotices.TEXTS`.
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/linuxMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(rootProject.fileTree("THIRD_PARTY_NOTICES") { include("liburing.md") })
    artifactId.set("io-loop")
    packageName.set("com.ditchoom.io.loop")
    about.set("The licence of liburing, whose liburing.a is linked into this klib.")
    outputDir.set(thirdPartyNoticeHolderDir)
}

kotlin {
    jvmToolchain(21)

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    if (appleTargets) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        // :udp's shared datagram loop runs on every target its links do.
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        linuxX64 {
            configureUringRingCinterop("x64")
            configureEpollWaitCinterop()
        }
        linuxArm64 {
            configureUringRingCinterop("arm64")
            configureEpollWaitCinterop()
        }
    }

    compilerOptions {
        // SocketRef and StateCell are expect classes: a channel or a descriptor, a field CAS or a cell per node.
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
        }
        commonMain.dependencies {
            // api: a deadline's action is a coroutines Runnable and its node a DisposableHandle.
            api(libs.kotlinx.coroutines.core)
            // The opt-in marker of the I/O layer's internal seams (InternalIoApi).
            api(project(":io"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
        // The owned channel loop (ChannelLoop, ChannelLoopGroup) written once for the targets that run one: JVM, Android and
        // Linux. Not commonMain: Apple and the JS targets have no such loop. Its OS seam (SeatPoller, SeatKey, LoopThread, the
        // clock and the host's cores) is expect/actual: NIO's selector below, epoll on Linux.
        val loopShared by creating {
            dependsOn(commonMain.get())
        }
        // The JDK's selector poller, shared by the JVM and Android.
        val commonJvmMain by creating {
            dependsOn(loopShared)
        }
        if (linuxTargets) {
            named("linuxMain") {
                dependsOn(loopShared)
                kotlin.srcDir(generateThirdPartyNoticeHolder.map { thirdPartyNoticeHolderDir })
            }
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        // Tests of the JVM-and-Android share: what jvmTest and androidUnitTest run, and the device (ART) through the root
        // build's common wiring.
        // The tests of the channel loop and its poller, written once for the targets that run one (JVM, Android, Linux): the same
        // contract on NIO's selector and on epoll.
        val loopSharedTest by creating {
            dependsOn(commonTest.get())
        }
        if (linuxTargets) {
            named("linuxTest") { dependsOn(loopSharedTest) }
        }
        val commonJvmTest by creating {
            dependsOn(loopSharedTest)
        }
        jvmTest.get().dependsOn(commonJvmTest)
        getByName("androidUnitTest").dependsOn(commonJvmTest)
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.io.loop"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// --- Publishing --- (coordinates from io-loop/gradle.properties; signing as for the sibling modules)

val publishedGroupId: String by project
val libraryName: String by project
val artifactName: String by project
val libraryDescription: String by project
val siteUrl: String by project
val gitUrl: String by project
val licenseName: String by project
val licenseUrl: String by project
val developerOrg: String by project
val developerName: String by project
val developerEmail: String by project
val developerId: String by project

project.group = publishedGroupId
project.version = rootProject.version

val signingInMemoryKey = project.findProperty("signingInMemoryKey")
val signingInMemoryKeyPassword = project.findProperty("signingInMemoryKeyPassword")
val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String

if (shouldSignAndPublish) {
    signing {
        useInMemoryPgpKeys(signingInMemoryKey as String, signingInMemoryKeyPassword as String)
        sign(publishing.publications)
    }
}

mavenPublishing {
    if (shouldSignAndPublish) {
        publishToMavenCentral()
        signAllPublications()
    }

    coordinates(publishedGroupId, artifactName, project.version.toString())

    pom {
        name.set(libraryName)
        description.set(libraryDescription)
        url.set(siteUrl)
        licenses {
            license {
                name.set(licenseName)
                url.set(licenseUrl)
            }
        }
        developers {
            developer {
                id.set(developerId)
                name.set(developerName)
                email.set(developerEmail)
            }
        }
        organization {
            name.set(developerOrg)
        }
        scm {
            connection.set(gitUrl)
            developerConnection.set(gitUrl)
            url.set(siteUrl)
        }
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
