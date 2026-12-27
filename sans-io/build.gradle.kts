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

layer(LayerGroup.Vocabulary) {
    // End, Failure, EndCode and Limit are in the contract signatures; api
    mayUse(":outcome")
    // the buffer types are in the contract signatures; api
    mayUsePublished("com.ditchoom:buffer")
    // ByteSegments (Inlet.keep, Outlet.link) is buffer-pool owned bytes; api
    mayUsePublished("com.ditchoom:buffer-pool")
}

// :sans-io (com.ditchoom:sans-io, package com.ditchoom.sansio): the protocol contract every machine and every transport
// shares. Machine, Inlet/Outlet, Carrier, the answers (Want, Next, Mark), ends, limits, the clock and the
// ordered-completion ring. No I/O and no kotlinx-coroutines: `verifyNoCoroutines` (part of `check`) fails the build if
// any main classpath of this module resolves one. Everything public is @ExperimentalSansIoApi until the 1.0 bar.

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
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.sansio.InternalSansIoApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        commonMain.dependencies {
            // api: ReadBuffer and WriteBuffer are in the contract's signatures. buffer has no coroutines dependency.
            api(libs.buffer)
            // api: ByteSegments (Inlet.keep, Outlet.link) is buffer-pool's owned bytes. buffer-pool has no coroutines either.
            api(libs.buffer.pool)
            // api: End, Failure, EndCode and Limit are in the contract's signatures. Depends on the Kotlin stdlib only.
            api(project(":outcome"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
        // The compiler itself, to prove that tolerating a rule with no Tolerable leaf does not compile (NotTolerableDoesNotCompileTest).
        jvmTest.dependencies {
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
    }
}

// The contract's promise: sans-io adds no kotlinx-coroutines. Every main compile classpath (what sans-io code can call)
// must be free of it, and on every main runtime classpath it may appear only through com.ditchoom:buffer, which brings
// it at runtime on Android (buffer-android) and JS/Wasm (kotlin-wrappers) as of 6.30.9; those paths are printed so the
// exception stays visible. Test classpaths may use it. A violation names the configuration and the path.
val verifyNoCoroutines by tasks.registering {
    description = "Fails when kotlinx-coroutines reaches a main classpath of sans-io other than through buffer at runtime"
    group = "verification"
    val roots =
        provider {
            kotlin.targets
                .flatMap { it.compilations }
                .filter { !it.name.contains("test", ignoreCase = true) }
                .flatMap { c ->
                    listOf(c.compileDependencyConfigurationName to true) +
                        listOfNotNull(c.runtimeDependencyConfigurationName).map { it to false }
                }.distinct()
                .filter { (name, _) -> configurations.findByName(name)?.isCanBeResolved == true }
                .map { (name, compile) ->
                    Triple(
                        name,
                        compile,
                        configurations
                            .getByName(name)
                            .incoming.resolutionResult.rootComponent,
                    )
                }
        }
    doLast {
        val found = mutableListOf<String>()
        val viaBuffer = sortedSetOf<String>()
        val checked = mutableListOf<String>()
        roots.get().forEach { (name, compile, root) ->
            checked += name
            val seen = HashSet<Pair<String, Boolean>>()
            val pending = ArrayDeque(listOf(Triple(root.get(), false, name)))
            while (pending.isNotEmpty()) {
                val (c, throughBuffer, path) = pending.removeFirst()
                val id = c.moduleVersion
                val key = "${id?.group}:${id?.name}" to throughBuffer
                if (!seen.add(key)) continue
                val here = if (id == null) path else "$path -> ${id.group}:${id.name}:${id.version}"
                if (id != null && id.group == "org.jetbrains.kotlinx" && id.name.startsWith("kotlinx-coroutines")) {
                    if (compile || !throughBuffer) found += here else viaBuffer += "$name: $here"
                }
                val buffer = throughBuffer || (id != null && id.group == "com.ditchoom" && id.name.startsWith("buffer"))
                c.dependencies
                    .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .forEach { pending.add(Triple(it.selected, buffer, here)) }
            }
        }
        if (checked.isEmpty()) throw GradleException("verifyNoCoroutines resolved no main classpath; refusing to pass an empty check")
        if (found.isNotEmpty()) {
            throw GradleException(
                "sans-io must not bring kotlinx-coroutines (contract rule: no coroutines library). Found:\n  " + found.joinToString("\n  "),
            )
        }
        logger.lifecycle("verifyNoCoroutines: ${checked.size} main classpaths, no kotlinx-coroutines from sans-io")
        viaBuffer.forEach { logger.lifecycle("  at runtime through buffer only: $it") }
    }
}
tasks.named("check") { dependsOn(verifyNoCoroutines) }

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
    namespace = "com.ditchoom.sansio"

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

// --- Publishing --- (coordinates from sans-io/gradle.properties; signing as for the sibling modules)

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
