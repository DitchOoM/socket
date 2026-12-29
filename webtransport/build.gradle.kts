import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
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

// --- Browser WebTransport interop (opt-in: `-PwtBrowserInterop`) ---
// Real headless Chrome (via Karma) drives the production browserMain WebTransport wrapper against an
// externally-launched bindHttp3 (the BrowserInteropServer harness, JVM/quiche). By default the harness
// presents a PeerCertificate the library mints at startup, so Chrome judges the WebTransport peer role
// itself. Chrome accepts a self-signed leaf only via serverCertificateHashes (EC P-256, ≤14 days).
// `-Dwt.interop.cert=pinned` instead serves the keytool fixture this task writes into the gitignored
// testcerts/ (a committed one would be a guaranteed expiry flake); that lane runs
// `:webtransport:generateWebTransportPinnedCert` before launching BrowserInteropServer.
val generateWebTransportPinnedCert =
    tasks.register("generateWebTransportPinnedCert") {
        group = "verification"
        description = "Generate the W3C serverCertificateHashes `pinned` EC P-256 fixture (pinned.{crt,key,sha256})."
        val certDir = projectDir.resolve("testcerts")
        val exts = listOf("crt", "key", "sha256")
        outputs.files(exts.map { certDir.resolve("pinned.$it") })
        // Up-to-date only while the existing leaf still has >3 days left (short-lived by design).
        outputs.upToDateWhen {
            if (!exts.all { certDir.resolve("pinned.$it").exists() }) {
                false
            } else {
                try {
                    val cert =
                        certDir.resolve("pinned.crt").inputStream().use {
                            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
                        }
                    cert.notAfter.time - System.currentTimeMillis() > 3L * 24 * 60 * 60 * 1000
                } catch (_: Exception) {
                    false
                }
            }
        }
        doLast {
            val javaHome = File(System.getProperty("java.home"))
            val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            val keytool = javaHome.resolve(if (isWindows) "bin/keytool.exe" else "bin/keytool").absolutePath
            certDir.mkdirs()
            val tmpP12 = temporaryDir.resolve("pinned.p12").also { it.delete() }
            val gen =
                ProcessBuilder(
                    keytool,
                    "-genkeypair",
                    "-alias",
                    "pinned",
                    "-keyalg",
                    "EC",
                    "-groupname",
                    "secp256r1",
                    "-sigalg",
                    "SHA256withECDSA",
                    "-validity",
                    "13",
                    "-dname",
                    "CN=localhost",
                    "-ext",
                    "san=dns:localhost,ip:127.0.0.1",
                    "-ext",
                    "eku=serverAuth",
                    "-keystore",
                    tmpP12.absolutePath,
                    "-storetype",
                    "PKCS12",
                    "-storepass",
                    "testpass",
                    "-keypass",
                    "testpass",
                ).redirectErrorStream(false).start()
            val genErr = gen.errorStream.bufferedReader().readText()
            if (gen.waitFor() != 0) throw GradleException("keytool -genkeypair failed for pinned:\n$genErr")

            val exp =
                ProcessBuilder(
                    keytool,
                    "-exportcert",
                    "-rfc",
                    "-alias",
                    "pinned",
                    "-keystore",
                    tmpP12.absolutePath,
                    "-storepass",
                    "testpass",
                ).start()
            val certPem = exp.inputStream.bufferedReader().readText()
            val expErr = exp.errorStream.bufferedReader().readText()
            if (exp.waitFor() != 0) throw GradleException("keytool -exportcert failed for pinned:\n$expErr")

            val ks = KeyStore.getInstance("PKCS12")
            tmpP12.inputStream().use { ks.load(it, "testpass".toCharArray()) }
            val key = ks.getKey("pinned", "testpass".toCharArray()) as PrivateKey
            val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)
            val keyPem = "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n"
            val x509 = CertificateFactory.getInstance("X.509").generateCertificate(certPem.byteInputStream()) as X509Certificate
            val sha256Hex = MessageDigest.getInstance("SHA-256").digest(x509.encoded).joinToString("") { "%02x".format(it) }
            certDir.resolve("pinned.crt").writeText(certPem)
            certDir.resolve("pinned.key").writeText(keyPem)
            certDir.resolve("pinned.sha256").writeText(sha256Hex)
        }
    }

// `pinned` EC P-256 leaf — the only self-signed path a browser accepts (W3C serverCertificateHashes).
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

// The harness binds an ephemeral port and writes build/wt-interop/config.properties (url + leaf hash);
// `generateBrowserInteropConfig` bakes that into BrowserInteropConfig.kt so the js/wasmJs tests compile
// against the actual port (no fixed ports, no runtime Karma fetch). The interop test source set
// (src/browserInterop/kotlin) is shared by both jsTest and wasmJsTest. Orchestration:
// scripts/browser-interop.sh starts the server, runs jsBrowserTest + wasmJsBrowserTest, then stops it.
// Gated so default builds/CI never require Chrome.
if (project.hasProperty("wtBrowserInterop")) {
    val interopConfigDir = layout.buildDirectory.dir("generated/wt-interop/kotlin")
    val configProps = layout.buildDirectory.file("wt-interop/config.properties")
    val generateBrowserInteropConfig =
        tasks.register("generateBrowserInteropConfig") {
            description = "Generate BrowserInteropConfig.kt from the running interop server's config.properties."
            val outDir = interopConfigDir
            val propsFile = configProps
            outputs.dir(outDir)
            outputs.upToDateWhen { false } // input is a runtime-written file; never cache
            doLast {
                val props = Properties()
                val f = propsFile.get().asFile
                if (f.exists()) f.inputStream().use { props.load(it) }
                val url = props.getProperty("url", "")
                val hash = props.getProperty("certSha256", "")
                val pkgDir = outDir.get().dir("com/ditchoom/webtransport").asFile
                pkgDir.mkdirs()
                pkgDir.resolve("BrowserInteropConfig.kt").writeText(
                    """
                    package com.ditchoom.webtransport

                    internal object BrowserInteropConfig {
                        const val URL: String = "$url"
                        const val CERT_SHA256_HEX: String = "$hash"
                    }
                    """.trimIndent() + "\n",
                )
            }
        }
    // The interop test (src/browserInterop/kotlin) is platform-neutral browser code — it speaks only the
    // neutral WebTransport API + buffer types (allocateNative is the one allocator js and wasmJs share), so
    // the SAME source set compiles into both the jsTest and wasmJsTest binaries. Adding it as a srcDir to
    // each (rather than an expect/actual source-set hierarchy) keeps the wiring symmetric with how jsTest
    // already consumed it. Both also pick up the generated BrowserInteropConfig (port + leaf hash).
    for (testSourceSet in listOf("jsTest", "wasmJsTest")) {
        kotlin.sourceSets.named(testSourceSet) {
            kotlin.srcDir("src/browserInterop/kotlin")
            kotlin.srcDir(interopConfigDir)
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
            }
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
