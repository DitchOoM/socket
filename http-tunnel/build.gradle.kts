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

// A tunnel is opened on the HTTP/2 client connection of :http (requests and tunnels share one connection), and :http is a client
// an application uses directly, so this module is one too.
layer(LayerGroup.ClientsAndAdapters) {
    mayUse(":http")
}

// :http-tunnel (com.ditchoom:http-tunnel, package com.ditchoom.http.tunnel): the byte tunnel HTTP opens, one interface over
// HTTP/1.1 (Upgrade and CONNECT, RFC 9110) and HTTP/2 (extended CONNECT, RFC 8441): `TunnelOpener.open(request)` answers a
// `TunnelStream` (an io BidiStream) or a typed `TunnelRefusal`. The sans-io halves live in :http1 and :http2, which name no kotlinx-coroutines
// (CoreDefaultsCheck `http-machine-coroutines`); this module is where a suspend caller meets them, over any sans-io Transport.
// Everything public is @ExperimentalHttpApi until the HTTP family's 1.0 bar.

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
    // No sockets here (the TCP actuals throw, as in a JS browser): these suites bind and dial a real listener.
    val socketTests =
        listOf(
            "com.ditchoom.http.tunnel.EveryRunOfATunnelComesBackTest",
            "com.ditchoom.http.tunnel.Http2ServerTunnelTests",
            "com.ditchoom.http.tunnel.Http2ServedTunnelContractTests",
        )
    wasmJs {
        browser { testTask { socketTests.forEach(filter::excludeTestsMatching) } }
        nodejs { testTask { socketTests.forEach(filter::excludeTestsMatching) } }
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
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
        }
        commonMain.dependencies {
            api(project(":http"))
            api(project(":http-core"))
            api(project(":http1"))
            api(project(":http2"))
            api(project(":io"))
            api(project(":sans-io"))
            api(libs.kotlinx.coroutines.core)
        }
        commonTest { kotlin.srcDir("../test-shared/http-serving/kotlin") }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":http-tunnel-testkit"))
            implementation(project(":sans-io-testkit"))
            implementation(project(":io-testkit"))
        }
        // The interop peers: a real Node server on loopback, reached over this library's own TCP transport.
        jvmTest.dependencies {
            implementation(project(":tcp"))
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
    namespace = "com.ditchoom.http.tunnel"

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

// `-PallocTestJvmArgs="-XX:TieredStopAtLevel=1"` reruns the allocation gate without C2's escape analysis, so a gate that
// only passes because C2 removed an allocation shows it.
tasks.named<Test>("jvmTest") {
    providers.gradleProperty("allocTestJvmArgs").orNull?.let { extra -> jvmArgs(extra.split(" ")) }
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
