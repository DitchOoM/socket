import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The serialization compiler plugin at the catalog's Kotlin version (its tests declare @Serializable types). Not in
// the catalog's plugins: that file is hashed into the native cache keys.
buildscript {
    val kotlinVersion =
        rootDir
            .resolve("gradle/libs.versions.toml")
            .readLines()
            .first { it.startsWith("kotlin = ") }
            .substringAfter('"')
            .substringBefore('"')
    dependencies { classpath("org.jetbrains.kotlin:kotlin-serialization:$kotlinVersion") }
}

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.ksp)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.ClientsAndAdapters) {
    // BodyDecoder / BodyEncoder and the Json strategies are in its signatures; api
    mayUse(":http")
}

apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

// :http-json (com.ditchoom:http-json, package com.ditchoom.http.json): JSON bodies for the HTTP client through
// kotlinx-serialization's kotlinx-io stream bridge (kotlinx-serialization-json-io over buffer-kotlinx-io): one copy each
// way, no ByteArray. What a generated client uses for a @Serializable body type.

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
    jvmToolchain(21)
    explicitApi()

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

    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
            languageSettings.optIn("com.ditchoom.http.client.HttpBindingApi")
        }
        commonMain.dependencies {
            // api: BodyDecoder / BodyEncoder and kotlinx-serialization's Json and strategies are in its signatures.
            api(project(":http"))
            api("org.jetbrains.kotlinx:kotlinx-serialization-json-io:${providers.gradleProperty("kotlinxSerializationVersion").get()}")
            implementation("com.ditchoom:buffer-kotlinx-io:${libs.versions.buffer.get()}")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":sans-io-testkit"))
            // The codec's verbs on the client, against a server on the test's own network.
            implementation(project(":http-testkit"))
        }
        // The generated client end to end: KSP runs :http-ksp over the test APIs; a real TCP socket reaches a JDK
        // HTTP/1.1 server. JVM only: the generator's output is plain common Kotlin, compiled here for one target.
        jvmTest.dependencies {
            implementation(project(":tcp"))
        }
    }
}

dependencies {
    add("kspJvmTest", project(":http-ksp"))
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
    namespace = "com.ditchoom.http.json"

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

// --- Publishing --- (coordinates from http-json/gradle.properties; signing as for the sibling modules)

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

// The allocation gate again with C2 off: bytes that only C2's escape analysis removes show here. Part of `check`.
val jvmAllocationC1Test by tasks.registering(Test::class) {
    description = "Runs the generated GET's allocation gate with -XX:TieredStopAtLevel=1 (no C2)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    jvmArgs("-XX:TieredStopAtLevel=1")
}
afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("jvmAllocationC1Test") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*AllocationTest") }
    }
}
tasks.named("check") { dependsOn(jvmAllocationC1Test) }

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
