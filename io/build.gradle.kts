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

layer(LayerGroup.Contracts) {
    // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is :transport-network,
    // which they do not depend on either. A new edge from one of them to either is a red build.
    runtimeNeverDependsOn(":network-monitor")
    runtimeNeverDependsOn(":transport-network")
}

// :io (com.ditchoom:io, package com.ditchoom.io): the byte layer every transport shares, under the network contract. The
// byte-in and byte-out verbs (read, receive, send, write), Deadline and the typed ends, the ByteLink a sans-io machine
// is driven over and `drive`, and the chunk machinery (receive-chunk pool, packing writer, leases) behind a stream's
// scoped reads. No network type and no file type: `transport` (addresses, dialing, TLS) and later `file` sit on it.
// Public: the verbs and Deadline. @InternalIoApi: ByteLink, drive and the chunk machinery.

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

    // Every Outcome a link answers is one a caller must read.
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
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
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.io.datagram.InternalLinkLoopApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
        }
        commonMain.dependencies {
            // The byte contract (ReadBuffer, the codecs the byte verbs take) and the coroutines every suspend verb names.
            api(libs.buffer)
            api(libs.buffer.codec)
            api(libs.kotlinx.coroutines.core)
            // The sans-io contract a ByteLink drives: the receive-chunk pool lends its chunks as `Kept`.
            api(project(":sans-io"))
            // Every read and send answers an Outcome, and every loop an End: both are part of the public surface.
            api(project(":outcome"))
            // The one IP address, port and endpoint types a datagram route converts to and from (PeerKey).
            api(project(":address"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            // The sans-io test kit: the driver is run by sessions over a link.
            implementation(project(":sans-io-testkit"))
            // The in-memory byte streams and links, and the ByteLink conformance kit, with no network.
            implementation(project(":io-testkit"))
        }
        // JVM and Android share one source set; the default hierarchy template has no such intermediate.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        jvmTest.dependencies {
            implementation(libs.lincheck)
            // The compiler itself, to prove that `reset` / `stop` on a plain half do not compile (StreamHalvesDoNotCompileTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }

        // POSIX code every native target shares (the descriptor limit), added per leaf: compileAppleMainKotlinMetadata
        // cannot resolve the Apple-specific types of a shared Apple source set.
        val posixNativeImplDir = file("src/posixNativeImpl/kotlin")
        if (appleTargets) {
            listOf(
                "macosArm64Main",
                "iosArm64Main",
                "iosSimulatorArm64Main",
                "tvosArm64Main",
                "tvosSimulatorArm64Main",
                "watchosDeviceArm64Main",
                "watchosSimulatorArm64Main",
            ).forEach { sourceSetName ->
                findByName(sourceSetName)?.kotlin?.srcDir(posixNativeImplDir)
                findByName(sourceSetName)?.kotlin?.srcDir(file("src/appleNativeImpl/kotlin"))
            }
        }
        if (linuxTargets) {
            named("linuxMain") {
                kotlin.srcDir(posixNativeImplDir)
            }
        }
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    // The baseline profile this module's AAR ships (generated and split by benchmarks/android-app).
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .baselineProfiles
        .srcDir("src/androidMain/baselineProfiles")
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.io"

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

// --- Publishing --- (coordinates from io/gradle.properties; signing as for the sibling modules)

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
