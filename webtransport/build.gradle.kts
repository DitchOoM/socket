import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Protocols) {
    // the HTTP message types a session's URL and request use; api
    mayUse(":http-core")
}

// K/N targets: Apple on a macOS host, Linux on a Linux host, unless `-PappleTargets=false` /
// `-PlinuxTargets=false` (see the root build.gradle.kts).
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

// WebTransport (RFC 9220 + draft-ietf-webtrans-http3): the session and its streams, as the io stream halves and openers.
//
// ONE API (`connectWebTransport(engine, url)`, the session, its streams, its failures, and a server's offer), two engines:
//   - jvm / android / native  -> :http3's `Http3WebTransport` (it depends on THIS module and implements the session over Extended
//                                CONNECT on QUIC) and its `serveWebTransport`. This module depends on neither :http3 nor :quic.
//   - browser (js / wasmJs)    -> `BrowserWebTransport`, in `browserMain`, over the platform's own `WebTransport` object. The browser
//                                does HTTP/3 internally, so there is no throwing stub anywhere.
//
// Target matrix mirrors :http3 (host-gated): Apple targets only on macOS, Linux-native only on Linux.
kotlin {
    jvmToolchain(25)

    // A failure that a caller drops is warned about, where the module marks what answers one (@MustUseReturnValues, MustUseReturnCheck).
    compilerOptions.freeCompilerArgs.add("-Xreturn-value-checker=check")

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        // Java 17 bytecode, the JVM floor shared by every module; the root build adds -Xjdk-release to match.
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    js {
        browser {
            // The non-gated surface smoke (src/browserSmoke) is node-only — exclude it from the browser
            // task so jsBrowserTest stays Chrome-free (the interop test below is the browser path).
            testTask {
                filter.excludeTestsMatching("com.ditchoom.webtransport.WebTransportSurfaceSmokeTest")
            }
            // The browser WebTransport interop test runs in real headless Chrome via Karma. Opt-in only
            // (`-PwtBrowserInterop`) so a default `jsBrowserTest` / CI `check` never requires Chrome.
            if (project.hasProperty("wtBrowserInterop")) {
                testTask {
                    useKarma { useChromeHeadless() }
                }
            }
        }
        nodejs {
            testTask {
                useMocha {
                    timeout = "30s"
                }
            }
        }
    }
    wasmJs {
        // The shared browser interop test (src/browserInterop, compiled for js AND wasmJs) returns the
        // wasmJs `Promise<JsAny?>` from GlobalScope.promise, which is gated behind ExperimentalWasmJsInterop.
        // It can't carry the wasmJs-only `@OptIn` (js wouldn't resolve it), so opt in at the target instead;
        // production wasmJs sources already file-opt-in, so this only covers the shared test.
        compilerOptions {
            optIn.add("kotlin.js.ExperimentalWasmJsInterop")
        }
        browser {
            // The non-gated surface smoke (src/browserSmoke) is node-only — exclude it from the browser
            // task so wasmJsBrowserTest stays Chrome-free (the interop test below is the browser path).
            testTask {
                filter.excludeTestsMatching("com.ditchoom.webtransport.WebTransportSurfaceSmokeTest")
            }
            // Same opt-in as js: run the wasmJs browser WebTransport interop test in real headless Chrome
            // via Karma under `-PwtBrowserInterop`, so the wasmJs reset → neutral-exception mapping is
            // Chrome-verified rather than merely compile-checked. A default `wasmJsBrowserTest` / CI `check`
            // never requires Chrome.
            if (project.hasProperty("wtBrowserInterop")) {
                testTask {
                    useKarma { useChromeHeadless() }
                }
            }
        }
        nodejs()
    }

    if (appleTargets) {
        // The Apple targets carry the API only; its HTTP/3 backing is :http3's. tvOS/watchOS have no quiche target.
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        // The Linux targets carry the API only; its HTTP/3 backing is :http3's.
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            // The module's whole public API carries it.
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
        }
        commonMain.dependencies {
            // The neutral API speaks the io stream halves and openers, buffer types and coroutines.
            // No :http3 / :quic-quiche here: :http3 depends on this module, not the other way round.
            api(libs.buffer)
            api(project(":io"))
            // socket-core (Transport SPI + SocketException hierarchy) — NOT the QUIC stack. Needed so
            // WebTransportTransport can implement the transport-agnostic Transport interface and map its
            // failures onto the unified SocketException family (RFC_UNIFIED_ESTABLISHMENT.md). Lightweight
            // pure-Kotlin base; safe on the browser classpath (its TCP entry points just throw there).
            api(project(":"))
            // The URL a session is dialed at is the typed `Url.Https`, parsed once by its owner.
            api(project(":http-core"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            // recordedTest: a failing test writes and names its connections' flight recordings.
            implementation(project(":testkit"))
        }

        // --- The split (see the module comment above) ---
        // `socketMain`: jvm + android + native, the platforms with raw sockets and QUIC. It holds only what says so
        // (`networkCapabilities`); the HTTP/3 backing is :http3's.
        val socketMain by creating {
            dependsOn(commonMain.get())
        }
        // `browserMain`: js + wasmJs. Wraps the native `WebTransport` object directly. Its `connectWebTransport` holds the
        // platform's `WebTransport` as the owner's session — the browser gives one session per `new WebTransport`.
        val browserMain by creating {
            dependsOn(commonMain.get())
        }

        jvmMain.get().dependsOn(socketMain)
        androidMain.get().dependsOn(socketMain)
        // nativeMain is the default-template parent of appleMain/linuxMain. It exists only when some native target is declared.
        if (appleTargets || linuxTargets) {
            named("nativeMain").get().dependsOn(socketMain)
        }

        jsMain.get().dependsOn(browserMain)
        wasmJsMain.get().dependsOn(browserMain)
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension).sourceSets.getByName("main").apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
    }
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    namespace = "com.ditchoom.webtransport"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The Apple WebTransport conformance suite's quiche server loads a loose PEM cert+key directly from the
// committed testcerts/cert.{crt,key} — exactly like JVM/Linux — so the Apple K/N test tasks need no
// cert-generation dependency.

// Non-gated public-API surface smoke (src/browserSmoke/kotlin), shared by jsTest + wasmJsTest. Unlike the
// interop test it needs no server and no Chrome, so it ships in every default build — but it's excluded
// from the browser test tasks (see the js/wasmJs `browser { testTask { filter… } }` above) so it runs on
// the node tasks only and the browser tasks stay Chrome-free.
for (smokeTestSourceSet in listOf("jsTest", "wasmJsTest")) {
    kotlin.sourceSets.named(smokeTestSourceSet) {
        kotlin.srcDir("src/browserSmoke/kotlin")
        dependencies {
            // the stream contracts every engine answers
            implementation(project(":io-testkit"))
        }
    }
}

// --- Browser WebTransport interop (opt-in: `-PwtBrowserInterop`) ---
// A real headless Chrome drives the production browserMain client against our own HTTP/3 server. scripts/browser-interop.sh starts the server
// (:http3's BrowserInteropServerMain), which writes build/wt-interop/config.properties, and then runs jsBrowserTest and wasmJsBrowserTest;
// `generateBrowserInteropConfig` compiles the server's port and certificate hash into both. What page and server agree on is
// src/browserInteropShared, which :http3's jvmTest compiles too. Opt-in, so that no other build needs a Chrome.
if (project.hasProperty("wtBrowserInterop")) {
    val interopConfigDir = layout.buildDirectory.dir("generated/wt-interop/kotlin")
    val generateBrowserInteropConfig =
        tasks.register("generateBrowserInteropConfig") {
            description = "Generate BrowserInteropConfig.kt from the running interop server's config.properties."
            val outDir = interopConfigDir
            val propsFile = layout.buildDirectory.file("wt-interop/config.properties")
            inputs.file(propsFile) // Absent without a server: the build fails, and no test is skipped.
            outputs.dir(outDir)
            doLast {
                val props =
                    Properties().apply {
                        propsFile
                            .get()
                            .asFile
                            .inputStream()
                            .use { load(it) }
                    }
                val pkgDir = outDir.get().dir("com/ditchoom/webtransport").asFile
                pkgDir.mkdirs()
                pkgDir.resolve("BrowserInteropConfig.kt").writeText(
                    """
                    package com.ditchoom.webtransport

                    internal object BrowserInteropConfig {
                        const val URL: String = "${props.getValue("url")}"
                        const val CERT_SHA256_HEX: String = "${props.getValue("certSha256")}"
                    }
                    """.trimIndent() + "\n",
                )
            }
        }
    for (testSourceSet in listOf("jsTest", "wasmJsTest")) {
        kotlin.sourceSets.named(testSourceSet) {
            kotlin.srcDir("src/browserInterop/kotlin")
            kotlin.srcDir("src/browserInteropShared/kotlin")
            kotlin.srcDir(interopConfigDir)
        }
    }
    tasks.named("compileTestKotlinJs") { dependsOn(generateBrowserInteropConfig) }
    tasks.named("compileTestKotlinWasmJs") { dependsOn(generateBrowserInteropConfig) }
}

// --- Publishing ---
// Coordinates come from webtransport/gradle.properties (artifactName=webtransport);
// the POM mirrors :http3. Signing + Maven Central upload only engage on a main-branch CI
// build that supplies the in-memory PGP key; `publishToMavenLocal` works locally without keys.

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
        // The string globs above match each file's path RELATIVE TO ITS SOURCE ROOT, so a generated
        // srcDir rooted under build/ (the wtBrowserInterop BrowserInteropConfig.kt) slips through — its
        // relative path has no "build"/"generated" segment. Exclude it by filename, which the
        // relative-path matcher does see.
        exclude("**/BrowserInteropConfig.kt")
    }
}
