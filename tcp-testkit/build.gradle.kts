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
    // the stream and link contracts this kit binds to TCP, and the pair/factory types they take; api
    mayUse(":io-testkit")
}

// :io-testkit (com.ditchoom:io-testkit, package com.ditchoom.io.testkit): the fixtures a byte-level or file-level test stands on,
// with no network: in-memory ByteLink / ByteIn / ByteOut fakes, FakeFileSystem (in memory, with scriptable faults) and the
// conformance kits ByteLinkContract and FileContract that every link and every file engine runs. Split from :testkit
// (F3 of the files-on-the-loop design), which stays the network's: its fakes need :tcp.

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
        freeCompilerArgs.add("-Xexpect-actual-classes")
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
    // No sockets on wasm (the TCP actuals throw "Sockets are not supported in WASM"): the recording suite dials real loopback pairs.
    wasmJs {
        browser { testTask { filter.excludeTestsMatching("com.ditchoom.tcp.testkit.contract.LoopbackTcpRecordingContractTests") } }
        nodejs { testTask { filter.excludeTestsMatching("com.ditchoom.tcp.testkit.contract.LoopbackTcpRecordingContractTests") } }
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
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
        }
        commonMain.dependencies {
            api(project(":tcp"))
            api(project(":io-testkit"))
            api(libs.kotlinx.coroutines.test)
            // api: the contract kits are test classes their users subclass, so kotlin-test's annotations are their API.
            api(kotlin("test"))
        }
        // The module's own tests: kotlin-test brings the JUnit 4 variant on the Android unit-test classpath (testDebugUnitTest failed to start
        // without it: "Failed to load JUnit 4"); :io-testkit declares the same.
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // kotlin-test's @Test is an expect annotation; on the JVM a main compilation is not given a JUnit variant the way a test
        // compilation is. Both frameworks' annotations are compiled in (kotlin-test-junit's @Test is JUnit 4's; JupiterTest is
        // JUnit 5's) and neither framework is published as a dependency: the consumer's test runtime picks, and an annotation
        // whose class is absent is ignored. (The same arrangement as :sans-io-testkit's ContractSuite.)
        jvmMain.dependencies {
            compileOnly(kotlin("test-junit"))
            compileOnly(libs.junit.jupiter.api)
        }
        androidMain.dependencies {
            compileOnly(kotlin("test-junit"))
            compileOnly(libs.junit.jupiter.api)
        }
        // JVM and Android share one source set; the default hierarchy template has no such intermediate.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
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
    namespace = "com.ditchoom.tcp.testkit"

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

// --- Publishing --- (coordinates from this module's gradle.properties; signing as for the sibling modules)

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
