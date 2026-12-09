import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// :http3 (com.ditchoom:http3, package com.ditchoom.http.h3): the HTTP/3 wire (RFC 9114) and QPACK (RFC 9204). Frames,
// SETTINGS, error codes and violations, field sections, instructions, and QPACK's encoder and decoder with their tables.
// Pure: no I/O, no QUIC and no kotlinx-coroutines (`verifyNoCoroutines`, part of `check`); socket-http3 runs it on QUIC.
// Frames and QPACK are @InternalHttpApi.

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
            // The seeded frame fuzzers run thousands of decodes and can exceed Mocha's 2s default.
            testTask { useMocha { timeout = "30s" } }
        }
    }
    wasmJs {
        browser()
        nodejs {
            // The seeded frame fuzzers run thousands of decodes and can exceed Mocha's 2s default.
            testTask { useMocha { timeout = "30s" } }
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
        }
        commonMain.dependencies {
            api(project(":http-core"))
            // api: the frame and QPACK codecs are its Codecs.
            api(libs.buffer.codec)
        }
        commonTest {
            // The frame codec written by hand from the RFC, the oracle of the generated one; socket-http3's loopback peer
            // speaks with it too.
            kotlin.srcDir("src/handwrittenCodec/kotlin")
            dependencies {
                implementation(kotlin("test"))
                // The QPACK that waited and locked with coroutines, which QpackReferenceTests holds this one to.
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

// The promise of the pure HTTP modules: no kotlinx-coroutines. On http3's main classpaths it may appear only through
// com.ditchoom:buffer*: buffer-codec 7.0.0-alpha02 exposes it on every target. That puts it in reach of this module's
// sources, so CoreDefaultsCheck (rule http3-coroutines) reads them for it. Test classpaths may use it.
val verifyNoCoroutines by tasks.registering {
    description = "Fails when kotlinx-coroutines reaches a main classpath of http3 other than through buffer"
    group = "verification"
    val roots =
        provider {
            kotlin.targets
                .flatMap { it.compilations }
                .filter { !it.name.contains("test", ignoreCase = true) }
                .flatMap { listOfNotNull(it.compileDependencyConfigurationName, it.runtimeDependencyConfigurationName) }
                .distinct()
                .filter { configurations.findByName(it)?.isCanBeResolved == true }
                .map {
                    it to
                        configurations
                            .getByName(it)
                            .incoming.resolutionResult.rootComponent
                }
        }
    doLast {
        val found = mutableListOf<String>()
        val viaBuffer = sortedSetOf<String>()
        val checked = mutableListOf<String>()
        roots.get().forEach { (name, root) ->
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
                    if (!throughBuffer) found += here else viaBuffer += "$name: $here"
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
                "http3 must not bring kotlinx-coroutines (a pure HTTP module). Found:\n  " + found.joinToString("\n  "),
            )
        }
        logger.lifecycle("verifyNoCoroutines: ${checked.size} main classpaths, no kotlinx-coroutines from http3")
        viaBuffer.forEach { logger.lifecycle("  through buffer only: $it") }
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
    namespace = "com.ditchoom.http.h3"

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

// --- Publishing --- (coordinates from http3/gradle.properties; signing as for the sibling modules)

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

// KSP-for-main: run the buffer-codec processor once on the common metadata compilation so the
// generated declarative codecs land in commonMain and every target compilation sees the same
// symbols (the KSP2 common-multiplatform shape; per-target runs would scatter sources). Mirrors
// buffer's own buffer-codec-test wiring.
dependencies {
    add("kspCommonMainMetadata", libs.buffer.codec.processor)
    add("kspCommonMainMetadata", libs.buffer.codec)
}

kotlin.sourceSets.named("commonMain") {
    kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name != "kspCommonMainKotlinMetadata") {
        dependsOn("kspCommonMainKotlinMetadata")
    }
}

// The per-target KSP tasks (kspKotlinJvm, kspDebugKotlinAndroid, kspKotlinMacosArm64, ...) also read that commonMain
// srcDir. Since KSP 2.3.13 they are no longer KotlinCompilationTasks, so the block above misses them and Gradle 9.9 fails
// the build on the implicit dependency. Order them after the common metadata run explicitly.
tasks
    .matching { it.name.startsWith("ksp") && it.name.contains("Kotlin") && it.name != "kspCommonMainKotlinMetadata" }
    .configureEach { dependsOn("kspCommonMainKotlinMetadata") }

// Publishing tasks (`sourcesJar`, per-target `<target>SourcesJar`, and the Dokka-backed
// `javadocJar`) package commonMain sources, which now include the KSP-generated srcDir — so they
// read `kspCommonMainKotlinMetadata`'s output and Gradle reports the same implicit-dependency
// validation error at publish time. Match by name (type-agnostic: the KMP source Jars are the base
// `jvm.tasks.Jar`, which `withType<bundling.Jar>` misses) like the ktlint wiring above.
// (buffer-codec-test doesn't need this: it isn't a published module, so it has no source Jars.)
tasks
    .matching {
        it.name == "sourcesJar" ||
            it.name.endsWith("SourcesJar") ||
            it.name == "javadocJar" ||
            it.name.endsWith("JavadocJar")
    }.configureEach {
        dependsOn("kspCommonMainKotlinMetadata")
    }
