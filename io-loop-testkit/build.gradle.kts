import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // KnownEdge and HostSystem: the pollers' edges are findings of the same kind; api
    mayUse(":io-testkit")
}

// :io-loop-testkit (package com.ditchoom.io.loop.testkit): the contract every loop part passes, written once against the seams
// and run against each implementation. PollerContract takes a poller factory and a source the poller can watch; LoopContract
// takes a running loop (its driver, port and poller together). Each suite is an abstract test class a test subclasses with
// its factory: io-loop's own parts run it here, QUIC's loop and native poller in :quic-quiche. Not published yet.

val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)

    // Bytecode 17, as every other module: the quiche JVM lane runs its tests on a JDK 17 launcher and loads these suites.
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    if (appleTargets) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
    }

    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
        }
        commonMain.dependencies {
            api(project(":io-loop"))
            api(project(":io-testkit"))
            // api: the suites are test classes their users subclass, so kotlin-test's annotations are their API.
            api(kotlin("test"))
        }
        // kotlin-test's @Test is an expect annotation; a main compilation on the JVM is given no JUnit variant, so both
        // frameworks' annotations are compiled in and the consumer's test runtime picks (as :io-testkit does).
        jvmMain.dependencies {
            compileOnly(kotlin("test-junit"))
            compileOnly(libs.junit.jupiter.api)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

// The scripts put a selector, a clock and a thread of their own under the production loop, by its internal constructors: the kit's JVM
// main compilation is a friend of :io-loop's. The jar is what its class path names, so the friend path is the jar.
evaluationDependsOn(":io-loop")
kotlin.targets
    .getByName("jvm")
    .compilations
    .getByName("main")
    .compileTaskProvider
    .configure {
        (this as org.jetbrains.kotlin.gradle.tasks.KotlinCompile).friendPaths.from(project(":io-loop").tasks.named("jvmJar"))
    }

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
