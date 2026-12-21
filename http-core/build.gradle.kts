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

layer(LayerGroup.Protocols)

// :http-core (com.ditchoom:http-core, package com.ditchoom.http): what every HTTP version shares. Method, Status and
// HttpVersion as value classes with the registries' constants, well-known field names, request and response heads,
// the field-value grammar (tokens, quoted strings, lists, Content-Length, media types), content codings, head limits
// and the HTTP failures. Pure: no I/O and no kotlinx-coroutines (`verifyNoCoroutines`, part of `check`). Everything public is
// @ExperimentalHttpApi until the family's 1.0 bar.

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
        }
        commonMain.dependencies {
            // api: Fields, FieldName, End, Failure and Limit are in this module's signatures.
            api(project(":sans-io"))
            // api: Host, Port and Dial are in Origin's and Url's signatures.
            api(project(":address"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // The rules of a request's fields every HTTP version answers the same (h2spec's 8.1.2 rows, moved down): the shared rules run them first.
            implementation(project(":http-testkit"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// The promise of the pure HTTP modules: no kotlinx-coroutines (the check sans-io has). Every main compile classpath
// must be free of it, and on every main runtime classpath it may appear only through com.ditchoom:buffer, which brings
// it at runtime on Android (buffer-android) and JS/Wasm (kotlin-wrappers) as of 6.30.9; those paths are printed so the
// exception stays visible. Test classpaths may use it. A violation names the configuration and the path.
val verifyNoCoroutines by tasks.registering {
    description = "Fails when kotlinx-coroutines reaches a main classpath of http-core other than through buffer at runtime"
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
                "http-core must not bring kotlinx-coroutines (a pure HTTP module). Found:\n  " + found.joinToString("\n  "),
            )
        }
        logger.lifecycle("verifyNoCoroutines: ${checked.size} main classpaths, no kotlinx-coroutines from http-core")
        viaBuffer.forEach { logger.lifecycle("  at runtime through buffer only: $it") }
    }
}
tasks.named("check") { dependsOn(verifyNoCoroutines) }

// Third-party notice: the HPACK Huffman code table (RFC 7541 Appendix B) is copied from an IETF RFC (code components, Revised BSD), and its licence travels with the artifact:
// META-INF/third-party/ietf-rfc.md in the jar and the aar, and `ThirdPartyNotices.TEXTS` in the klibs (see GenerateThirdPartyNoticeHolder).
val thirdPartyNoticesDir = layout.buildDirectory.dir("generated/third-party-notices")
val syncThirdPartyNotices by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md")) { into("META-INF/third-party") }
    into(thirdPartyNoticesDir)
}
val thirdPartyNoticeFiles = files(thirdPartyNoticesDir).builtBy(syncThirdPartyNotices)
// AGP's source set does not carry a file collection's task dependency: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(syncThirdPartyNotices) }
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/nativeMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md"))
    packageName.set("com.ditchoom.http")
    about.set("The licence of the HPACK Huffman code table (RFC 7541 Appendix B).")
    outputDir.set(thirdPartyNoticeHolderDir)
}
kotlin.sourceSets.named("commonMain") { resources.srcDir(thirdPartyNoticeFiles) }
kotlin.sourceSets.matching { it.name == "nativeMain" }.configureEach {
    kotlin.srcDir(generateThirdPartyNoticeHolder.map { thirdPartyNoticeHolderDir })
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .resources
        .srcDir(thirdPartyNoticeFiles)
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.http"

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

// --- Publishing --- (coordinates from http-core/gradle.properties; signing as for the sibling modules)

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
