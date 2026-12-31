import com.ditchoom.conventions.LayerGroup
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Protocols) {
    // the HTTP message types the upgrade request and its refusal use; api
    mayUse(":http-core")
    // the HTTP/1.1 wire the upgrade is written and read with
    mayUse(":http1")
}

// This module is built as anybody outside the library would build it: `checkNoSocketInternals` (part of `check`) fails when production code
// opts in to an internal marker of socket.
apply(from = "gradle/no-socket-internals.gradle.kts")

// :websocket (com.ditchoom:websocket, package com.ditchoom.websocket): RFC 6455 WebSocket as a sans-io carrier machine, with permessage-deflate
// (RFC 7692). It sits beside the HTTP modules and depends only on what they depend on (:http-core, :http1 and below), never the other way.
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
        // Java 17 bytecode, the JVM floor shared by every module; the root build adds -Xjdk-release to match.
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        nodejs {
            testTask {
                useMocha {
                    timeout = if (project.hasProperty("integrationTests")) "3600s" else "120s"
                }
                // The browser tests dial a server the Karma config starts; Node has none.
                filter.excludeTestsMatching("*BrowserTest*")
            }
        }
        browser {
            testTask {
                // Only the tests written for a page: the Node-socket tests of common code cannot run in one.
                filter.includeTestsMatching("*BrowserTest*")
                useKarma { useChromeHeadless() }
            }
        }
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
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
        commonMain.dependencies {
            api(project(":outcome"))
            api(project(":sans-io"))
            api(project(":io"))
            api(project(":sans-io-call"))
            api(project(":http-core"))
            implementation(project(":http1"))
            api(libs.buffer)
            api(libs.buffer.text)
            implementation(libs.buffer.compression)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":sans-io-testkit"))
            implementation(project(":testkit"))
            implementation(project(":transport-network"))
            implementation(project(":network-monitor"))
            // The loopback run of the Autobahn rows dials and listens on real sockets, on every target.
            implementation(project(":tcp"))
            implementation(project(":address"))
        }
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        // Everything that is not a JVM deflates through buffer-compression's zlib bindings.
        val nonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jsMain.get().dependsOn(nonJvmMain)
        // Native inflates through buffer-compression too; JS has its own inflater (jsMain).
        if (appleTargets || linuxTargets) {
            named("nativeMain").get().dependsOn(nonJvmMain)
        }
        // The Autobahn client and other integration runs dial real sockets.
        jvmTest.dependencies {
            // The compiler itself, to prove that tolerating masking does not compile (MaskingIsNotTolerableTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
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
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.websocket"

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

// Integration runs (Autobahn) are opt-in: -PintegrationTests. The fuzzingserver host comes from AUTOBAHN_HOST.
tasks.withType<Test>().configureEach {
    systemProperty("integrationTests", project.hasProperty("integrationTests").toString())
    System.getenv().filterKeys { it.startsWith("AUTOBAHN_") }.forEach { (k, v) -> environment(k, v) }
    // Gradle does not track a test's environment or system properties: declare each as an input.
    inputs.property("integrationTests", project.hasProperty("integrationTests"))
    System.getenv().filterKeys { it.startsWith("AUTOBAHN_") }.forEach { (k, v) -> inputs.property("env.$k", v) }
    maxHeapSize = "1g"
    // Integration runs only: extra JVM flags for the test JVM, e.g. -XX:MaxDirectMemorySize=64m.
    System.getenv("AUTOBAHN_JVM_ARGS")?.let { jvmArgs(it.split(" ").filter(String::isNotBlank)) }
}

// --- Publishing --- (coordinates from websocket/gradle.properties; signing as for the sibling modules)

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
    // 1.5.0's parser refuses a context parameter (`context(memory: BufferFactory)`), which the machine's functions declare.
    version.set("1.8.0")
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
