import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// :address (com.ditchoom:address, package com.ditchoom.address): the one place an IP endpoint is spelled. Port, LocalPort,
// Backlog, IpAddress (V4 or V6 with its zone), Host (a DNS name or an IP literal), SocketAddress and IpFamily, with the one
// IP-literal parser. Common code only: no expect declarations, no cinterop, no project dependencies. `verifyRuntimeGraph`
// (part of `check`) fails the build on any component beyond the Kotlin standard library.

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
        iosX64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    // Return-value checker: Full on main (every function's result counts), Check on tests (annotated ones only).
    targets.configureEach {
        compilations.configureEach {
            val mode = if (name.contains("test", ignoreCase = true)) "check" else "full"
            compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xreturn-value-checker=$mode") }
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

// The runtime graph of the published library is the Kotlin standard library and nothing else (as buffer's
// verifyRuntimeGraph). Fails on any other component in any main-source-set graph, so a dependency cannot arrive unnoticed.
val verifyRuntimeGraph by tasks.registering {
    group = "verification"
    description = "Fails if any main runtime graph of :address has a dependency beyond kotlin-stdlib."
    val mainGraphs = Regex("^(jvm|release|js|wasmJs|ios|macos|tvos|watchos|linux)\\w*(RuntimeClasspath|CompileKlibraries)$")
    val skipped = Regex("Test|Benchmark")
    val graphs =
        configurations
            .filter { it.isCanBeResolved && mainGraphs.matches(it.name) && !skipped.containsMatchIn(it.name) }
            .map { config ->
                config.name to
                    provider {
                        config.incoming.resolutionResult.allComponents
                            .filter { it.id !is org.gradle.api.artifacts.component.ProjectComponentIdentifier }
                            .mapNotNull { it.moduleVersion }
                            .map { "${it.group}:${it.name}" }
                            .sorted()
                    }
            }
    doLast {
        val violations = mutableListOf<String>()
        graphs.forEach { (name, components) ->
            components.get().forEach { module ->
                // kotlin-dom-api-compat is added by the Kotlin/JS plugin itself.
                val allowed =
                    module.startsWith("org.jetbrains.kotlin:kotlin-stdlib") ||
                        module == "org.jetbrains.kotlin:kotlin-dom-api-compat" ||
                        module == "org.jetbrains:annotations"
                if (!allowed) violations += "$name: $module"
            }
        }
        check(graphs.isNotEmpty()) { "verifyRuntimeGraph found no runtime graph to check; its configuration filter is stale." }
        check(violations.isEmpty()) {
            "A runtime dependency beyond kotlin-stdlib reached :address:\n" +
                violations.joinToString("\n") { "  $it" }
        }
        println("verifyRuntimeGraph: ${graphs.size} graphs checked (${graphs.joinToString { it.first }})")
    }
}
tasks.named("check") { dependsOn(verifyRuntimeGraph) }

// The allocation gates again with C2 off: a 0 B pass only C2's escape analysis earns shows here as bytes. Part of `check`.
val jvmAllocationC1Test by tasks.registering(Test::class) {
    description = "Runs the allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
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
    namespace = "com.ditchoom.address"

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

// --- Publishing --- (coordinates from address/gradle.properties; signing as for the sibling modules)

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
