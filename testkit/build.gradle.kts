import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // the network-free fixtures (echo harness, ReadOutcomes) testkit users keep on their classpath; api
    mayUse(":io-testkit")
    // CaseId: a conformance case id and seed go into a failed test flight bundle; api
    mayUse(":sans-io-testkit")
}

// :testkit — the transport-NEUTRAL test/replay core (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §3).
//
// A published, pure-Kotlin module with NO QUIC dependency, so any KMP consumer (or any of the three
// transport stacks — TCP `:socket`, UDP `:udp`, QUIC `:quic*`) can reuse the neutral
// recorder/replay machinery without dragging quiche in. P0 lands the trace model here (TraceSink /
// TraceEvent / the v1 line codec), which is now in `:trace`; the
// quiche-backed `QuicTraceRecorder` (one module downstream) keeps projecting io's PeerKey and quiche's
// QuicPathStats onto these neutral types. Later phases add FaultSchedule + the neutral Tier-A pipe.
//
// `:trace` (com.ditchoom.trace) is re-exported here with `api`.
//
// Depends only on root `:socket` for the connectivity vocabulary the trace already carries
// (NetworkAvailability / NetworkId / Liveness); those move to `:network-monitor` in P5, at which
// point this dependency narrows.

// K/N targets: Apple on a macOS host, Linux on a Linux host, unless `-PappleTargets=false` /
// `-PlinuxTargets=false` (see the root build.gradle.kts).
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

kotlin {
    jvmToolchain(25)

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        browser()
        nodejs {
            testTask {
                useMocha {
                    timeout = "30s"
                }
            }
        }
    }
    wasmJs {
        browser()
        nodejs()
    }

    if (appleTargets) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all { languageSettings.optIn("com.ditchoom.trace.InternalTraceApi") }
        commonMain.dependencies {
            // api: TraceEvent's replayable variants carry root's connectivity types (NetworkId /
            // NetworkAvailability / Liveness) in their public surface, so consumers need them
            // transitively. No QUIC dependency — that is the whole point of the split.
            api(project(":"))
            // api: NetworkMonitorRecorder and the osnet fixtures carry NetworkMonitor, NetworkState and NetworkId.
            api(project(":network-monitor"))
            api(project(":transport-network"))
            // The trace model (TraceSink / TraceEvent / v1 codec) lives in :trace so that
            // production modules can use it without this harness. `api`: testkit users keep seeing
            // those types exactly as before.
            api(project(":trace"))
            // FakeNetwork and FakeTcpConnection stand in for the TCP engine's sockets: :tcp's own types.
            api(project(":tcp"))
            // CopiedReceive: the test-only snapshot helpers over :udp's block-form receive (kept out of :udp's published main).
            api(project(":udp"))
            // The fixtures that need no network (the echo harness, ReadOutcomes) live in :io-testkit; testkit users keep them
            // on their classpath, under package com.ditchoom.io.testkit.
            api(project(":io-testkit"))
            // CaseId: a conformance case's id and seed go into a failed test's flight bundle (noteCase).
            api(project(":sans-io-testkit"))
            // recordedTest wraps runTest; recordedBlocking wraps runBlocking.
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.coroutines.test)
        }
        // recordedBlocking: every target that can block a thread (not JS or Wasm).
        val blockingMain by creating { dependsOn(commonMain.get()) }
        // The JVM and Android share how a failed test's files are written and how its stack names it.
        val commonJvmMain by creating { dependsOn(blockingMain) }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        nativeMain.get().dependsOn(blockingMain)
        androidMain.dependencies {
            // compileOnly, NOT implementation: this module is published, and an instrumented-test
            // registry has no business on a consumer's runtime classpath. TestSkip.android.kt reads
            // instrumentation arguments through it because that is the only channel a host-side lane
            // has into a zygote-forked test process — see the KDoc there — and guards the call so the
            // class being absent off-device is a null, not a crash.
            compileOnly("androidx.test:runner:1.7.0")
        }
        jvmMain.dependencies {
            // compileOnly: published module. CoroutineDump reads DebugProbes only when a test's classpath carries the
            // library, so a consumer's runtime never does unless its tests add it.
            compileOnly(libs.kotlinx.coroutines.debug)
            // FailureEvidenceListener: a test runner's listener, found by ServiceLoader in the module whose tests list it.
            compileOnly("org.junit.platform:junit-platform-launcher:1.11.4")
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.debug)
            implementation(libs.lincheck)
        }
        // The tests the JVM and Android share: host-side on both, and on a device.
        val commonJvmTest by creating { dependsOn(commonTest.get()) }
        jvmTest.get().dependsOn(commonJvmTest)
        matching { it.name == "androidUnitTest" }.configureEach { dependsOn(commonJvmTest) }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                // FakeNetworkTests drive the connect and bind verbs over a FakeNetwork.
                implementation(project(":tcp"))
            }
        }
    }
}

// Lincheck on a JVM of its own, as for :udp (see the root build.gradle.kts): it fails open under another agent.
tasks.register<Test>("lincheckTest") {
    description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}

afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("lincheckTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*Lincheck*") }
    }
    // TwoCardsNetnsTest puts real sockets on a network, which a JVM does through this host's libraries, as an application adds them.
    for ((module, stage) in listOf(":tcp-natives" to "stageTcpnatNativeResources", ":udp-natives" to "stageQnetNativeResources")) {
        tasks.matching { it.name == "jvmTest" || it.name == "lincheckTest" }.configureEach { dependsOn("$module:$stage") }
        jvmTestTask.classpath += files(project(module).layout.buildDirectory.dir("generated-native-resources/jvmMain"))
    }
    tasks.named<Test>("jvmTest") {
        filter {
            excludeTestsMatching("*Lincheck*")
            isFailOnNoMatchingTests = false
            // The guard's red test makes a loop read a named pipe, which `mkfifo` makes: Windows has no such tool, nor a pipe a read can sit on this way.
            if (org.gradle.internal.os.OperatingSystem
                    .current()
                    .isWindows
            ) {
                excludeTestsMatching("com.ditchoom.testkit.flight.LoopGuardTests.aLoopReadingAPipeFailsTheTest")
            }
        }
        // settledRounds needs the JIT to compile on the calling thread, as the allocation gates' JVMs do.
        jvmArgs("-Xbatch")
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
    namespace = "com.ditchoom.testkit"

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

// --- Publishing ---
// Coordinates from testkit/gradle.properties (artifactName=testkit). Signing + Central
// upload engage only on a main-branch CI build supplying the in-memory PGP key; publishToMavenLocal
// needs none. Mirrors the sibling modules' publish setup.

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
