import com.ditchoom.conventions.LayerGroup
import com.ditchoom.conventions.lincheckPart
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.lang.management.ManagementFactory
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.dokka)
    signing
    id("com.ditchoom.conventions")
    // Put on the build classpath once; each module gets it applied by the conventions plugin (version: gradle.properties pokoVersion).
    id("dev.drewhamilton.poko") apply false
}

layer(LayerGroup.Contracts) {
    // the byte layer (ByteIn/ByteOut, Deadline, ByteLink) the transports implement; api
    mayUse(":io")
    // the interceptors and retry policy a transport config wraps its dials and opens in; api
    mayUse(":sans-io-call")
    // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is :transport-network,
    // which they do not depend on either. A new edge from one of them to either is a red build.
    runtimeNeverDependsOn(":network-monitor")
    runtimeNeverDependsOn(":transport-network")
}

// The published com.ditchoom artifacts this build depends on (the buffer repo's), placed by the owner's O5 decision: the buffer family is
// Vocabulary, its test kit is Support. A com.ditchoom coordinate missing here fails the layering check on the build that first uses it.
publishedLayers {
    place("com.ditchoom:buffer", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-android", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-codec", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-codec-processor", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-codec-schema", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-compression", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-crypto", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-crypto-android", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-kotlinx-io", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-pool", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-text", LayerGroup.Vocabulary)
    place("com.ditchoom:buffer-testkit", LayerGroup.Support)
}

apply(from = "gradle/setup.gradle.kts")

// What a red, crashed or hung test task leaves behind (REPRODUCE note, one folder per run, no-progress watchdog): one script, see its header.
apply(from = "gradle/failure-evidence.gradle.kts")

// The publishing configuration of the JVM natives modules (:udp-natives, :tcp-natives and their host artifacts), written once.
// gradle/natives-artifacts.gradle.kts is a script plugin, which cannot see the publishing plugin's types; this build can.
extra["configureNativesPublishing"] =
    { target: Project, jvmArtifact: Boolean, sign: Boolean ->
        target.extensions.configure<com.vanniktech.maven.publish.MavenPublishBaseExtension> {
            // Maven Central requires a sources and a javadoc jar of every artifact; there is nothing to put in them.
            if (jvmArtifact) {
                configure(
                    com.vanniktech.maven.publish.JavaLibrary(
                        javadocJar =
                            com.vanniktech.maven.publish.JavadocJar
                                .Empty(),
                        sourcesJar =
                            com.vanniktech.maven.publish.SourcesJar
                                .Sources(),
                    ),
                )
            }
            if (sign) {
                publishToMavenCentral()
                signAllPublications()
            }
            coordinates(
                target.property("publishedGroupId").toString(),
                target.property("artifactName").toString(),
                target.version.toString(),
            )
            pom {
                name.set(target.property("libraryName").toString())
                description.set(target.property("libraryDescription").toString())
                url.set(target.property("siteUrl").toString())
                licenses {
                    license {
                        name.set(target.property("licenseName").toString())
                        url.set(target.property("licenseUrl").toString())
                    }
                }
                developers {
                    developer {
                        id.set(target.property("developerId").toString())
                        name.set(target.property("developerName").toString())
                        email.set(target.property("developerEmail").toString())
                    }
                }
                organization { name.set(target.property("developerOrg").toString()) }
                scm {
                    connection.set(target.property("gitUrl").toString())
                    developerConnection.set(target.property("gitUrl").toString())
                    url.set(target.property("siteUrl").toString())
                }
            }
        }
    }

group = "com.ditchoom"

// Version of the canonical :boringssl-canonical OWNER klib: the single libcrypto.a/libssl.a every linux K/N final link
// embeds (api dep on linuxMain, so :tcp and :quic-quiche get it through this module). Overridable via -P. The
// BoringSSL headers :tcp's TLS cinterop compiles against are provisioned there (boringssl-kmp provision plugin).
val boringsslOwnerVersion = providers.gradleProperty("boringsslOwnerVersion").getOrElse("0.0.6")

val isRunningOnGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
// Kotlin/Native targets: Apple targets are declared on a macOS host, Linux targets on a Linux host.
// `-PappleTargets=false` / `-PlinuxTargets=false` leave a family out for an invocation that builds only
// JVM code: a JVM compile that reads commonMain metadata (:http3's KSP codecs) otherwise pulls
// that family's cinterops, the commonizer and the K/N toolchain into its graph. Every module reads both
// properties the same way, so project dependencies always agree on the target set.
val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)

// Binary-compatibility gate for every published module: `checkKotlinAbi` (part of `check`) compares
// the public ABI against the dumps committed under each module's `api/` directory, and
// `updateKotlinAbi` rewrites them after an intentional change.
//
// A multiplatform module's klib dump records the exact target set it was taken from, and the target
// set is host-dependent: macOS declares the Apple targets, Linux declares linuxX64 + linuxArm64
// (linuxArm64 is cross-compiled from x64 — Kotlin/Native has no linux-aarch64 host). Neither host can
// build the other family, and they are not merely "unsupported" targets the plugin could infer
// (keepLocallyUnsupportedTargets): they are not declared at all. So each host family keeps its OWN
// committed dump under `api/<host>/` and verifies exactly what it builds:
//   api/macos/  jvm, android, and a klib dump of JS + Wasm + every Apple target  (macos-latest CI lane)
//   api/linux/  jvm, android, and a klib dump of JS + Wasm + linuxX64 + linuxArm64 (ubuntu-24.04 lane)
// The JVM/Android dumps appear in both and must agree. After an intentional ABI change run
// `./gradlew updateKotlinAbi` on a Mac for api/macos; for api/linux take the `abi-dumps-linux`
// artifact the failing Linux `ABI` job uploads (or run updateKotlinAbi on a Linux x64 host).
// A host that declares neither family (`-PappleTargets=false -PlinuxTargets=false`) does not validate
// the multiplatform modules. The JVM-only quic-trace-tools is host-independent and keeps `api/`.
val abiHost =
    when {
        appleTargets -> "macos"
        linuxTargets -> "linux"
        else -> null
    }
allprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
        if (abiHost != null) {
            pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
                extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
                    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
                    abiValidation {
                        referenceDumpDir.set(layout.projectDirectory.dir("api/$abiHost"))
                    }
                }
            }
        }
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
                @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
                abiValidation()
            }
        }
    }
}

// -PbufferVersion=<version> resolves com.ditchoom:buffer* at that version from ~/.m2 (a buffer built with
// publishToMavenLocal). Unset, buffer comes from the version catalog and Maven Central.
providers.gradleProperty("bufferVersion").orNull?.let { localBufferVersion ->
    allprojects {
        repositories {
            mavenLocal {
                content { includeVersionByRegex("com\\.ditchoom", "buffer.*", Regex.escape(localBufferVersion)) }
            }
        }
        configurations.configureEach {
            resolutionStrategy.eachDependency {
                if (requested.group == "com.ditchoom" && requested.name.startsWith("buffer")) useVersion(localBufferVersion)
            }
        }
    }
}

// The host OS: a Linux host builds the harness's quic-echo image from its own natives (see composeArgs).
// The JVM's answer, so linux-arm64 counts: Kotlin/Native's `HostManager.hostIsLinux` is linux-x64 only.
val isLinux = System.getProperty("os.name") == "Linux"

@Suppress("UNCHECKED_CAST")
val getNextVersion = project.extra["getNextVersion"] as (Boolean) -> Any

// A CI build is handed its version (ORG_GRADLE_PROJECT_version / -Pversion) by its workflow's
// `version` job: compute-version.yaml on the release path, compute-ci-version.yaml everywhere else.
// Maven Central is read only by a local build and by `nextVersion`, the task that computes the
// release version; anywhere else in CI a live fetch would make the build depend on Central's
// availability and on the moment it ran, so a missing version fails here instead.
val isCI = System.getenv("CI") == "true"
val isComputingNextVersion = gradle.startParameter.taskNames.any { it.substringAfterLast(':') == "nextVersion" }
val isVersionSupplied = project.version.toString().let { it.isNotBlank() && it != Project.DEFAULT_VERSION }
if (!isVersionSupplied) {
    check(!isCI || isComputingNextVersion) {
        "No version supplied to a CI build. Set ORG_GRADLE_PROJECT_version for this job from the " +
            "workflow's `version` job (compute-ci-version.yaml, or compute-version.yaml on the release path)."
    }
    project.version = getNextVersion(!isRunningOnGithub).toString()
}

// Only print version info when not in quiet mode (avoids polluting CI output)
if (gradle.startParameter.logLevel != LogLevel.QUIET) {
    println("Version: ${project.version}\nisRunningOnGithub: $isRunningOnGithub\nisMainBranchGithub: $isMainBranchGithub")
}

repositories {
    // Scoped mavenLocal: resolves the canonical :boringssl-canonical OWNER klib (external-mode linux
    // BoringSSL supply) from ~/.m2. Filtered to com.ditchoom.boringssl.* so an unrelated ~/.m2 artifact
    // can never shadow a real Central dependency (mirrors settings.gradle.kts). No-op for the stable
    // 0.0.6 default resolve, which comes from Maven Central below.
    mavenLocal {
        content { includeGroupByRegex("com\\.ditchoom\\.boringssl.*") }
    }
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.android")
            includeGroupAndSubgroups("com.google")
        }
    }
    mavenCentral()
}

// BoringSSL now comes from the canonical boringssl-kmp bundle via the provision plugin
// (see the boringssl { } block above). The old google/boringssl clone+cmake tasks are gone:
// the :boringssl-canonical owner klib is the SINGLE archive owner; every socket cinterop that
// touches BoringSSL is now EXTERNAL (headers-only) against commit 44b3df6f.

// liburing version for Linux builds - defined in gradle/libs.versions.toml
val liburingVersion = libs.versions.liburing.get()
val liburingSha256 = libs.versions.liburingSha256.get()
val liburingBuildDir = layout.buildDirectory.dir("liburing")

// Helper function to download and verify liburing source
fun downloadLiburingSource(
    buildDir: File,
    version: String,
    sha256: String,
): File {
    val tarball = File(buildDir, "liburing-$version.tar.gz")
    val sourceDir = File(buildDir, "liburing-liburing-$version")

    if (sourceDir.exists()) return sourceDir

    buildDir.mkdirs()

    // Download if not present
    if (!tarball.exists()) {
        println("Downloading liburing $version...")
        val url = URI("https://github.com/axboe/liburing/archive/refs/tags/liburing-$version.tar.gz").toURL()
        url.openStream().use { input ->
            tarball.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    // Verify SHA256
    val digest = MessageDigest.getInstance("SHA-256")
    tarball.inputStream().use { input ->
        val buffer = ByteArray(8192)
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            digest.update(buffer, 0, read)
        }
    }
    val actualSha256 = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    if (actualSha256 != sha256) {
        tarball.delete()
        throw GradleException("liburing SHA256 mismatch: expected $sha256, got $actualSha256")
    }

    // Extract
    println("Extracting liburing source...")
    ProcessBuilder("tar", "xzf", tarball.name)
        .directory(buildDir)
        .inheritIO()
        .start()
        .waitFor()

    return sourceDir
}

// Task to build liburing static library for a specific architecture
fun createBuildLiburingTask(arch: String): TaskProvider<Task> {
    val taskName = "buildLiburing${arch.replaceFirstChar { it.uppercase() }}"
    val outputDir = projectDir.resolve("libs/liburing/linux-$arch")
    val markerFile = outputDir.resolve("lib/.built-$liburingVersion")

    return tasks.register(taskName) {
        group = "build"
        description = "Build liburing static library for Linux $arch"

        inputs.property("liburingVersion", liburingVersion)
        inputs.property("liburingSha256", liburingSha256)
        outputs.file(markerFile)

        onlyIf {
            !markerFile.exists()
        }

        doLast {
            val buildDir = liburingBuildDir.get().asFile
            val sourceDir = downloadLiburingSource(buildDir, liburingVersion, liburingSha256)

            // Determine compiler for cross-compilation
            val (cc, cxx) =
                if (arch == "arm64" && System.getProperty("os.arch") != "aarch64") {
                    val compiler = "aarch64-linux-gnu-gcc"
                    val result = ProcessBuilder("which", compiler).start().waitFor()
                    if (result != 0) {
                        throw GradleException(
                            """
                            Cross-compiler not found for ARM64. Install with:
                              sudo apt install gcc-aarch64-linux-gnu
                            """.trimIndent(),
                        )
                    }
                    "aarch64-linux-gnu-gcc" to "aarch64-linux-gnu-g++"
                } else {
                    "gcc" to "g++"
                }

            // Clean any previous build artifacts to avoid mixing architectures
            logger.lifecycle("Cleaning previous liburing build...")
            ProcessBuilder("make", "clean")
                .directory(sourceDir)
                .inheritIO()
                .start()
                .waitFor()

            // Configure liburing
            logger.lifecycle("Configuring liburing $liburingVersion for $arch...")
            val configureArgs =
                mutableListOf(
                    "./configure",
                    "--cc=$cc",
                    "--cxx=$cxx",
                    "--prefix=${outputDir.absolutePath}",
                )

            val configureResult =
                ProcessBuilder(configureArgs)
                    .directory(sourceDir)
                    .inheritIO()
                    .start()
                    .waitFor()

            if (configureResult != 0) {
                throw GradleException("liburing configure failed")
            }

            // Build only the static library (not shared library or tests)
            logger.lifecycle("Building liburing...")
            val cpuCount = Runtime.getRuntime().availableProcessors()
            val makeResult =
                ProcessBuilder("make", "-j$cpuCount", "-C", "src", "liburing.a")
                    .directory(sourceDir)
                    .inheritIO()
                    .start()
                    .waitFor()

            if (makeResult != 0) {
                throw GradleException("liburing build failed")
            }

            // Copy library and headers
            outputDir.resolve("lib").mkdirs()
            outputDir.resolve("include").mkdirs()

            // Copy static library
            sourceDir.resolve("src/liburing.a").copyTo(
                outputDir.resolve("lib/liburing.a"),
                overwrite = true,
            )

            // Copy headers
            sourceDir.resolve("src/include/liburing.h").copyTo(
                outputDir.resolve("include/liburing.h"),
                overwrite = true,
            )
            val liburingIncludeDir = sourceDir.resolve("src/include/liburing")
            if (liburingIncludeDir.exists()) {
                liburingIncludeDir.copyRecursively(
                    outputDir.resolve("include/liburing"),
                    overwrite = true,
                )
            }

            // Write marker file
            markerFile.writeText("liburing $liburingVersion built on ${System.currentTimeMillis()}")

            logger.lifecycle("liburing $liburingVersion built successfully for $arch")
        }
    }
}

val buildLiburingX64 = createBuildLiburingTask("x64")
val buildLiburingArm64 = createBuildLiburingTask("arm64")

// The Apple name resolution (DNS-SD, no thread waits for an answer), the one Network.framework piece QUIC and TCP share.
fun KotlinNativeTarget.configureNWResolveCinterop() {
    compilations["main"].cinterops {
        create("NWResolve") {
            defFile("src/nativeInterop/cinterop/NWResolve.def")
            includeDirs("src/nativeInterop/cinterop")
        }
    }
}

kotlin {
    // Ensure consistent JDK version across all developer machines and CI
    jvmToolchain(25)

    // Every Outcome a transport answers is one a caller must read (TransportConfig's verbs, ConnectRace).
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
        // The seams this module exposes to its own transport modules are used by its own byte-verb engine.
        optIn.add("com.ditchoom.transport.InternalSocketApi")
        optIn.add("com.ditchoom.io.InternalIoApi")
        optIn.add("com.ditchoom.sansio.EngineApi")
    }

    androidTarget {
        publishLibraryVariants("release")
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // The network monitors (JDK 21 FFM, Linux netlink, Apple NWPathMonitor) live in com.ditchoom:network-monitor.
        // :socket keeps none and does not depend on it; transport's `TransportConfig.withNetworkMonitor()` is how a session hears it.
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

    // Apple targets: no network code here, only the pieces every Apple target shares (name resolution, errors).
    if (appleTargets) {
        macosArm64 { configureNWResolveCinterop() }
        iosArm64 { configureNWResolveCinterop() }
        iosSimulatorArm64 { configureNWResolveCinterop() }
        tvosArm64 { configureNWResolveCinterop() }
        tvosSimulatorArm64 { configureNWResolveCinterop() }
        // watchOS (64-bit device and simulators only; arm64_32 and arm32 are not built)
        watchosDeviceArm64 { configureNWResolveCinterop() }
        watchosSimulatorArm64 { configureNWResolveCinterop() }
    }

    // NOTE: Kotlin/Native doesn't have a prebuilt compiler for linux-aarch64,
    // so ARM64 must be cross-compiled from x64. Both targets are always registered
    // on Linux x64 for proper source set resolution.
    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            // The byte contract (ReadBuffer, the codecs the byte verbs take) and the coroutines every suspend verb names.
            api(libs.buffer)
            api(libs.buffer.codec)
            api(libs.buffer.text)
            api(libs.kotlinx.coroutines.core)
            // The byte layer the transports implement and the byte verbs are written on (ByteIn/ByteOut, Deadline, ByteLink).
            api(project(":io"))
            // What a trust setting and a log name their files with.
            api(project(":file-path"))
            // The sans-io contract the transports implement: the receive-chunk pool lends its chunks as `Kept`.
            api(project(":sans-io"))
            // The interceptors a config wraps its dials and opens in (`withInterceptor`) and the retry policy they take.
            api(project(":sans-io-call"))
            // Every read and send answers an Outcome, and every loop an End: both are part of the public surface.
            api(project(":outcome"))
            // The one IP address, host, port and endpoint types every dial, bind and resolver names.
            api(project(":address"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            // Test -> testkit -> main chain, not a cycle (main has no back-edge to test).
            implementation(project(":testkit"))
            // The sans-io test kit: the pump is driven by sessions over a link.
            implementation(project(":sans-io-testkit"))
            // The sample packet link on a queue in memory: what `openDatagrams` is tried over.
            implementation(project(":io-testkit"))
        }
        jsMain.dependencies {
            implementation(libs.kotlin.js)
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        // JVM and Android share one source set; the default hierarchy template has no such intermediate.
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        // Tests for the resolvers that block a thread (JVM, Linux, Apple), shared by those test source sets.
        val blockingResolverTestDir = file("src/blockingResolverTest/kotlin")
        val commonJvmTest by creating {
            dependsOn(commonTest.get())
            kotlin.srcDir(blockingResolverTestDir)
        }
        jvmTest.get().dependsOn(commonJvmTest)
        jvmTest.dependencies {
            implementation(libs.lincheck)
        }
        androidUnitTest.dependsOn(commonJvmTest)

        // Add shared Apple implementation to all Apple target source sets.
        // Cannot use appleMain directly because compileAppleMainKotlinMetadata
        // can't resolve Apple-specific types from dependencies.
        // POSIX code every native target shares (getaddrinfo), added per leaf for the same reason.
        val posixNativeImplDir = file("src/posixNativeImpl/kotlin")
        if (appleTargets) {
            val appleNativeImplDir = file("src/appleNativeImpl/kotlin")
            listOf(
                "macosArm64Main",
                "iosArm64Main",
                "iosSimulatorArm64Main",
                "tvosArm64Main",
                "tvosSimulatorArm64Main",
                "watchosDeviceArm64Main",
                "watchosSimulatorArm64Main",
            ).forEach { sourceSetName ->
                findByName(sourceSetName)?.kotlin?.srcDir(appleNativeImplDir)
                findByName(sourceSetName)?.kotlin?.srcDir(posixNativeImplDir)
            }
            findByName("appleTest")?.kotlin?.srcDir(blockingResolverTestDir)
        }

        // Linux standard KMP hierarchy: src/linuxMain is shared by linuxX64 and linuxArm64.
        // The canonical BoringSSL owner klib is added as `api` here so it (a) contributes the SINGLE
        // embedded libcrypto.a/libssl.a to every linux K/N final link, and (b) propagates transitively
        // to downstream modules that depend on project(":") (:tcp, :quic-quiche).
        if (linuxTargets) {
            val linuxMain by getting {
                kotlin.srcDir(posixNativeImplDir)
                dependencies {
                    api("com.ditchoom.boringssl:boringssl-canonical:$boringsslOwnerVersion")
                }
            }
            named("linuxTest") {
                kotlin.srcDir(blockingResolverTestDir)
            }
        }
    }
}

android {
    compileSdk = 37
    // AGP 9 + legacy-DSL opt-out: the `sourceSets[...]` Kotlin accessor casts to the
    // removed old API. Reach the source set via the new DSL interface instead.
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        // Same floor as :network-monitor and :sans-io, which :socket's dependents also bring.
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Shipped in the AAR as proguard.txt. Every module of this library depends on :socket, so this
        // is where a rule for the shared com.ditchoom:buffer dependency lives; see the file.
        consumerProguardFiles("consumer-rules.pro")
    }
    namespace = "com.ditchoom.transport"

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

val javadocJar: TaskProvider<Jar> by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
}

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

val signingInMemoryKey = project.findProperty("signingInMemoryKey")
val signingInMemoryKeyPassword = project.findProperty("signingInMemoryKeyPassword")
val shouldSignAndPublish = isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String

if (shouldSignAndPublish) {
    signing {
        useInMemoryPgpKeys(
            signingInMemoryKey as String,
            signingInMemoryKeyPassword as String,
        )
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

// ─── Automatic-Module-Name on every published module's jvm jar ─────────────────────────────────
//
// A consumer that puts these jars on the JPMS module path needs a stable module name per jar. The name is the module's ARTIFACT id
// (not its Gradle project name: the host projects of the three natives modules are all called `linux-x64`, `macos-arm64` ... and
// would otherwise share one name), `com.ditchoom.` + the artifact id with '-' as '.', except where the jar's packages say better:
// a module name should be the root package of the jar, so `sans-io` is `com.ditchoom.sansio` and `http1` is `com.ditchoom.http.h1`.
// The attribute is additive, so the multi-release jars keep `Multi-Release: true` and anything else already on the manifest.
// `checkJarModules` (below) fails when a jar has no name, two jars share one, or a package is in two jars.
val automaticModuleNameOverrides =
    mapOf(
        "sans-io" to "com.ditchoom.sansio",
        "sans-io-call" to "com.ditchoom.sansio.call",
        "sans-io-testkit" to "com.ditchoom.sansio.testkit",
        "http-core" to "com.ditchoom.http",
        "http" to "com.ditchoom.http.client",
        "http1" to "com.ditchoom.http.h1",
        "http2" to "com.ditchoom.http.h2",
        "http3" to "com.ditchoom.http.h3",
        "http1-testkit" to "com.ditchoom.http.h1.testkit",
        "http2-testkit" to "com.ditchoom.http.h2.testkit",
        "network-monitor" to "com.ditchoom.network",
    )
allprojects {
    // A project with no gradle.properties of its own would read the root's artifactName, so it only counts where it is its own.
    val ownsArtifact = this == rootProject || file("gradle.properties").exists()
    val artifact = (if (ownsArtifact) findProperty("artifactName")?.toString() else null) ?: name
    val automaticModuleName = automaticModuleNameOverrides[artifact] ?: ("com.ditchoom." + artifact.replace("-", "."))
    plugins.withId("maven-publish") {
        tasks.withType(Jar::class).configureEach {
            if (name != "jvmJar" && name != "jar") return@configureEach
            manifest {
                attributes("Automatic-Module-Name" to automaticModuleName)
            }
        }
    }
}

// Every module's wasmJs tests run under the linear-memory guard (test-shared/wasm-memory-guard): wasm's linear memory is
// not garbage collected, so a test class that keeps its buffers fails. Test sources only, so nothing of it is published.
// :outcome, :address, :file-path and :network-monitor have no buffer on their classpath, which the guard reads the allocator of.
allprojects {
    if (name == "outcome" || name == "address" || name == "file-path" || name == "network-monitor") return@allprojects
    // A module with no tests of its own would be left with the guard as its only test source, and a Gradle test task
    // with sources and no tests fails.
    if (!file("src/commonTest").exists() && !file("src/wasmJsTest").exists()) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "wasmJsTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/wasm-memory-guard/kotlin"))
            }
        }
    }
}

// The browser test runs of every module (jsBrowserTest, wasmJsBrowserTest), one mechanism for all modules.
//  * Mocha's own 2 s default applies in the browser (the Node tasks run under 30 s, `nodejs { testTask { useMocha { timeout = "30s" } } }`),
//    so the Karma config directory of the repository root (karma.config.d) is the one every module's Karma run reads. Kotlin reads it per
//    project, so without this a module that has no copy of its own runs under the 2 s default (run 51425569612: the replay and conformance
//    tests of :http1, :http2 and :sans-io-testkit timed out on it, not on a byte).
//  * A test that needs Node (its file system, its processes, a resource read from disk) lives under src/jsNodeOnlyTest/kotlin of its module:
//    that folder is a source directory of jsTest, so jsNodeTest runs it, and the jsBrowserTest task excludes every class declared in it.
//    A module with no such folder runs all its JS tests in the browser. (The Wasm targets run Node-only tests in wasmJsNodeTest alone.)
val karmaConfigDir = layout.projectDirectory.dir("karma.config.d").asFile
allprojects {
    val nodeOnlyDir = layout.projectDirectory.dir("src/jsNodeOnlyTest/kotlin").asFile
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        if (nodeOnlyDir.isDirectory) {
            extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
                sourceSets.matching { it.name == "jsTest" }.configureEach { kotlin.srcDir(nodeOnlyDir) }
            }
        }
        afterEvaluate {
            val nodeOnlyClasses =
                if (!nodeOnlyDir.isDirectory) {
                    emptyList()
                } else {
                    nodeOnlyDir
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .flatMap { source ->
                            val text = source.readText()
                            val pkg = Regex("^package\\s+([\\w.]+)", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
                            Regex("^(?:(?:internal|private|open|abstract)\\s+)*(?:class|object)\\s+(\\w+)", RegexOption.MULTILINE)
                                .findAll(text)
                                .map { (if (pkg == null) "" else "$pkg.") + it.groupValues[1] }
                        }.toList()
                }
            tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>().configureEach {
                if (!name.endsWith("BrowserTest")) return@configureEach
                // At run time: the plugin sets the Karma framework after this configuration has run (it is null here).
                doFirst("karmaConfigDirectory") {
                    val karma = testFramework
                    check(karma is org.jetbrains.kotlin.gradle.targets.js.testing.karma.KotlinKarma) {
                        "$path is not run by Karma: ${karma?.javaClass}"
                    }
                    karma.useConfigDirectory(karmaConfigDir)
                }
                if (name == "jsBrowserTest") nodeOnlyClasses.forEach { filter.excludeTestsMatching(it) }
            }
        }
    }
}

// The buffers a test fixture takes, remembered so the test gives them back (see FixtureBuffers); compiled into the tests of
// the modules whose wasmJs fixtures allocate.
allprojects {
    if (name !in setOf("socket", "io", "file", "http3", "tcp")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/fixture-buffers/kotlin"))
            }
            // Tells the linear-memory guard how many of them are out, so the class that keeps one is the class that fails.
            sourceSets.matching { it.name == "wasmJsTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/fixture-buffers-wasm/kotlin"))
            }
        }
    }
}

// A path a test writes itself, as the FilePath the library takes (test-shared/file-paths).
val testsWithPaths =
    setOf("trace", "quic", "quic-quiche", "http3", "file", "testkit", "testsuite", "http-testkit", "webtransport-testkit")
allprojects {
    if (name !in testsWithPaths) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/file-paths/kotlin"))
            }
        }
    }
}

// How many reads a caller makes with no turn for the others of its thread (test-shared/turns): one measure for the socket and for the content
// of every HTTP version.
allprojects {
    if (name !in setOf("tcp", "http", "http3")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/turns/kotlin"))
            }
        }
    }
}

// The completeness check of replay recording (test-shared/replay-check): a fresh machine fed a recording's inputs in memory
// answers the same, byte for byte. Test sources only; compiled into the tests of the modules whose machines it runs over.
allprojects {
    if (name !in setOf("sans-io", "sans-io-testkit", "http1", "http2")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/replay-check/kotlin"))
            }
        }
    }
}

// The one way a JVM test measures a thread's allocation (test-shared/allocation-gate): the smallest of several windows, so a one-time
// JIT compile-request charge never fails an exact-zero gate. Test sources only; every module with a jvmTest source set compiles it.
allprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "jvmTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/allocation-gate/kotlin"))
            }
        }
    }
}

// The write half the tests' scripted streams have (test-shared/byte-sink): whole owned buffers and partial writes, which no connection of the
// library offers. Test sources only; compiled into the tests of the modules that script a stream that way.
allprojects {
    if (name !in setOf("io", "tcp", "http3", "quic-quiche")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/byte-sink/kotlin"))
            }
        }
    }
}

// What an Apple process keeps alive, blocks of malloc included (test-shared/apple-live-memory): the collector's count sees no Objective-C object.
allprojects {
    if (name !in setOf("io-loop", "udp", "tcp", "network-monitor", "file", "quic-quiche")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "appleTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/apple-live-memory/kotlin"))
            }
        }
    }
}

// `Dispatchers.Default` with every thread held (test-shared/held-default): what the library does there does not come back.
allprojects {
    if (name !in setOf("udp", "tcp", "http", "http3", "quic-quiche")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "jvmTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/held-default/kotlin"))
            }
        }
    }
}

// Ports no system hands out (test-shared/ports): a test that needs a port number twice takes one from there, never one the system chose and a
// test gave up. Checked by CoreDefaultsCheck rule port.
allprojects {
    if (name !in setOf("udp", "tcp", "quic-quiche")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/ports/kotlin"))
            }
        }
    }
}

// The one way a test starts a JVM of its own (test-shared/child-jvm): it gets the options its test names and nothing of the worker's
// recordings or agents.
allprojects {
    if (name !in setOf("udp", "tcp", "network-monitor", "quic-quiche")) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "jvmTest" }.configureEach {
                kotlin.srcDir(rootProject.layout.projectDirectory.dir("test-shared/child-jvm/kotlin"))
            }
        }
    }
}

// Failure evidence (testkit's FailureEvidenceListener, FailureBundles): every JVM test of these modules runs on the JUnit Platform, whose
// listener writes a bundle under `<module>/build/core-flight` for each failed test: the failure and its stack, every thread's stack, the
// coroutines alive, and the facts of the test's failure ring (the layers of every config it opened through `leaked()`), named in
// `manifest.jsonl`. quic-quiche lists a listener of its own (it adds the QUIC layer and the leak kit's naming). A task that measures the
// production path (the allocation and timing gates, Lincheck) keeps no ring (`core.flight.ring=off`, below), and still writes the failure
// and thread files. CI fails a lane whose failed test has no bundle (.github/scripts/evidence-gap.sh).
// Every module with JVM tests is covered: no list to keep. A module that lists a listener of its own (testkit's tests, quic-quiche's)
// keeps its file; every other gets the listener added in the processed copy of its test resources (`jvmTestProcessResources`), and each
// JUnit Platform test task checks, before it runs, that a listener of this family is on its classpath (`evidenceListenerGuard`): a
// module whose JVM tests would run without one fails the build instead of leaving a red test with no bundle.
val evidenceListenerFile = "META-INF/services/org.junit.platform.launcher.TestExecutionListener"
val evidenceListeners =
    listOf(
        "com.ditchoom.testkit.flight.FailureEvidenceListener",
        "com.ditchoom.testkit.flight.PlainFailureEvidenceListener",
        "com.ditchoom.quic.quiche.core.testing.FlightEvidenceListener",
    )

/** A module has JVM tests when a source directory named `*Test` (jvmTest, commonTest, commonJvmTest, coreTest...) holds Kotlin. */
fun Project.hasJvmTestSources(): Boolean =
    file("src")
        .listFiles { f -> f.isDirectory && f.name.endsWith("Test") && f.name !in setOf("androidTest", "androidInstrumentedTest") }
        .orEmpty()
        .any { dir -> dir.walkTopDown().any { it.isFile && it.extension == "kt" } }
allprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "jvmTest" }.configureEach {
                dependencies {
                    // testkit's own tests list the listener from the module they test.
                    if (project.name != "testkit") implementation(project(":testkit"))
                    implementation("org.junit.platform:junit-platform-launcher:1.11.4")
                    // JUnit 4 tests run on the Platform through the vintage engine; kotlin.test keeps its JUnit 4 flavour for them.
                    runtimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")
                    implementation(kotlin("test-junit"))
                }
                // Every JVM configuration: a benchmark source set beside the tests resolves the same kotlin-test.
                project.configurations.matching { it.name.startsWith("jvm") }.configureEach {
                    resolutionStrategy.capabilitiesResolution.withCapability("org.jetbrains.kotlin:kotlin-test-framework-impl") {
                        candidates
                            .firstOrNull {
                                (it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)?.module == "kotlin-test-junit"
                            }?.let { select(it) }
                    }
                }
            }
        }
    }
    // A Test task empties its result directories when it runs, so a second run of the same task in one job (a filter of its own: the
    // h2spec tool, the translated-locale rows) used to erase the first run's XML and reports before the job's artifact was taken
    // (run 51046758225: the whole :http2:jvmTest results gone, two H2SpecRealTest rows left). `-PtestResultsLabel=<label>` sends that
    // run's results to test-results/<task>@<label> and reports/tests/<task>@<label>, beside the first run's. Where the results go and nothing
    // else: the tests, their inputs and their classpath are the same.
    providers.gradleProperty("testResultsLabel").orNull?.let { label ->
        tasks.withType<Test>().configureEach {
            reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/$name@$label"))
            reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/$name@$label"))
            binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/$name@$label/binary"))
        }
    }
    tasks.withType<Test>().configureEach {
        // mainThreadSafetyTest too: on the JUnit 4 runner the module's listener never runs, and a red test there left its bundle
        // under core-flight/unnamed, which the evidence gap check does not find.
        if (name.startsWith("jvm") || name == "lincheckTest" || name == "retainedMemoryTest" || name == "mainThreadSafetyTest") {
            useJUnitPlatform()
        }
    }
    // A JUnit listener that throws: JUnit writes that to the log and goes on, so what the listener was to set up or to check is missing
    // from a green run. Here such a run is red.
    tasks.withType<Test>().configureEach {
        val threw = ConcurrentLinkedQueue<String>()
        doFirst { threw.clear() }
        addTestOutputListener(
            object : TestOutputListener {
                override fun onOutput(
                    testDescriptor: TestDescriptor,
                    outputEvent: TestOutputEvent,
                ) {
                    val text = outputEvent.message
                    if ("TestExecutionListener [" in text && "threw exception for method" in text) threw.add(text.trim())
                }
            },
        )
        doLast {
            check(threw.isEmpty()) {
                "${threw.size} time(s) a test listener threw, so what it sets up or checks was missing from this run " +
                    "(the stack is in the output above):\n" + threw.distinct().joinToString("\n")
            }
        }
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        if (!hasJvmTestSources()) return@withPlugin
        // A module with a file of its own keeps it. Every other gets one generated into a resources directory of its test source set.
        if (!file("src/jvmTest/resources/$evidenceListenerFile").exists()) {
            val generated = layout.buildDirectory.dir("generated/evidence-listener")
            val write =
                tasks.register("generateEvidenceListener") {
                    val list = generated.map { it.file(evidenceListenerFile).asFile }
                    outputs.dir(generated)
                    doLast {
                        list.get().parentFile.mkdirs()
                        list.get().writeText(evidenceListeners[0] + "\n")
                    }
                }
            extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
                sourceSets.matching { it.name == "jvmTest" }.configureEach { resources.srcDir(write) }
            }
        }
        // evidenceListenerGuard: a JUnit Platform task of this module whose classpath lists no failure-evidence listener fails before it runs.
        tasks.withType<Test>().configureEach {
            if (name.startsWith("jvm") || name == "lincheckTest" || name == "retainedMemoryTest" || name == "mainThreadSafetyTest") {
                val module = project.path
                val taskName = name
                doFirst {
                    fun listed(text: String) = text.lineSequence().map { it.trim() }.any { it in evidenceListeners }
                    val found =
                        classpath.files.any { entry ->
                            if (entry.isDirectory) {
                                File(entry, evidenceListenerFile).let { it.isFile && listed(it.readText()) }
                            } else {
                                entry.isFile &&
                                    entry.extension == "jar" &&
                                    ZipFile(entry).use { zip ->
                                        zip
                                            .getEntry(
                                                evidenceListenerFile,
                                            )?.let { listed(zip.getInputStream(it).bufferedReader().readText()) }
                                            ?: false
                                    }
                            }
                        }
                    if (!found) {
                        throw GradleException(
                            "$module:$taskName runs JVM tests without a failure-evidence listener on its classpath: " +
                                "a red test would leave no bundle. List one in src/jvmTest/resources/$evidenceListenerFile (one of: ${evidenceListeners.joinToString()}).",
                        )
                    }
                }
            }
        }
    }
}

// Failure evidence off the JVM (Kotlin/JS, wasm, Kotlin/Native run by Gradle): the JUnit listener above is JVM-only, so these tasks get a Gradle-side
// listener. A failed test leaves `<module>/build/core-flight/<TestClass>/<method>.<task>.failure.txt` (the failure and its stack) and a line in
// that directory's `manifest.jsonl`, the same shape the JVM listener writes, so evidence-gap and ci-red find it the same way. The test
// process is given `CORE_FLIGHT_DIR` (and `CORE_FLIGHT_ROOT`, `CORE_FLIGHT_LANE`) so testkit's own bundle (`recordedTest`, a FakeNetwork's replay file)
// lands in the same directory. A browser cannot write files: testkit prints each file of a bundle as a marker line
// (`::core-flight-file::<path>::<base64>::end::`); this listener decodes the marker lines a failed test printed into the directory, and the lines
// stay in the log for scripts/ci-red. Files a Kotlin/JS or wasm test wrote under `unnamed/` (those platforms cannot name the running test) are
// moved to the failed test's directory.
class OffJvmFailureBundles(
    private val flight: File,
    private val rootDir: File,
    private val task: String,
    private val lane: String,
) : TestListener,
    TestOutputListener {
    // The marker lines each test printed, by test: a result may reach this listener after later tests ran.
    private val markers = HashMap<String, MutableList<String>>()

    private fun keyOf(test: TestDescriptor) = "${test.className}.${test.name}"

    override fun beforeSuite(suite: TestDescriptor) = Unit

    override fun afterSuite(
        suite: TestDescriptor,
        result: TestResult,
    ) = Unit

    override fun beforeTest(testDescriptor: TestDescriptor) = Unit

    override fun onOutput(
        testDescriptor: TestDescriptor,
        outputEvent: TestOutputEvent,
    ) {
        if (outputEvent.message.contains("::core-flight-file::")) {
            synchronized(markers) {
                markers.getOrPut(keyOf(testDescriptor)) { ArrayList() } +=
                    outputEvent.message.lines().filter { it.contains("::core-flight-file::") }
            }
        }
    }

    override fun afterTest(
        testDescriptor: TestDescriptor,
        result: TestResult,
    ) {
        if (result.resultType != TestResult.ResultType.FAILURE) return
        val cls = (testDescriptor.className ?: "unnamed").substringAfterLast('.')
        val method = testDescriptor.name.replace(Regex("\\[.*$"), "").replace(Regex("\\(.*$"), "")
        val directory = File(flight, cls).also { it.mkdirs() }
        val written = ArrayList<File>()
        val failure = File(directory, "$method.$task.failure.txt")
        failure.writeText(
            buildString {
                append("test: ")
                    .append(testDescriptor.className)
                    .append('.')
                    .append(testDescriptor.name)
                    .append('\n')
                append("task: ").append(task).append('\n')
                append("lane: ").append(lane).append('\n')
                append("This test ran off the JVM, so it has the failure and what testkit wrote (below), no thread dump.\n\n")
                result.exceptions.forEach {
                    append(
                        it
                            .stackTraceToString()
                            .lines()
                            .take(120)
                            .joinToString("\n"),
                    ).append("\n\n")
                }
            },
        )
        written += failure
        // What testkit's bundle wrote under `unnamed/` for this test (its failure text starts with this failure's message), filed under the test.
        val message =
            result.exceptions
                .firstOrNull()
                ?.message
                ?.lineSequence()
                ?.firstOrNull()
                .orEmpty()
        val unnamed = File(flight, "unnamed")
        val claimed =
            if (message.isEmpty()) {
                emptySet()
            } else {
                unnamed
                    .listFiles { f -> Regex("test-\\d+\\.failure\\.txt").matches(f.name) }
                    ?.filter { file ->
                        val line = file.readLines().firstOrNull().orEmpty()
                        line.isNotEmpty() && (line.contains(message) || message.contains(line.substringAfter(": ", line)))
                    }?.map { it.name.substringBefore('.') }
                    ?.toSet()
                    .orEmpty()
            }
        unnamed.listFiles()?.filter { it.name.substringBefore('.') in claimed }?.forEach { file ->
            val moved = File(directory, "$method." + file.name.substringAfter('.'))
            if (file.renameTo(moved)) written += moved
        }
        // Marker lines a browser test printed: the files, decoded.
        val lines = synchronized(markers) { markers.remove(keyOf(testDescriptor)).orEmpty().toList() }
        for (line in lines) {
            val body = line.substringAfter("::core-flight-file::").substringBefore("::end::")
            val path = body.substringBefore("::")
            val data = body.substringAfter("::", "")
            if (path.isEmpty() || data.isEmpty()) continue
            val name =
                path
                    .substringAfterLast(
                        '/',
                    ).let { if (path.contains("/unnamed/")) it.replace(Regex("^test-\\d+\\."), "$method.") else it }
            if (name == "manifest.jsonl") continue
            val file = File(directory, name)
            runCatching { file.writeBytes(Base64.getDecoder().decode(data)) }.onSuccess { written += file }
        }
        val files = written.joinToString(",") { "\"" + it.relativeTo(rootDir).path.replace("\\", "/") + "\"" }
        File(flight, "manifest.jsonl").appendText(
            "{\"test\":\"$cls.$method\",\"lane\":\"$lane\",\"files\":[$files]}\n",
        )
    }
}

allprojects {
    tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
        if (this is Test) return@configureEach
        val flight =
            project.layout.buildDirectory
                .dir("core-flight")
                .get()
                .asFile
        val lane = (System.getenv("GITHUB_JOB") ?: "local") + "::" + path
        val listener = OffJvmFailureBundles(flight, rootDir, name, lane)
        addTestListener(listener)
        addTestOutputListener(listener)
        val variables =
            mapOf(
                "CORE_FLIGHT_DIR" to flight.absolutePath,
                "CORE_FLIGHT_ROOT" to rootDir.absolutePath,
                "CORE_FLIGHT_LANE" to lane,
            )
        when (this) {
            is org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest -> {
                variables.forEach { (k, v) -> environment(k, v) }
                // On SIGUSR2 Node writes its diagnostic report (JavaScript stack, open handles) and goes on: what the no-progress watchdog
                // (gradle/failure-evidence.gradle.kts) asks a hung test process for. No SIGUSR2 on Windows.
                if (!System.getProperty("os.name").lowercase().contains("windows")) {
                    val hang = File(flight, "hang")
                    val inherited = System.getenv("NODE_OPTIONS")?.let { "$it " }.orEmpty()
                    // Without the environment and the host's network facts: the report is uploaded as evidence, and a CI step's environment holds tokens.
                    val report =
                        listOf(
                            "--report-on-signal",
                            "--report-signal=SIGUSR2",
                            "--report-exclude-env",
                            "--report-exclude-network",
                            "\"--report-directory=${hang.absolutePath}\"",
                        )
                    environment("NODE_OPTIONS", inherited + report.joinToString(" "))
                    doFirst { hang.mkdirs() }
                }
                // A Node process that a signal ended (the OOM guard, a kill) after a test had finished is no failure to the plugin: every
                // test it ran passed. Node runs its 'exit' listeners on every end but a signal's, so a preload script leaves a file when a process
                // starts and another when it ends, and a task with a process that began and did not end is red.
                val exitDir = File(flight, "node-exit/$name")
                val exitScript = rootProject.file("gradle/node-exit-marker.js").absolutePath.replace("\\", "/")
                environment("NODE_EXIT_DIR", exitDir.absolutePath)
                environment("NODE_OPTIONS", (environment["NODE_OPTIONS"]?.toString() ?: "") + " --require=\"$exitScript\"")
                doFirst("nodeExitMarker") { exitDir.deleteRecursively() }
                val taskPath = path
                doLast("nodeExitedByItself") {
                    val names = exitDir.list()?.toSet().orEmpty()
                    val killed = names.filter { it.startsWith("started-") && "done-" + it.removePrefix("started-") !in names }
                    check(killed.isEmpty()) {
                        "$taskPath: ${killed.size} Node test process(es) ended without running their exit handlers: a signal ended them (killed?), whatever the tests before reported"
                    }
                }
            }
            is org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest -> variables.forEach { (k, v) -> environment(k, v) }
            else -> Unit
        }
    }
}

// The leak kit (test-shared/leak-kit): every config a test opens connections with gets its own tracked buffer factory, and at the
// end of each test what a factory still holds is named by where it was taken. The JVM test tasks of `leakKitTasks` only; every other
// target and task (allocation, speed, soak, malloc-check) runs the common stub, whose `leaked()` is the identity.
//
// WHERE IT IS DECIDED: here, `leakKitOn`, and nowhere else (no flag in a workflow step).
//   - `-PleakKit` turns it on, `-PleakKit=false` turns it off, whatever the environment.
//   - Neither given: on when the environment says CI (`CI=true`, which GitHub sets), unless the build was asked for a measured or
//     instrumented run (`leakKitUnmeasured`: the soak/measure tests, glibc malloc-check, the pool-out tap, the fuzz runs), where
//     the kit's bookkeeping is allocation and a different memory path than the one being measured.
//   - Locally, neither given: off, and the tests compile `leaked()` as the identity.
// The kit's JUnit listener writes `build/jvm-logs/leakkit/<task>/report-<pid>.txt` (and `violations-<pid>.txt`) as it goes, one file
// per test process, bounded; the task's verdict (`leakKitVerdict` for jvmTest) merges them into `report.txt` and fails on LEAK, HELD
// or UNSEEN. What an earlier run of the task wrote is kept in `earlier/<n>`.
// `build/jvm-logs` is what every lane already uploads. `-PleakKitGuardSeconds=<n>` changes how long a held buffer is waited for.
val leakKitUnmeasured =
    listOf("runMeasureTests", "quicMallocCheck", "poolOutPlant", "poolOutSites", "poolTapJar", "quicFuzzSeconds")
        .any { providers.gradleProperty(it).isPresent }
val leakKitExplicit = providers.gradleProperty("leakKit").orNull
val leakKitOn =
    when {
        leakKitExplicit == "false" -> false
        leakKitExplicit != null -> true
        else -> providers.environmentVariable("CI").orNull == "true" && !leakKitUnmeasured
    }
// webtransport has no JVM target (js, wasm, android), so no jvmTest to run the kit in; io and sans-io do not depend on the transport module
// the kit's common stub needs, so it would not compile there on JS, wasm or native.
val leakKitModules = setOf("tcp", "udp", "quic-quiche", "http", "http3", "http1", "http2", "http-tunnel")

// The test tasks that run the kit. jvmSimTest, jvmDiagTest and handshakeSweepTest run :quic-quiche's own test classes under jvmTest's
// conditions on another native library, so a buffer they lose is judged like jvmTest's.
val leakKitTasks = listOf("jvmTest", "jvmSimTest", "jvmDiagTest", "handshakeSweepTest")
val leakKitEarlierRuns = 5
val leakKitBufferVersion = providers.gradleProperty("bufferVersion").orElse(libs.versions.buffer)
allprojects {
    if (this != rootProject && name !in leakKitModules) return@allprojects
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            val kit = rootProject.layout.projectDirectory.dir("test-shared/leak-kit")
            sourceSets.matching { it.name == "commonTest" }.configureEach {
                kotlin.srcDir(kit.dir("common/commonTest/kotlin"))
            }
            if (leakKitOn) {
                sourceSets.matching { it.name == "jvmTest" }.configureEach {
                    kotlin.srcDir(kit.dir("withKit/jvmTest/kotlin"))
                    // A module's tests of what only the kit can see (a caller's pooled payload handed to a write, and what the library does with it).
                    kotlin.srcDir(project.layout.projectDirectory.dir("src/jvmLeakKitTest/kotlin"))
                    dependencies {
                        implementation("com.ditchoom:buffer-testkit:${leakKitBufferVersion.get()}")
                        implementation("org.junit.platform:junit-platform-launcher:1.11.4")
                        // The listener runs only on the JUnit Platform; JUnit 4 tests (the default for a jvm test task) run on it through the vintage engine.
                        runtimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")
                        // Named so that kotlin.test keeps its JUnit 4 flavour on the Platform: the tests keep JUnit 4's annotations and rules.
                        implementation(kotlin("test-junit"))
                    }
                    project.configurations.matching { it.name.startsWith("jvmTest") }.configureEach {
                        resolutionStrategy.capabilitiesResolution.withCapability("org.jetbrains.kotlin:kotlin-test-framework-impl") {
                            candidates
                                .firstOrNull {
                                    (it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)?.module ==
                                        "kotlin-test-junit"
                                }?.let { select(it) }
                        }
                    }
                    // A module with a listener list of its own gets the kit's added in the processed copy (below): two files of
                    // one name in one resources directory would replace each other.
                    if (!file("src/jvmTest/resources/META-INF/services/org.junit.platform.launcher.TestExecutionListener").exists()) {
                        resources.srcDir(kit.dir("withKit/jvmTest/resources"))
                    }
                }
            }
        }
    }
    if (leakKitOn) {
        // The listener is added to the module's own listener list in the processed copy of its test resources, never in the
        // checked-in file: a module that already lists listeners has a file of this name, and a second one would replace it.
        tasks.matching { it.name == "jvmTestProcessResources" }.configureEach {
            doLast {
                val list =
                    File(
                        layout.buildDirectory.get().asFile,
                        "processedResources/jvm/test/META-INF/services/org.junit.platform.launcher.TestExecutionListener",
                    )
                list.parentFile.mkdirs()
                val have = if (list.exists()) list.readLines().filter { it.isNotBlank() } else emptyList()
                if ("com.ditchoom.leakkit.LeakKitListener" !in
                    have
                ) {
                    list.writeText((have + "com.ditchoom.leakkit.LeakKitListener").joinToString("\n") + "\n")
                }
            }
        }
        // The tasks that run the kit, each judged by a verdict of its own. The allocation gates (jvmAllocationTest, coreAllocationTest,
        // http3AllocationTest), the timing, release-measurement and Lincheck tasks are given no `leakkit.dir`, so the listener stays
        // idle and `leaked()` stays the identity there: an allocation gate counts the bytes a thread allocates, and the kit's
        // bookkeeping (a tracked factory per config, a stack captured per buffer) allocates on that thread.
        for (task in leakKitTasks) {
            // A run under a label (-PtestResultsLabel=<label>, the German locale step of CI) reports into a folder of its own.
            val dir =
                layout.buildDirectory.dir(
                    providers.gradleProperty("testResultsLabel").map { "jvm-logs/leakkit/$it/$task" }.orElse("jvm-logs/leakkit/$task"),
                )
            val tests = tasks.withType<Test>().matching { it.name == task }
            tests.configureEach {
                useJUnitPlatform()
                val out = dir.get().asFile
                systemProperty("leakkit.dir", out.absolutePath)
                providers.gradleProperty("leakKitGuardSeconds").orNull?.let { systemProperty("leakkit.guard.seconds", it) }
                doFirst {
                    out.mkdirs()
                    // A second run of the task in one checkout (a lane that calls Gradle twice) keeps what the first one found.
                    val old = out.listFiles { f -> f.name.startsWith("report") || f.name.startsWith("violations") }.orEmpty()
                    if (old.isNotEmpty()) {
                        val earlier = File(out, "earlier")
                        val kept =
                            earlier
                                .listFiles()
                                .orEmpty()
                                .mapNotNull { it.name.toIntOrNull() }
                                .sorted()
                        val into = File(earlier, "${(kept.lastOrNull() ?: 0) + 1}").apply { mkdirs() }
                        old.forEach { check(it.renameTo(File(into, it.name))) { "leak kit: $it could not be kept in $into" } }
                        kept.dropLast(leakKitEarlierRuns - 1).forEach { File(earlier, "$it").deleteRecursively() }
                    }
                }
            }
            // The verdict runs after the tests pass or fail (a finalizer), so a red test does not hide a leak and a leak does not hide
            // a red test. It merges what each test process wrote, then fails on LEAK, HELD and UNSEEN, naming the test, the connection,
            // the take site and the age of each. A process that wrote no TOTAL line died or was stopped before its end: said, not failed
            // on (the task that ran it has failed already).
            val verdict =
                tasks.register(if (task == "jvmTest") "leakKitVerdict" else "${task}LeakKitVerdict") {
                    val out = dir.get().asFile
                    val judged = "${project.path.removeSuffix(":")}:$task"
                    outputs.upToDateWhen { false }
                    doLast {
                        val reports = out.listFiles { f -> f.name.startsWith("report-") }?.sortedBy { it.name }.orEmpty()
                        if (reports.isEmpty()) return@doLast
                        val merged = File(out, "report.txt")
                        merged.writeText(reports.joinToString("\n") { "== ${it.name} ==\n" + it.readText() })
                        val unfinished = reports.filter { r -> r.readLines().none { it.startsWith("TOTAL") } }
                        unfinished.forEach {
                            logger.warn(
                                "leak kit: ${it.name} has no TOTAL line: its test process ended before the end of its tests",
                            )
                        }
                        val bad =
                            out
                                .listFiles { f -> f.name.startsWith("violations-") }
                                ?.sortedBy { it.name }
                                .orEmpty()
                                .flatMap { f -> f.readLines().filter { it.isNotBlank() } }
                        val totals = reports.flatMap { r -> r.readLines().filter { it.startsWith("TOTAL") } }
                        logger.lifecycle(
                            "leak kit ($judged): ${totals.joinToString("; ").ifEmpty { "no process finished" }}; merged report $merged",
                        )
                        if (bad.isNotEmpty()) {
                            // A finding is its first line and the stack under it.
                            val findings = bad.count { line -> listOf("LEAK", "HELD", "UNSEEN").any { line.startsWith(it) } }
                            throw GradleException(
                                "$findings LEAK, HELD or UNSEEN finding(s) in $judged (merged report: $merged):\n" +
                                    bad.joinToString("\n") { "  $it" },
                            )
                        }
                    }
                }
            tests.configureEach { finalizedBy(verdict) }
        }
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
    }
}

// build-logic (the layering plugin) is an included build: its sources are linted by its own ktlintCheck, which this one runs, so
// `ktlintCheck` anywhere in CI or a local gate covers it.
tasks.named("ktlintCheck") { dependsOn(gradle.includedBuild("conventions").task(":ktlintCheck")) }

// A lint task reads checked-in sources only. Generated source dirs (KSP output, generated configs) live
// under build/; as lint inputs they made every lint task depend on its producer, and KSP's classpath
// pulled in the compilation of every upstream target, so `ktlintCheck` on macOS compiled the
// Kotlin/Native graph. The source set's dirs are passed as plain files, which carry no producer
// dependency. Registered before the io_uring addition below, which appends to the same source.
allprojects {
    plugins.withId("org.jlleitschuh.gradle.ktlint") {
        // A lint result is never taken from or put into the build cache: its report names the absolute paths of the worktree that
        // made it, and a result made over one set of source folders (the leak kit's on or off) answered for another's in a
        // second worktree. Linting is cheap beside what a wrong answer costs.
        tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>().configureEach {
            outputs.doNotCacheIf("a lint report holds absolute paths and the source folders differ by build options") { true }
        }
        plugins.withId("org.jetbrains.kotlin.multiplatform") {
            val buildDir = layout.buildDirectory.get().asFile
            val rootBuildDir =
                rootProject.layout.buildDirectory
                    .get()
                    .asFile
            extensions
                .getByType<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension>()
                .sourceSets
                .configureEach {
                    val dirs = kotlin
                    // The leak kit's JVM sources are linted with the kit on or off (off, they are in no source set to compile).
                    val kitSources =
                        if (name == "jvmTest" && !leakKitOn && (project === rootProject || project.name in leakKitModules)) {
                            listOf(
                                rootProject.layout.projectDirectory
                                    .dir("test-shared/leak-kit/withKit/jvmTest/kotlin")
                                    .asFile,
                            )
                        } else {
                            emptyList()
                        }
                    val suffix = name.replaceFirstChar { it.uppercase() } + "SourceSet"
                    tasks
                        .withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>()
                        .matching { it.name == "runKtlintCheckOver$suffix" || it.name == "runKtlintFormatOver$suffix" }
                        .configureEach {
                            setSource(
                                files(
                                    Callable {
                                        dirs.srcDirs.filterNot { it.startsWith(buildDir) || it.startsWith(rootBuildDir) } +
                                            kitSources
                                    },
                                ),
                            )
                        }
                }
        }
    }
}

// Lincheck model checking runs in its own task, isolated from the rest of the JVM suite.
//
// Lincheck fails *open*: when its bytecode instrumentation cannot hook a class it logs
// "Unable to transform <class>, proceeding without instrumentation", explores nothing, and reports
// the run as PASSING. Any other JVM agent on the same test JVM can cause that — it was measured in
// the sibling `buffer` repo, where Kover's coverage agent silently reduced a 22-class model check to
// a no-op that went green in 1.5s. `socket` attaches no coverage agent today, so this task is
// insurance rather than a workaround: it keeps the model-checking JVM free of agents by
// construction, and [LincheckHarnessProbe] fails loudly if anything ever changes that.
tasks.register<Test>("lincheckTest") {
    description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}

afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("lincheckTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*Lincheck*") }
    }
    tasks.named<Test>("jvmTest") {
        filter {
            excludeTestsMatching("*Lincheck*")
            isFailOnNoMatchingTests = false
        }
    }
}

// Every module's model checks say when each one starts and ends. One check runs for minutes, and a lane that prints nothing cannot be told
// from one that hangs: CI's hang watchdog, which goes by silence, ended :http's and :http3's in the middle of their work after 15
// minutes in which checks had come and gone unseen (run 51101032438, "Lincheck (modules-http)").
//
// They run on the serial collector. Between two runs of a scenario Lincheck (4.0, and its main branch of 2026-12) writes every field its snapshot
// reached back through Unsafe, and a snapshot that reaches a direct buffer reaches its Cleaner, a PhantomReference, and the private links of
// that: `discovered` is the collector's, which threads its list of found references through it. G1 finds references while the program runs,
// so a write in that time cuts the list, and the pause that walks it dies at address 0x18 in process_phantom_refs (:http3's EndReadLincheckTest,
// 2026-12-29). The serial collector finds them only while every thread stands. LincheckCollectorLincheckTest has the proof of both halves.
val lincheckCollector = "-XX:+UseSerialGC"
allprojects {
    tasks.withType<Test>().matching { it.name == "lincheckTest" }.configureEach {
        jvmArgs(lincheckCollector)
        testLogging {
            events("started", "passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
gradle.taskGraph.whenReady {
    val others = allTasks.filterIsInstance<Test>().filter { "lincheck" in it.name.lowercase() && lincheckCollector !in it.allJvmArgs }
    if (others.isNotEmpty()) {
        val paths = others.joinToString { it.path }
        throw GradleException("model checks without $lincheckCollector, on which Lincheck can crash the JVM: $paths")
    }
}

// :io gets the same isolated task, for the byte layer's model checks (leases, the packing writer, the receive-chunk pool, the
// driver's lane signal): plain Kotlin state, no sockets.
project(":io") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
    }
    afterEvaluate {
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("*Lincheck*") }
            lincheckPart("io")
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                isFailOnNoMatchingTests = false
            }
        }
    }
}

// The transport pool's and the driver lane's allocation gates again with C2 off: a 0 B pass that only C2's escape analysis earns (a value
// class returned through a suspend call, a short-lived holder) shows here as bytes, as it would on a cold JVM, on
// Android's interpreter, or under a profiler. Part of `check`.
project(":io") {
    tasks.register<Test>("jvmAllocationC1Test") {
        description = "Runs the pool and sans-IO allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        jvmArgs("-XX:TieredStopAtLevel=1")
    }
    afterEvaluate {
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("jvmAllocationC1Test") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter {
                includeTestsMatching("com.ditchoom.io.chunk.*AllocationTest")
                includeTestsMatching("com.ditchoom.io.*AllocationTest")
            }
        }
        tasks.named("check") { dependsOn("jvmAllocationC1Test") }
    }
}

// :file's positioned-read lend, :http-tunnel's pipe (a piece read in place, a write lent as it is) and :udp's links, again with C2 off.
listOf("file" to "com.ditchoom.file", "http-tunnel" to "com.ditchoom.http.tunnel", "udp" to "com.ditchoom.udp").forEach { (module, pkg) ->
    project(":$module") {
        tasks.register<Test>("jvmAllocationC1Test") {
            description = "Runs the module allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
            group = "verification"
            dependsOn("compileTestKotlinJvm")
            jvmArgs("-XX:TieredStopAtLevel=1")
        }
        afterEvaluate {
            val jvmTestTask = tasks.named<Test>("jvmTest").get()
            tasks.named<Test>("jvmAllocationC1Test") {
                testClassesDirs = jvmTestTask.testClassesDirs
                classpath = jvmTestTask.classpath
                filter { includeTestsMatching("$pkg.*AllocationTest") }
                // :udp's classpath carries this host's qnet library, which a copied classpath does not say it needs built.
                if (module == "udp") dependsOn(":udp-natives:stageQnetNativeResources")
            }
            tasks.named("check") { dependsOn("jvmAllocationC1Test") }
        }
    }
}

// :websocket's allocation gates again with C2 off, as the stand-alone repository ran them (its gates are named ...AllocationGate...Test): a zero that holds
// only thanks to C2's escape analysis is not a zero. Part of `check`.
project(":websocket") {
    tasks.register<Test>("jvmAllocationC1Test") {
        description = "Runs the WebSocket allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        jvmArgs("-XX:TieredStopAtLevel=1")
    }
    afterEvaluate {
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("jvmAllocationC1Test") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("com.ditchoom.websocket.*AllocationGate*") }
        }
        tasks.named("check") { dependsOn("jvmAllocationC1Test") }
    }
}

// :sans-io's transfer-progress gate again with C2 off: a pass that moved bytes costs 0 B with or without a callback, also without escape analysis.
project(":sans-io") {
    tasks.register<Test>("jvmAllocationC1Test") {
        description = "Runs the transfer-progress allocation gate with -XX:TieredStopAtLevel=1 (no C2)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        jvmArgs("-XX:TieredStopAtLevel=1")
    }
    afterEvaluate {
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("jvmAllocationC1Test") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("com.ditchoom.sansio.TransferAllocationTest") }
        }
        tasks.named("check") { dependsOn("jvmAllocationC1Test") }
    }
}

// :sans-io gets the same isolated task, for the ordered-completion ring: plain Kotlin state, no sockets.
project(":sans-io") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
    }
    afterEvaluate {
        dependencies.add("jvmTestImplementation", libs.lincheck)
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("*Lincheck*") }
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                isFailOnNoMatchingTests = false
            }
        }
    }
}

// :file gets the same isolated task, for the streams over one open file (OpenStreams) and the uses of its descriptor (Uses): plain Kotlin state, no file.
project(":file") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
    }
    afterEvaluate {
        dependencies.add("jvmTestImplementation", libs.lincheck)
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("*Lincheck*") }
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                isFailOnNoMatchingTests = false
            }
        }
    }
}

// :udp gets the same isolated task, for the close that never waits for a socket call (SocketCalls): plain Kotlin
// state, no sockets.
project(":udp") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
    }
    afterEvaluate {
        dependencies.add("jvmTestImplementation", libs.lincheck)
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("*Lincheck*") }
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                isFailOnNoMatchingTests = false
            }
        }
    }
}

// :io-loop gets the same isolated task, for the inbox, the deadlines and the readiness waits the transports share.
project(":io-loop") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
    }
    afterEvaluate {
        dependencies.add("jvmTestImplementation", libs.lincheck)
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("*Lincheck*") }
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                isFailOnNoMatchingTests = false
            }
        }
    }
}

// :io-loop's allocation gates again with C2 off, as the root module's (jvmAllocationC1Test above). Part of `check`.
project(":io-loop") {
    tasks.register<Test>("jvmAllocationC1Test") {
        description = "Runs the shared loop's allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        jvmArgs("-XX:TieredStopAtLevel=1")
    }
    afterEvaluate {
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("jvmAllocationC1Test") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter { includeTestsMatching("com.ditchoom.io.loop.*AllocationTest") }
        }
        tasks.named("check") { dependsOn("jvmAllocationC1Test") }
    }
}

// The loop contract (:io-loop-testkit) run against QUIC's loop and its native poller, wired from here for the reason the
// note below gives: a test-dependency line in quic-quiche/build.gradle.kts would rebuild quiche on every CI lane. The JVM and
// Kotlin/Native suites share src/loopContractTest; Android compiles neither, so the kit carries no Android target.
project(":quic-quiche") {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            sourceSets.matching { it.name == "jvmTest" || it.name == "quicheNativeTest" }.configureEach {
                kotlin.srcDir("src/loopContractTest/kotlin")
                dependencies { implementation(project(":io-loop-testkit")) }
            }
        }
    }
}

// Test JVM forks. A fork is a separate process, so everything a suite keeps process-wide (the owned loops and read pools,
// the pool-out and leak-kit counters, system properties a test sets and restores, native library extraction) is its own in each fork,
// and classes spread over forks without any change to them. `-P<name>=N` sets N (1 = the old single process); the default is the
// CPUs less one, capped at 4 and by 3 GB of RAM per fork, so a Mac gets 4; on GitHub's runners (GITHUB_ACTIONS) it is 1: the 4-core runners
// showed no saving from forks (run 50959331362 against 50941305898: 921 s and 932 s, 1073 s and 1212 s per leg). The allocation,
// timing, memory and Lincheck tasks keep a process of their own: they are other tasks and are not given forks here.
fun testForks(property: String): Int {
    val requested =
        providers
            .gradleProperty(property)
            .orNull
            ?.toIntOrNull()
    if (requested != null) return requested.coerceAtLeast(1)
    if (System.getenv("GITHUB_ACTIONS") == "true") return 1
    val cpus = Runtime.getRuntime().availableProcessors()
    val ramGb =
        (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
            ?.totalMemorySize
            ?.let { (it / (1L shl 30)).toInt() } ?: 8
    return minOf(4, cpus - 1, ramGb / 3).coerceAtLeast(1)
}

project(":quic-quiche") {
    afterEvaluate {
        tasks.named<Test>("jvmTest") { maxParallelForks = testForks("quicheTestForks") }
    }
}

// :quic-quiche gets the same isolated task, configured from here rather than in its own build
// script: quic-quiche/build.gradle.kts is hashed into the quiche native cache keys
// (quiche-*-v8, quiche-cargo-target-v3, quiche-apple-v3), so one test-dependency line there would make
// every CI lane rebuild quiche from source once. The task takes jvmTest's compiled classes and runtime
// classpath as they stand BEFORE that module's own afterEvaluate stages the quiche natives onto it, and
// none of jvmTest's native-build dependencies: what it checks is plain Kotlin state (the deadline queue), so it
// needs no JNI library and no cargo build.
project(":quic-quiche") {
    tasks.register<Test>("lincheckTest") {
        description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        // Every class here is model checking: one busy thread, no shared state with the other classes. Run
        // serially they are the longest stretch of the Linux checks lane, so the classes spread over forks;
        // Gradle's worker leases still bound the forks together with every other task's work.
        maxParallelForks = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)
    }
    // Main-thread safety of the run-to-completion core: a caller on a main dispatcher must make no blocking
    // call. BlockHound is a Java agent, so it gets its own JVM (see :testsuite's mainThreadSafetyTest);
    // unlike lincheckTest it drives a real handshake, so it runs on jvmTest's final classpath, which carries the
    // quiche natives, and on its launcher, resolved when the task runs.
    tasks.register<Test>("mainThreadSafetyTest") {
        description = "Drives the core from a non-blocking main-like thread under BlockHound"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        forkEvery = 1
        jvmArgs("-XX:+EnableDynamicAgentLoading", "-XX:+AllowRedefinitionToAddDeleteMethods")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
    // The core's allocation gates measure the production path: they run in their own JVM without the CI-only
    // recv_info lifecycle guard (QUIC_RECVINFO_GUARD), a diagnostic wrapper on the receive path.
    tasks.register<Test>("coreAllocationTest") {
        description = "Runs the core allocation gates on the production QuicheApi, without diagnostic wrappers"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
    // The core's allocation gates again with C2 off, as the other modules' jvmAllocationC1Test: a 0 B pass that only C2's escape
    // analysis earns (a boxed value, a held iterator, a closure) shows here as bytes, as on a cold JVM or Android's interpreter.
    tasks.register<Test>("jvmAllocationC1Test") {
        description = "Runs the core allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
    // Tests of behaviour a later step delivers, red until it lands: named Pending*Tests, never in jvmTest. They run on the
    // allocation gates' conditions, since some of them are allocation gates.
    tasks.register<Test>("pendingTest") {
        description = "Runs the tests of behaviour not yet delivered; they fail until it is"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
    // What an idle QUIC connection retains (heap, direct, resident set): thousands of connections and a settled heap between
    // counts, so its own task, on the allocation gates' conditions. `-Pretained.report=<dir>` adds the histogram diff and NMT.
    // One retained-memory run at a time on a machine, QUIC's and TCP's alike: the TCP run leaves ten thousand ports in TIME_WAIT, and
    // another run's dials then fail. The same lock file as :tcp:retainedMemoryTest; a finalizer task releases it, tests failed or not.
    val retainedHeld = arrayOfNulls<Any>(2)
    tasks.register("releaseRetainedMemoryLock") {
        doLast {
            (retainedHeld[1] as? FileLock)?.release()
            (retainedHeld[0] as? FileChannel)?.close()
            retainedHeld[0] = null
            retainedHeld[1] = null
        }
    }
    tasks.register<Test>("retainedMemoryTest") {
        finalizedBy("releaseRetainedMemoryLock")
        doFirst {
            val file = File(System.getProperty("java.io.tmpdir"), "ditchoom-retained-memory.lock")
            val channel =
                FileChannel.open(
                    file.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            // Polls for up to 90 minutes (a full run is about 40).
            repeat(5_400) {
                val taken =
                    try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                if (taken != null) {
                    retainedHeld[0] = channel
                    retainedHeld[1] = taken
                    return@doFirst
                }
                Thread.sleep(1_000)
            }
            channel.close()
            throw GradleException("another retained-memory run held $file for 90 minutes")
        }
        description = "Measures and gates the heap and direct bytes an idle QUIC connection retains"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        maxHeapSize = "2g"
        jvmArgs("-XX:NativeMemoryTracking=summary")
        listOf("retained.report", "retained.few", "retained.many").forEach { key ->
            providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
        }
        testLogging { showStandardStreams = true }
    }
    // Gates that time the core against the wall clock (the datagram drop gate's full-speed reader, the lost-wakeup and
    // deadline tests) run in a JVM of their own after every other Test task in the build: no thread a thousand earlier
    // tests left behind, no other worker JVM, competes for the runner's 3 vCPUs. OpDeadlineAllocationTests matches the
    // names but stays in coreAllocationTest: an allocation gate runs without the CI-only recv_info guard.
    val timingSensitive =
        listOf(
            // Measures the process's native footprint across ten thousand reads against the wall clock.
            "com.ditchoom.quic.quiche.core.edge.CoreStreamReadMemorySoakTests",
            // The stall probe's own tests time a sleep, a spin and full collections against its 1 ms sampler.
            "com.ditchoom.quic.quiche.core.testing.StallProbeTests",
            "com.ditchoom.quic.quiche.core.testing.ProcessCpuTests",
            // Not timed: they ask what this process left in its temp directory, so they need one JVM and a directory of its own.
            "com.ditchoom.quic.quiche.PemFilesFailureTests",
            "com.ditchoom.quic.quiche.PemFilesCancellationTests",
            "com.ditchoom.quic.quiche.core.edge.CorePemBindTests",
            "com.ditchoom.quic.quiche.core.testing.KeyFilesTests",
            "*Deadline*Tests",
            "*Wakeup*Tests",
            // The opt-in measurements (MEASURE_*): their CPU and allocation per MiB are the production path's, without the probes.
            "*Measurement",
        )
    // Tests that seed quiche's own random draws (packet-number skips, PATH_CHALLENGE data) need the simulation library,
    // `libquiche_sim` of :quic-quiche-sim: the published library has no way to seed a draw. They run in a JVM of their
    // own whose classpath puts that module's image first, so the engine binds the simulation library there and nowhere
    // else; every other Test task runs the library that ships. A class belongs here when a test of it seeds quiche:
    //   * replay.conditions: the condition replays (`ConditionReplay`), which replay a recorded walk and compare it
    //     step by step;
    //   * SimLibrarySeedsQuicheTests: the simulation library's own proof that a pinned state decides a draw.
    // A seeded test left out of this list fails in jvmTest with SimLibraryAbsentException, which says why.
    val seededTests =
        listOf(
            "com.ditchoom.quic.quiche.SimLibrarySeedsQuicheTests",
            "com.ditchoom.quic.quiche.SimKeyUpdateTests",
            "com.ditchoom.quic.quiche.SimKeyUpdateEngineTests",
            // Play a recording they made with quiche told where the recorded connection skipped a packet number.
            "com.ditchoom.quic.quiche.replay.RecordedMovesReplayTests",
            "com.ditchoom.quic.quiche.replay.DriverCallReplayTests",
            "com.ditchoom.quic.quiche.replay.CoreRecordingReplayTests",
            // Plays the traces of a folder outside the repository (TRIP_RECORDINGS), skips told as above; skipped without one.
            "com.ditchoom.quic.quiche.replay.TripTracesReplayTests",
            // Searches the seeds MOVES_SEARCH names, quiche's draws seeded; skipped without it.
            "com.ditchoom.quic.quiche.core.edge.MovesLossSearchTests",
            "com.ditchoom.quic.quiche.replay.conditions.*",
        )
    // The seeded sweeps: hundreds of seeded replays of one configuration each (HandshakeLossSweepTests: 10 tests x 200 seeds, about
    // 38 s of CPU). They need the simulation library as the rest of `seededTests` does, and run in handshakeSweepTest, a task of
    // their own, which CI names beside jvmTest and `check` depends on, so that jvmTest and jvmSimTest, which every local
    // check runs, stay short. HandshakeConditionTests is NOT here: it is one 300-seed test among single-seed
    // ones (6.6 s), a mixed class, not a sweep class.
    val sweepTests =
        listOf(
            "com.ditchoom.quic.quiche.replay.conditions.HandshakeLossSweepTests",
        )
    // The network walk past what a pull request runs: every order of four readings of a device's network, of three of the wider alphabet, and of
    // two over a real pair (about 1.6 million orders). They need nothing but jvmTest's own conditions and run in networkWalkTest, a task of
    // their own: the nightly run and the full mode of the release run name it, so that jvmTest, which every pull request runs, keeps the
    // walk to three readings (under ten seconds).
    val networkWalkTests =
        listOf(
            "com.ditchoom.quic.quiche.core.edge.NetworkOrdersDeepTests",
        )
    // Pre-release measurements: tests that MEASURE (memory per connection and the like) and print the numbers. They are not a
    // correctness check of a change, so jvmTest excludes them and neither `check` nor a PR lane runs them: releaseMeasureTest does,
    // in the release workflows (alpha.yaml, merged.yaml) before anything is published. A class joins this list to leave jvmTest;
    // the task fails if it ran no test or missed a listed class.
    val releaseMeasureTests =
        listOf(
            // The server's heap, factory memory and resident growth per idle connection (about 22 s). Printed, not gated.
            "com.ditchoom.quic.quiche.core.edge.IdleConnectionMemoryTests",
        )
    // Tests that need a real qlog (a file quiche wrote, its budget, its rotation, the qlog directory door) need the diagnostic
    // library, `libquiche_diag` of :quic-quiche-diag: the shipped library is built without qlog, and its
    // `quiche_conn_set_qlog_path` answers false for every path. They run in a JVM of their own whose classpath puts that
    // module's image first; every other Test task runs the library that ships. A class belongs here when a test of it reads a
    // qlog. A test left out of this list fails in jvmTest, where `requireQlog()` says why (and skips it loudly).
    val qlogTests =
        listOf(
            "com.ditchoom.quic.quiche.core.edge.CoreQlogTests",
            "com.ditchoom.quic.quiche.core.edge.CoreQlogBudgetDoorTests",
            "com.ditchoom.quic.quiche.release.ReleaseEntropyBehaviourTests",
        )
    // Tests that run in jvmTest too (they do not need qlog to pass on the shipped engine, or skip loudly there) and run
    // here as well, so that the half of each that needs qlog runs on the library that has it.
    val qlogAlsoTests =
        listOf(
            "com.ditchoom.quic.quiche.core.edge.CoreQlogBudgetTests",
            "com.ditchoom.quic.quiche.core.edge.CoreKeyLogTests",
            "com.ditchoom.quic.quiche.QuicheApiCallSurfaceTests",
        )
    tasks.register<Test>("jvmDiagTest") {
        description = "Runs the tests that read a qlog, on the diagnostic library (the shipped library has none)"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing.
        val ran = AtomicLong()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) = Unit

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast { check(ran.get() > 0) { "jvmDiagTest ran no test: its filter matches no class" } }
    }
    tasks.register<Test>("jvmSimTest") {
        description = "Runs the tests that seed quiche's random draws, on the simulation library"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing.
        val ran = AtomicLong()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) = Unit

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast { check(ran.get() > 0) { "jvmSimTest ran no test: its filter matches no class" } }
    }
    tasks.register<Test>("handshakeSweepTest") {
        description = "Runs the seeded handshake-loss sweeps (hundreds of replays each), on the simulation library"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing; and a sweep
        // class that is excluded from jvmTest and jvmSimTest must run here, so each class of `sweepTests` has to be seen.
        val ran = AtomicLong()
        val classesRun = ConcurrentHashMap.newKeySet<String>()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) {
                    testDescriptor.className?.let({ classesRun.add(it) })
                }

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast {
            check(ran.get() > 0) { "handshakeSweepTest ran no test: its filter matches no class" }
            val missing = sweepTests.filter { it !in classesRun }
            check(missing.isEmpty()) {
                "handshakeSweepTest did not run $missing: a sweep class is in no task (jvmTest and jvmSimTest exclude it)"
            }
        }
    }
    tasks.register<Test>("releaseMeasureTest") {
        description = "Runs the pre-release measurements (memory per idle connection and the like), in the release workflows only"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        maxParallelForks = 1
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing; and a measurement
        // class that jvmTest excludes must run here, so each class of `releaseMeasureTests` has to be seen.
        val ran = AtomicLong()
        val classesRun = ConcurrentHashMap.newKeySet<String>()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) {
                    testDescriptor.className?.let({ classesRun.add(it) })
                }

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast {
            check(ran.get() > 0) { "releaseMeasureTest ran no test: its filter matches no class" }
            val missing = releaseMeasureTests.filter { it !in classesRun }
            check(missing.isEmpty()) {
                "releaseMeasureTest did not run $missing: a measurement class is in no task (jvmTest excludes it)"
            }
        }
    }
    tasks.register<Test>("networkWalkTest") {
        description =
            "Walks every order of a device's network readings to the depth jvmTest leaves out (nightly and the release run's full mode)"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        maxParallelForks = 1
        maxHeapSize = "2g"
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing; and a walk class that jvmTest
        // excludes must run here, so each class of `networkWalkTests` has to be seen.
        val ran = AtomicLong()
        val classesRun = ConcurrentHashMap.newKeySet<String>()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) {
                    testDescriptor.className?.let({ classesRun.add(it) })
                }

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast {
            check(ran.get() > 0) { "networkWalkTest ran no test: its filter matches no class" }
            val missing = networkWalkTests.filter { it !in classesRun }
            check(missing.isEmpty()) {
                "networkWalkTest did not run $missing: a walk class is in no task (jvmTest excludes it)"
            }
        }
    }
    tasks.register<Test>("timingSensitiveTest") {
        description = "Runs the wall-clock timing gates alone, after every other Test task"
        group = "verification"
        dependsOn("compileTestKotlinJvm", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        maxParallelForks = 1
        mustRunAfter(rootProject.allprojects.map { p -> p.tasks.withType<Test>().matching { it.name != name || p != project } })
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
        // A filter that stops matching (a renamed class) must fail here, not leave a green task that ran nothing.
        val ran = AtomicLong()
        addTestListener(
            object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) = Unit

                override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: TestDescriptor,
                    result: TestResult,
                ) = Unit

                override fun afterSuite(
                    suite: TestDescriptor,
                    result: TestResult,
                ) {
                    if (suite.parent == null) ran.set(result.testCount)
                }
            },
        )
        doLast { check(ran.get() > 0) { "timingSensitiveTest ran no test: its filter matches no class" } }
    }
    afterEvaluate {
        dependencies.add("jvmTestImplementation", libs.lincheck)
        dependencies.add(
            "jvmTestImplementation",
            "io.projectreactor.tools:blockhound:${providers.gradleProperty("blockHoundVersion").get()}",
        )
        // Every test of every task below reports its end to FlightEvidenceListener (a JUnit Platform listener found by
        // ServiceLoader), which writes the test's connections' flight recordings when it fails. The vintage engine runs the
        // JUnit 4 tests on the Platform.
        // kotlin.test's JUnit 4 flavour is named so that Kotlin does not pick its JUnit 5 one for a Platform run: the tests keep
        // JUnit 4's annotations and rules (NoServerLoopLeft).
        dependencies.add("jvmTestImplementation", dependencies.kotlin("test-junit"))
        configurations.matching { it.name.startsWith("jvmTest") }.configureEach {
            resolutionStrategy.capabilitiesResolution.withCapability("org.jetbrains.kotlin:kotlin-test-framework-impl") {
                candidates.firstOrNull { (it.id as? ModuleComponentIdentifier)?.module == "kotlin-test-junit" }?.let { select(it) }
            }
        }
        dependencies.add("jvmTestImplementation", "org.junit.vintage:junit-vintage-engine:5.11.4")
        dependencies.add("jvmTestImplementation", "org.junit.platform:junit-platform-launcher:1.11.4")
        // The seeding API on the test compile classpath; the image (the names class and the natives) only on
        // jvmSimTest's runtime classpath. Both are test configurations: nothing published reaches :quic-quiche-sim.
        dependencies.add("jvmTestImplementation", project(":quic-quiche-sim"))
        val jvmSimTestImage =
            configurations.create("jvmSimTestImage") {
                isCanBeConsumed = false
                isCanBeResolved = true
                attributes {
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "quic-quiche-sim-image"))
                }
            }
        dependencies.add(
            jvmSimTestImage.name,
            dependencies.project(mapOf("path" to ":quic-quiche-sim", "configuration" to "simImageElements")),
        )
        val jvmDiagTestImage =
            configurations.create("jvmDiagTestImage") {
                isCanBeConsumed = false
                isCanBeResolved = true
                attributes {
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "quic-quiche-diag-image"))
                }
            }
        dependencies.add(
            jvmDiagTestImage.name,
            dependencies.project(mapOf("path" to ":quic-quiche-diag", "configuration" to "diagImageElements")),
        )
        val jvmTestTasks =
            listOf(
                "jvmTest",
                "lincheckTest",
                "mainThreadSafetyTest",
                "coreAllocationTest",
                "timingSensitiveTest",
                "jvmSimTest",
                "handshakeSweepTest",
                "releaseMeasureTest",
                "networkWalkTest",
                "jvmDiagTest",
                "pendingTest",
            )
        for (name in jvmTestTasks) {
            tasks.named<Test>(name) { useJUnitPlatform() }
        }
        val jvmTestTask = tasks.named<Test>("jvmTest").get()
        tasks.named<Test>("lincheckTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = jvmTestTask.classpath
            filter {
                includeTestsMatching("*Lincheck*")
                // CI spreads these model checks over runners (build-linux.yaml's lincheck-quiche): one shard
                // names its classes with --tests, the other leaves them out with -PlincheckExclude=<pattern>[,<pattern>].
                val excluded = providers.gradleProperty("lincheckExclude").orNull.orEmpty()
                for (pattern in excluded.split(',')) {
                    if (pattern.isNotBlank()) excludeTestsMatching(pattern.trim())
                }
            }
        }
        tasks.named<Test>("mainThreadSafetyTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            doFirst { environment(jvmTestTask.environment) }
            // By file name, not only by filter: a filter that starts with `*` cannot rule out a class before it is loaded, and with
            // forkEvery = 1 every other test class then cost a JVM of its own that ran nothing (3.3 s each, over 9 minutes on Linux
            // until the job was stopped, run 51093711410).
            include("**/*MainThreadSafety*.class")
            filter {
                includeTestsMatching("*MainThreadSafety*")
            }
        }
        tasks.named<Test>("coreAllocationTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            doFirst { environment(jvmTestTask.environment - "QUIC_RECVINFO_GUARD") }
            // Assertions turn on coroutine debug mode, which names each coroutine's thread per step: not the production path.
            systemProperty("kotlinx.coroutines.debug", "off")
            // Each method is compiled on the thread whose calls crossed its threshold, which waits for the code: what a
            // gate measures after a warm-up is then set by the calls made, never by how busy the host's compiler threads are.
            jvmArgs("-Xbatch")
            // Extra JVM flags for a diagnostic run, e.g. -PallocTestJvmArgs=-XX:-UseTLAB for an exact per-object breakdown
            // or -PallocTestJvmArgs=-XX:-DoEscapeAnalysis to see what the JIT removes.
            providers.gradleProperty("allocTestJvmArgs").orNull?.let { extra -> jvmArgs(extra.split(" ")) }
            filter {
                includeTestsMatching("com.ditchoom.quic.quiche.core.*AllocationTests")
                // The registered gates among quic-quiche's classes (gradle/allocation-gate-classes.txt), as the *AllocationTests above.
                allocationGatePatterns.filter { it.startsWith("com.ditchoom.quic.quiche.") }.forEach(::includeTestsMatching)
            }
        }
        // coreAllocationTest's gates and conditions, with -XX:TieredStopAtLevel=1 in place of C2.
        tasks.named<Test>("jvmAllocationC1Test") {
            useJUnitPlatform()
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            doFirst { environment(jvmTestTask.environment - "QUIC_RECVINFO_GUARD") }
            systemProperty("kotlinx.coroutines.debug", "off")
            jvmArgs("-XX:TieredStopAtLevel=1", "-Xbatch")
            filter {
                includeTestsMatching("com.ditchoom.quic.quiche.core.*AllocationTests")
                allocationGatePatterns.filter { it.startsWith("com.ditchoom.quic.quiche.") }.forEach(::includeTestsMatching)
            }
        }
        // By class file, not by name: a filter that begins with `*` has every class loaded to look for tests, and the meter of these reads
        // the C allocator through java.lang.foreign, which a JDK 17 launcher does not have.
        tasks.withType<Test>().matching { it.name != "retainedMemoryTest" }.configureEach {
            exclude(
                "com/ditchoom/quic/quiche/retained/**",
            )
        }
        tasks.named<Test>("retainedMemoryTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            doFirst { environment(jvmTestTask.environment - "QUIC_RECVINFO_GUARD") }
            systemProperty("kotlinx.coroutines.debug", "off")
            filter { includeTestsMatching("com.ditchoom.quic.quiche.retained.*Test") }
        }
        tasks.named<Test>("pendingTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            doFirst { environment(jvmTestTask.environment - "QUIC_RECVINFO_GUARD") }
            systemProperty("kotlinx.coroutines.debug", "off")
            jvmArgs("-Xbatch") // as coreAllocationTest: some of these are allocation gates
            filter {
                includeTestsMatching("com.ditchoom.quic.quiche.*.Pending*")
                // No such test is the good state: nothing is owed.
                isFailOnNoMatchingTests = false
            }
        }
        // jvmTest's own conditions but the recv_info guard, a diagnostic wrapper whose own work would be timed with the core's;
        // the allocation gates among the names stay in coreAllocationTest.
        tasks.named<Test>("timingSensitiveTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            val left = setOf("quic.recvInfoGuard", "core.coroutines.dump", "kotlinx.coroutines.debug", "leakkit.dir")
            systemProperties(jvmTestTask.systemProperties - left)
            // On the command line: a JVM keeps the temp directory it was started with, whatever the property is set to later.
            systemProperty("java.io.tmpdir", temporaryDir.path)
            // Unset, -ea turns coroutine debug mode on: every dispatch renames its thread, a StringBuilder each.
            systemProperty("kotlinx.coroutines.debug", "off")
            doFirst { environment(jvmTestTask.environment - "QUIC_RECVINFO_GUARD") }
            filter {
                timingSensitive.forEach(::includeTestsMatching)
                excludeTestsMatching("com.ditchoom.quic.quiche.core.*AllocationTests")
            }
        }
        // jvmTest's own conditions, with the simulation image ahead of everything and without the published natives.
        val publishedNatives =
            layout.buildDirectory
                .dir("generated-native-resources/jvmMain")
                .get()
                .asFile
        val simHost = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac || System.getProperty("os.name") == "Linux"
        tasks.named<Test>("jvmSimTest") {
            onlyIf("simulation natives exist for macOS and Linux hosts only") { simHost }
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(jvmSimTestImage) + files(Callable { jvmTestTask.classpath.filter { it != publishedNatives } })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            systemProperties(jvmTestTask.systemProperties - "leakkit.dir")
            doFirst { environment(jvmTestTask.environment) }
            filter {
                seededTests.forEach(::includeTestsMatching)
                sweepTests.forEach(::excludeTestsMatching)
            }
        }
        // jvmTest's own conditions and the published library, for the pre-release measurements alone.
        tasks.named<Test>("releaseMeasureTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            systemProperties(jvmTestTask.systemProperties - "leakkit.dir")
            doFirst { environment(jvmTestTask.environment) }
            filter { releaseMeasureTests.forEach(::includeTestsMatching) }
        }
        // jvmTest's own conditions and the published library, for the deep network walk alone.
        tasks.named<Test>("networkWalkTest") {
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            systemProperties(jvmTestTask.systemProperties - "leakkit.dir")
            doFirst { environment(jvmTestTask.environment) }
            filter { networkWalkTests.forEach(::includeTestsMatching) }
        }
        // jvmSimTest's own conditions and image: the same JVM as the seeded tests, for the sweeps alone.
        tasks.named<Test>("handshakeSweepTest") {
            onlyIf("simulation natives exist for macOS and Linux hosts only") { simHost }
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(jvmSimTestImage) + files(Callable { jvmTestTask.classpath.filter { it != publishedNatives } })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            systemProperties(jvmTestTask.systemProperties - "leakkit.dir")
            doFirst { environment(jvmTestTask.environment) }
            filter { sweepTests.forEach(::includeTestsMatching) }
        }
        tasks.named<Test>("jvmDiagTest") {
            onlyIf("diagnostic natives exist for macOS and Linux hosts only") { simHost }
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(jvmDiagTestImage) + files(Callable { jvmTestTask.classpath.filter { it != publishedNatives } })
            javaLauncher.set(jvmTestTask.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.jvmArgs.orEmpty() })
            systemProperties(jvmTestTask.systemProperties - "leakkit.dir")
            doFirst { environment(jvmTestTask.environment) }
            filter { (qlogTests + qlogAlsoTests).forEach(::includeTestsMatching) }
        }
        tasks.named<Test>("jvmTest") {
            filter {
                excludeTestsMatching("*Lincheck*")
                excludeTestsMatching("*MainThreadSafety*")
                excludeTestsMatching("com.ditchoom.quic.quiche.core.*AllocationTests")
                allocationGatePatterns.filter { it.startsWith("com.ditchoom.quic.quiche.") }.forEach(::excludeTestsMatching)
                excludeTestsMatching("com.ditchoom.quic.quiche.*.Pending*")
                excludeTestsMatching("com.ditchoom.quic.quiche.retained.*")
                timingSensitive.forEach(::excludeTestsMatching)
                seededTests.forEach(::excludeTestsMatching)
                qlogTests.forEach(::excludeTestsMatching)
                releaseMeasureTests.forEach(::excludeTestsMatching)
                networkWalkTests.forEach(::excludeTestsMatching)
                isFailOnNoMatchingTests = false
            }
            finalizedBy("coreAllocationTest", "jvmAllocationC1Test", "timingSensitiveTest", "jvmSimTest", "jvmDiagTest")
        }
        // Not a finalizer of jvmTest: a local jvmTest does not run the sweeps. check and the CI JVM lanes (which name the task beside jvmTest) do.
        tasks.named("check") { dependsOn("handshakeSweepTest") }
    }
}

tasks.register("nextVersion") {
    doLast { println(getNextVersion(false)) }
}

// Local check of the release-version choice over sample Maven Central listings (no network).
tasks.register("checkReleaseVersionSelection") {
    @Suppress("UNCHECKED_CAST")
    val highestRelease = project.extra["highestRelease"] as (List<String>) -> Any
    doLast {
        val today = listOf("1.0.1", "4.9.0", "4.10.0", "4.30.0", "4.29.5")

        fun expect(
            name: String,
            listed: List<String>,
            want: String,
        ) {
            val got = highestRelease(listed).toString()
            check(got == want) { "$name: expected $want, got $got" }
            println("ok: $name -> $got")
        }
        expect("today's listing", today, "4.30.0")
        expect("a prerelease is not a release", today + "5.0.0-alpha01", "4.30.0")
        expect("versions order numerically, not as text", listOf("4.9.0", "4.10.0", "4.2.11"), "4.10.0")
        expect("garbage entries are skipped", listOf("garbage", "4.1", "4.1.x", "", "4.2.0", "4.3.0-SNAPSHOT", "99999999999.0.0"), "4.2.0")
        val none = runCatching { highestRelease(listOf("5.0.0-alpha01", "junk")) }.exceptionOrNull()
        check(none != null && none.javaClass.simpleName == "NoReleaseVersionException") {
            "no release: expected NoReleaseVersionException, got $none"
        }
        println("ok: no release -> ${none!!.message}")
    }
}

dokka {
    dokkaSourceSets.configureEach {
        externalDocumentationLinks.register("kotlin-stdlib") {
            url("https://kotlinlang.org/api/latest/jvm/stdlib/")
            packageListUrl("https://kotlinlang.org/api/latest/jvm/stdlib/package-list")
        }
        externalDocumentationLinks.register("kotlinx-coroutines") {
            url("https://kotlinlang.org/api/kotlinx.coroutines/")
            packageListUrl("https://kotlinlang.org/api/kotlinx.coroutines/package-list")
        }
        reportUndocumented.set(false)
    }

    // Suppress duplicate Apple source sets - keep only macosArm64 as representative
    val suppressedAppleTargets =
        listOf(
            "iosArm64",
            "iosSimulatorArm64",
            "tvosArm64",
            "tvosSimulatorArm64",
            "watchosDeviceArm64",
            "watchosSimulatorArm64",
        )
    dokkaSourceSets {
        suppressedAppleTargets.forEach { target ->
            findByName("${target}Main")?.suppress?.set(true)
        }
    }
}

// Copy Dokka output to Docusaurus static directory
tasks.register<Copy>("copyDokkaToDocusaurus") {
    description = "Generate and copy API documentation to Docusaurus"
    group = "documentation"
    dependsOn("dokkaGenerateHtml")

    from(layout.buildDirectory.dir("dokka/html"))
    into(layout.projectDirectory.dir("docs/static/api"))
}

// ──────────────────────────────────────────────────────────────────────
// Test harness (local Docker Compose). Phase 1 — echo + http only.
// Design: TESTING_STRATEGY.md  ·  Stack: test-harness/README.md
// ──────────────────────────────────────────────────────────────────────

val harnessDir = layout.projectDirectory.dir("test-harness")
val harnessEnvFile = harnessDir.file("harness.env")
val harnessGeneratedDir = layout.buildDirectory.dir("generated/harness/commonTest")

// Reads test-harness/harness.env and writes a generated Kotlin object
// onto commonTest's source path. One object, zero expect/actual — visible
// identically on JVM, K/N, Apple, JS, and wasmJs (none of which need to
// hand-roll a system-property reader). Edit harness.env, run this task,
// every target sees the new value.
val generateHarnessConfig by tasks.registering {
    group = "verification"
    description = "Generate HarnessConfig.kt from test-harness/harness.env"
    val envFile = harnessEnvFile
    val outDir = harnessGeneratedDir
    inputs.file(envFile)
    outputs.dir(outDir)
    doLast {
        val env =
            envFile.asFile
                .readLines()
                .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
                .associate { line ->
                    val i = line.indexOf('=')
                    require(i > 0) { "Malformed harness.env line: '$line'" }
                    line.substring(0, i).trim() to line.substring(i + 1).trim()
                }

        fun req(key: String): String = env[key] ?: error("Missing $key in $envFile")
        val pkgDir = outDir.get().asFile.resolve("com/ditchoom/tcp/harness")
        pkgDir.mkdirs()
        pkgDir.resolve("HarnessConfig.kt").writeText(
            buildString {
                append("// Generated from test-harness/harness.env — DO NOT EDIT.\n")
                // Suppress ktlint's SCREAMING_SNAKE_CASE rule: we deliberately use camelCase
                // for object members so call sites read like normal properties.
                append("@file:Suppress(\"ktlint:standard:property-naming\")\n\n")
                append("package com.ditchoom.tcp.harness\n\n")
                append("/**\n")
                append(" * Endpoints for the local docker-compose test harness.\n")
                append(" * Single source of truth: edit test-harness/harness.env and re-run\n")
                append(" * `:generateHarnessConfig` (auto-fired by every test task).\n")
                append(" */\n")
                append("internal object HarnessConfig {\n")
                append("    const val host: String = \"${req("HARNESS_HOST")}\"\n")
                append("    const val echoPort: Int = ${req("ECHO_PORT")}\n")
                append("    const val httpPort: Int = ${req("HTTP_PORT")}\n")
                append("    const val tlsValidPort: Int = ${req("TLS_VALID_PORT")}\n")
                append("    const val tlsSelfSignedPort: Int = ${req("TLS_SELF_SIGNED_PORT")}\n")
                append("    const val tlsExpiredPort: Int = ${req("TLS_EXPIRED_PORT")}\n")
                append("    const val tlsWrongHostPort: Int = ${req("TLS_WRONG_HOST_PORT")}\n")
                append("    const val tlsUntrustedPort: Int = ${req("TLS_UNTRUSTED_PORT")}\n")
                append("    const val tlsTls13Port: Int = ${req("TLS_TLS13_PORT")}\n")
                append("    const val tlsSniStrictPort: Int = ${req("TLS_SNI_STRICT_PORT")}\n")
                append("    const val netemBlackholeHost: String = \"${req("NETEM_BLACKHOLE_HOST")}\"\n")
                append("    const val netemBlackholePort: Int = ${req("NETEM_BLACKHOLE_PORT")}\n")
                append("    const val toxiproxyApiPort: Int = ${req("TOXIPROXY_API_PORT")}\n")
                append("    const val toxiproxyEchoPort: Int = ${req("TOXIPROXY_ECHO_PORT")}\n")
                append("    const val toxiproxyHttpPort: Int = ${req("TOXIPROXY_HTTP_PORT")}\n")
                append("    const val toxiproxyTlsPort: Int = ${req("TOXIPROXY_TLS_PORT")}\n")
                append("    const val rstPort: Int = ${req("RST_PORT")}\n")
                append("}\n")
            },
        )
    }
}

// :tcp's commonTest compiles the generated object (its build script adds this task's output directory).

// The random model of the byte verbs, which QUIC streams' tests (:quic-quiche) run too.
kotlin.sourceSets.named("commonTest") { kotlin.srcDir(layout.projectDirectory.dir("src/scopedIoModel/kotlin")) }

// Test helpers the byte-verb tests of this module and of :tcp both use (read-helpers, scripted links, a frame machine).
kotlin.sourceSets.named("commonTest") { kotlin.srcDir(layout.projectDirectory.dir("src/commonTestSupport/kotlin")) }

listOf(project(":"), project(":io"), project(":tcp")).forEach { module ->
    module.tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
        // Gradle's console formatter walks an exception's cause chain but never its suppressed exceptions;
        // printStackTrace prints both. kotlinx-coroutines-test's UncaughtExceptionsBeforeTest carries the
        // leaker's stack only as a suppressed exception.
        addTestListener(
            object : org.gradle.api.tasks.testing.TestListener {
                override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) = Unit

                override fun afterSuite(
                    suite: org.gradle.api.tasks.testing.TestDescriptor,
                    result: org.gradle.api.tasks.testing.TestResult,
                ) = Unit

                override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) = Unit

                override fun afterTest(
                    testDescriptor: org.gradle.api.tasks.testing.TestDescriptor,
                    result: org.gradle.api.tasks.testing.TestResult,
                ) {
                    if (result.resultType != org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE) return
                    val test = "${testDescriptor.className}.${testDescriptor.name}"
                    result.exceptions.forEach { logger.lifecycle("TEST FAILURE $test threw:\n${it.stackTraceToString()}") }
                }
            },
        )
        // Worker stderr is where an uncaught coroutine exception lands (a CoroutineExceptionHandler service
        // and the JVM's final-resort handler both print there); Gradle forwards none of it unless asked.
        addTestOutputListener(
            org.gradle.api.tasks.testing.TestOutputListener { descriptor, event ->
                if (event.destination == org.gradle.api.tasks.testing.TestOutputEvent.Destination.StdErr) {
                    logger.lifecycle("TEST STDERR ${descriptor.className}.${descriptor.name}: ${event.message.trimEnd()}")
                }
            },
        )
    }
}

// Every module's test failures print their assertion message and trace. Gradle's default SHORT format logs
// only "FAILED" + the exception's class and top frame (`AssertionError at Assert.java:89`), dropping the
// message, so a CI failure is un-actionable without downloading the report. Applied to every project: a
// root-level configureEach does not cross project boundaries, and testsuite's latency failure
// printed bare for exactly that reason.
allprojects {
    tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
        testLogging {
            events("failed", "skipped")
            showExceptions = true
            showCauses = true
            showStackTraces = true
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

// Every JVM test worker logs its safepoints and collections to build/jvm-logs/, size-capped, so a stall can be
// explained afterwards: a pause covering it, or none. CI uploads the directory with a failed run's reports, and
// StallProbe (quic's jvmTest) reads its own worker's safepoint log. `-PjvmLogs=false` turns it off.
// The path is relative to the worker's directory: -Xlog splits its option on ':', so a Windows drive letter breaks it.
val jvmLogs =
    providers.gradleProperty("jvmLogs").orElse("true").get().let {
        it.toBooleanStrictOrNull() ?: error("-PjvmLogs must be true or false, got '$it'")
    }
if (jvmLogs) {
    allprojects {
        tasks.withType<Test>().configureEach {
            val logs = layout.buildDirectory.dir("jvm-logs")
            val worker = this
            doFirst { logs.get().asFile.mkdirs() }
            jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    val dir =
                        worker.workingDir
                            .toPath()
                            .relativize(logs.get().asFile.toPath())
                            .toString()
                            .replace('\\', '/')
                    listOf("safepoint*", "gc*").map { tags ->
                        "-Xlog:$tags:file=$dir/${tags.trimEnd('*')}-%p.log:uptime,level,tags:filecount=2,filesize=4m"
                    }
                },
            )
        }
    }
}

// ─── Allocation gates run only in their own, uninstrumented task ───────────────────────────────────────────────
// A gate asserts the bytes a thread allocated, so anything that allocates on that thread moves it: CI's JFR recording
// (jdk.SocketRead's throttler allocates on the READING thread: ThrottlerParameters.copy via Throttler.rotateWindow, +112 B
// a round in CI 49319127710), a profiler, the coroutine probes. A gate is therefore never in jvmTest: it is a class named
// *AllocationTest / *AllocationTests, or one listed in gradle/allocation-gate-classes.txt, and it runs in `jvmAllocationTest`
// (a name the -PjfrEvidence block below leaves alone, as every task named *Allocation*), in a JVM no other test class profiled.
// :http3 and :quic-quiche keep their own tasks (http3AllocationTest, coreAllocationTest), which take the same patterns.
// scripts/AllocationGateIsolationCheck.java (CI's `checks` step) fails a counter-reading test class that is in neither place.
val allocationGatePatterns: List<String> =
    listOf("*AllocationTest", "*AllocationTests") +
        file("gradle/allocation-gate-classes.txt")
            .readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
extra["allocationGatePatterns"] = allocationGatePatterns

// Whether [file], under the test classes directory [dir], is a class an allocation gate pattern names (a nested class counts as its outer one).
fun hasGateClass(
    dir: File,
    file: File,
    matchers: List<Regex>,
): Boolean {
    if (!file.isFile || !file.name.endsWith(".class")) return false
    val name =
        file
            .relativeTo(dir)
            .path
            .removeSuffix(".class")
            .substringBefore('$')
            .replace(File.separatorChar, '.')
    return matchers.any { it.matches(name) }
}

val modulesWithOwnAllocationTask = setOf(":http3", ":quic-quiche")
subprojects {
    afterEvaluate {
        val jvmTestTask = tasks.findByName("jvmTest") as? Test ?: return@afterEvaluate
        if (path in modulesWithOwnAllocationTask) return@afterEvaluate
        val gates =
            tasks.register<Test>("jvmAllocationTest") {
                description = "Runs the allocation gates in a JVM no JFR recording, agent or other test class touched"
                group = "verification"
                dependsOn(jvmTestTask.taskDependencies)
                testClassesDirs = jvmTestTask.testClassesDirs
                classpath = files(Callable { jvmTestTask.classpath })
                javaLauncher.set(jvmTestTask.javaLauncher)
                // jvmTest's flags and properties, but not its argument providers (JFR) nor its flight lane, loop guard (a sampler thread that
                // reads the loops' stacks every 2 ms) and coroutine probes.
                jvmArgumentProviders.add(
                    CommandLineArgumentProvider {
                        jvmTestTask.jvmArgs.orEmpty() +
                            jvmTestTask.systemProperties
                                .filterKeys {
                                    !it.startsWith("core.flight.") &&
                                        !it.startsWith("leakkit.") &&
                                        it != "core.coroutines.dump" &&
                                        it != "core.loop.guard" &&
                                        it != "kotlinx.coroutines.debug"
                                }.map { (key, value) -> "-D$key=$value" }
                    },
                )
                doFirst { environment(jvmTestTask.environment) }
                // Assertions turn on coroutine debug mode, which names each coroutine's thread per step: not the production path.
                systemProperty("kotlinx.coroutines.debug", "off")
                // Each method is compiled on the thread whose calls crossed its threshold, which waits for the code: what a gate
                // measures after a warm-up is then set by the calls made, never by how busy the host's compiler threads are.
                jvmArgs("-Xbatch")
                filter {
                    allocationGatePatterns.forEach(::includeTestsMatching)
                    isFailOnNoMatchingTests = false
                }
                testLogging {
                    events("passed", "skipped", "failed")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                }
                doNotTrackState("an allocation gate measures the run it is in; a cached result is not a measurement")
                // A module with no gate class has nothing to run: skip it instead of starting a JVM that scans every test class
                // (on a JDK 17 launcher that scan fails outright on a module whose test classpath carries Java 21 or 25 classes).
                val gateMatchers = allocationGatePatterns.map { Regex(it.split("*").joinToString(".*") { part -> Regex.escape(part) }) }
                onlyIf("the module has an allocation gate class") {
                    testClassesDirs.files.any { dir -> dir.isDirectory && dir.walkTopDown().any { hasGateClass(dir, it, gateMatchers) } }
                }
            }
        jvmTestTask.filter {
            allocationGatePatterns.forEach(::excludeTestsMatching)
            isFailOnNoMatchingTests = false
        }
        jvmTestTask.finalizedBy(gates)
    }
}

// Evidence for later performance analysis, opt-in with `-PjfrEvidence` (CI's JVM test lanes pass it; local runs do not):
// every test JVM records with Java Flight Recorder's DEFAULT profile (settings=default, not profile: low overhead) and
// writes one file per fork, build/jvm-logs/jfr-<task>/hotspot-pid-<pid>-id-<n>-<time>.jfr, when it exits (a directory as the
// filename: JDK 17 leaves `%p` in a file name as it is, so the lane on a JDK 17 launcher kept one file named `jfr-<task>-%p.jfr`). Open with `jfr print --events
// jdk.ExecutionSample <file>` or JDK Mission Control (TESTING_STRATEGY.md, "CI performance evidence").
// Left out, on purpose: lincheckTest (Lincheck fails open under another JVM agent), every allocation gate task, any
// task named *Allocation* (coreAllocationTest, jvmAllocationC1Test, http3AllocationTest: they assert exact bytes in a JVM that must stay as production runs it),
// timingSensitiveTest (its timings are the assertion) jvmSimTest and handshakeSweepTest (seeded runs, not a lane's evidence).
// maxsize bounds the repository kept in memory-mapped chunks, so one long-lived fork cannot write an unbounded file.
val jfrEvidence = providers.gradleProperty("jfrEvidence").isPresent

// `-PoomEvidence` (implied by -PjfrEvidence) alone: a lane that must stay untraced still keeps the heap of a JVM that ran
// out of it, and the JVM exits at once, where it would collect garbage until the lane's time is up.
val oomEvidence = jfrEvidence || providers.gradleProperty("oomEvidence").isPresent
val jfrEvidenceExcluded =
    setOf(
        "lincheckTest",
        "timingSensitiveTest",
        "jvmSimTest",
        "handshakeSweepTest",
        "releaseMeasureTest",
        "networkWalkTest",
        "ordersDeepTest",
    )
if (oomEvidence) {
    allprojects {
        tasks.withType<Test>().configureEach {
            if (name in jfrEvidenceExcluded || name.contains("Allocation")) return@configureEach
            val logs = layout.buildDirectory.dir("jvm-logs")
            val worker = this
            val task = name
            doFirst {
                logs.get().asFile.mkdirs()
                logs
                    .get()
                    .dir("jfr-$task")
                    .asFile
                    .mkdirs()
            }
            jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    val dir =
                        worker.workingDir
                            .toPath()
                            .relativize(logs.get().asFile.toPath())
                            .toString()
                            .replace('\\', '/')
                    // The recorder's chunks go to the uploaded directory as they are written, so a killed JVM leaves them.
                    val recorder =
                        if (jfrEvidence) {
                            listOf(
                                "-XX:StartFlightRecording=filename=$dir/jfr-$task,settings=default,dumponexit=true,maxsize=64m",
                                "-XX:FlightRecorderOptions=repository=$dir/jfr-chunks",
                            )
                        } else {
                            emptyList()
                        }
                    recorder +
                        listOf(
                            "-XX:+HeapDumpOnOutOfMemoryError",
                            "-XX:HeapDumpPath=$dir",
                            "-XX:HeapDumpGzipLevel=1",
                            "-XX:+ExitOnOutOfMemoryError",
                        )
                },
            )
        }
    }
}

// CI's Windows test lanes start every test JVM with the native abort() reporter agent (.ci/native-abort-agent, built by
// .github/scripts/native-abort-agent.sh): `-PtestJvmAgent=<jar>`. A report goes to stderr and the worker's
// build/jvm-logs, which the lanes upload. Unset, nothing changes.
providers.gradleProperty("testJvmAgent").orNull?.let { agent ->
    allprojects {
        tasks.withType<Test>().configureEach {
            jvmArgs("-javaagent:$agent=build/jvm-logs", "--enable-native-access=ALL-UNNAMED")
        }
    }
}

// A test a lane's last red left unexplained gets the heavy capture on the lane's next run (.github/actions/
// capture-escalation sets CORE_CAPTURE_HEAVY to its ids; testkit's TestFlights reads them).
val captureHeavy = providers.environmentVariable("CORE_CAPTURE_HEAVY").orElse("")
allprojects {
    tasks.withType<Test>().configureEach { systemProperty("core.capture.heavy", captureHeavy.get()) }
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
        environment("CORE_CAPTURE_HEAVY", captureHeavy.get())
    }
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
        environment("SIMCTL_CHILD_CORE_CAPTURE_HEAVY", captureHeavy.get())
    }
}

// ─── Native test exit capture ──────────────────────────────────────────────────────────────────
//
// Gradle starts a Kotlin/Native test binary itself and, when it dies, says only "Test running process exited
// unexpectedly": no status, no signal, no memory figures (alpha09 run 50571990979, :tcp:linuxX64Test). Every
// KotlinNativeHostTest task (a host binary: macOS, Linux) runs its binary through .github/scripts/native-test-launcher.sh, which records the exit
// status and terminating signal, the cgroup oom_kill counter, a per-second memory log and, on a signal death,
// the kernel's OOM lines and the binary. Evidence lands in <module>/build/test-results/native-exit/<task>/, which
// every CI failure upload of **/build/test-results/ already carries. Build code only; the binary under test and
// every published artifact are untouched. Simulator tests (KotlinNativeSimulatorTest) are left alone: simctl spawn runs
// the binary inside the simulator, where neither the stub nor bash exists; their evidence is apple-failure-capture's.
// Off with -PnativeExitCapture=false (and on Windows hosts, which have no sh).
val nativeExitCapture =
    providers
        .gradleProperty("nativeExitCapture")
        .map { it != "false" }
        .getOrElse(true)
val nativeTestLauncher =
    rootProject.layout.projectDirectory
        .file(".github/scripts/native-test-launcher.sh")
        .asFile
val nativeExitHostHasSh = !System.getProperty("os.name").startsWith("Windows")
if (nativeExitCapture && nativeTestLauncher.isFile && nativeExitHostHasSh) {
    allprojects {
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeHostTest>().configureEach {
            val taskName = name
            val evidence = layout.buildDirectory.dir("test-results/native-exit/$taskName")
            val stub = layout.buildDirectory.file("native-exit-launchers/$taskName.sh")
            doFirst {
                check(this !is org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest) {
                    "the native exit launcher must never wrap a simulator test (simctl spawn has no host sh/bash): $path"
                }
                val real = executable
                val stubFile = stub.get().asFile
                if (real.canonicalPath != stubFile.canonicalPath) {
                    fun quoted(text: String) = "'" + text.replace("'", "'\\''") + "'"
                    stubFile.parentFile.mkdirs()
                    stubFile.writeText(
                        "#!/bin/sh\nexec ${quoted(nativeTestLauncher.absolutePath)} ${quoted(evidence.get().asFile.absolutePath)} " +
                            "${quoted(taskName)} ${quoted(real.absolutePath)} \"\$@\"\n",
                    )
                    stubFile.setExecutable(true)
                    executable(stubFile)
                    for (key in listOf("NATIVE_CRASH_DIR", "NATIVE_CRASH")) {
                        System.getenv(key)?.let { environment(key, it) }
                    }
                }
            }
        }
    }
}

// ─── Built on JDK 25, run on JDK 17+ ───────────────────────────────────────────────────────────
//
// Every module compiles with the JDK 25 toolchain, but published bytecode stays where consumers are: Java 17
// for the base classes, Java 21 for the multi-release FFM tier (META-INF/versions/21). jvmTarget stamps only
// the class-file version, so each production JVM compilation also compiles against its target's API
// (-Xjdk-release): a JDK 22+ call, or a JDK 21 preview FFM name renamed since (#287), fails to compile here
// instead of failing on a consumer's JVM.
//
// String templates compile to StringBuilder calls (-Xstring-concat=inline), not to invokedynamic: R8 in class-file
// mode (9.1 to 9.7 measured) drops a class that only an invokedynamic concatenation's descriptor still names, and
// the shrunk app then dies on a NoClassDefFoundError while verifying the caller. :benchmark-jvm:shrunkConsumerProbe
// runs such an app.
allprojects {
    tasks
        .withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>()
        .matching { it.name in setOf("compileKotlinJvm", "compileJava21KotlinJvm", "compileKotlin") }
        .configureEach {
            compilerOptions.freeCompilerArgs.addAll(compilerOptions.jvmTarget.map { listOf("-Xjdk-release=${it.target}") })
            compilerOptions.freeCompilerArgs.add("-Xstring-concat=inline")
        }
}

// Kotlin 2.5 wraps the continuation of every tail-call suspend function (one with no state machine of its own) in an
// async-stack-trace entry for debuggers: an Object[] of its spilled variables, boxed, on every call. The call is an
// identity at run time, but the array and the boxes are allocated whenever the JIT leaves them (a read that parks cost
// 130 B more a call than on 2.4). Every JVM compilation, Android variants included, opts out; a debugger loses a frame
// on a tail-call function, which the flight recordings never used.
allprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.freeCompilerArgs.add("-XXLanguage:-WrapContinuationForTailCallFunctions")
    }
}

// ─── Who may switch the check of a server's certificate off ────────────────────────────────────
//
// `@InsecureTlsApi` marks it, and here is the one place where whole compilations opt in: the tests of every module that sees the marker, and
// the modules that are nothing but tests, benchmarks or probes. Production code opts in at the one function that has to handle the case
// (scripts/InsecureTlsCheck.java holds the list of them, and that no other build file says it).
val insecureTlsInTests =
    setOf(
        "socket",
        "tcp",
        "tcp-testkit",
        "transport-network",
        "quic",
        "quic-quiche",
        "http",
        "http3",
        "http-tunnel",
        "http-json",
        "http-testkit",
        "webtransport",
        "webtransport-testkit",
    )
val insecureTlsEverywhere =
    setOf("testsuite", "http-okhttp", "ios-probe", "quic-quiche-diag", "quic-quiche-testfixture") +
        setOf("benchmark-jvm", "benchmark-native", "benchmark-soak", "benchmark-android", "benchmark-android-app")
allprojects {
    if (name !in insecureTlsInTests && name !in insecureTlsEverywhere) return@allprojects
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
        if (this@allprojects.name in insecureTlsEverywhere || name.contains("test", ignoreCase = true)) {
            compilerOptions.optIn.add("com.ditchoom.transport.tls.InsecureTlsApi")
        }
    }
}

// ─── A dropped answer does not compile in what we publish ──────────────────────────────────────
//
// Kotlin's return-value checker warns where a call's answer is dropped: a write, a close, an end, an Outcome, the old value of an atomic
// (every function of ours marked @MustUseReturnValues and every one the standard library marks). In the production compilations of a
// published module that is an ERROR (RETURN_VALUE_NOT_USED): a failure nobody reads must not compile. A drop on purpose says so, with its
// reason beside it: `val _ = call()` (its file takes the ktlint suppression that the others carry), `.let { }` for the old value of an
// atomic that nobody needs, `@IgnorableReturnValue` on a function whose answer is optional for every caller. Tests drop answers freely.
//
// [answersStillDropped] names a module in which work not yet in still changes files that drop one, with its reason; it is empty now, and
// a module goes on it only while such work is open (the compiler then names every place that is left).
val answersStillDropped = mapOf<String, String>()
val publishedArtifacts =
    file("socket-bom/published-artifacts.txt")
        .readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()
allprojects {
    val ownsArtifact = this == rootProject || file("gradle.properties").exists()
    val artifact = (if (ownsArtifact) findProperty("artifactName")?.toString() else null) ?: name
    // The test kits and the suites of the harness are test code that ships: they drop answers as tests do.
    val testSupport = artifact == "testsuite" || artifact == "testkit" || artifact.endsWith("-testkit")
    if (artifact in publishedArtifacts && artifact !in answersStillDropped && !testSupport) {
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
            if (!name.contains("test", ignoreCase = true)) {
                // The second is the same drop through a lambda whose type says Unit (`{ it.close() }` for a `suspend (T) -> Unit`).
                compilerOptions.freeCompilerArgs.addAll(
                    "-Xwarning-level=RETURN_VALUE_NOT_USED:error",
                    "-Xwarning-level=RETURN_VALUE_NOT_USED_COERCION:error",
                )
            }
        }
    }
}

// ─── -PjvmTestLauncher=<n>: every module's jvmTest runs on a JDK <n> launcher ──────────────────
//
// The build, the toolchain and the default test launcher are JDK 25; only the forked test worker moves.
// CI uses it to keep the suites running on the JDKs consumers are still on (21, and 17 for the JNI base).
//
// ONE owner of the property. :quic-quiche's Test task is the one exception to the launcher
// assignment: its own build script already assigns the launcher, and additionally strips
// `--enable-native-access` below 21 and refuses the FFM backend below 21, so a second assignment
// here would be two owners racing on `javaLauncher`. It still gets the two checks below.
//
// Two proofs that the property took effect, because a launcher that silently stayed on 21 would
// leave a green lane that ran nothing on 25:
//  - at execution, the task fails unless the launcher Gradle resolved for it IS the requested one;
//  - the worker is told which Java feature release Gradle resolved (`socket.test.expectedJavaFeature`,
//    asserted from inside the JVM by JvmQuicheBackendIdentityTest), and the log names the launcher.
allprojects {
    val requestedLauncher =
        providers.gradleProperty("jvmTestLauncher").orNull?.let {
            it.toIntOrNull() ?: error("-PjvmTestLauncher must be a JDK feature release such as 17 or 25, got '$it'")
        }
    tasks
        .withType<org.gradle.api.tasks.testing.Test>()
        // The allocation gates take jvmTest's launcher (a Provider), so they log and check it the same way: a CI step that runs
        // only them on a 17 launcher can then show every gate task ran there.
        .matching { it.name in setOf("jvmTest", "jvmAllocationTest", "http3AllocationTest", "quickTest") }
        .configureEach {
            if (requestedLauncher != null && project.path != ":quic-quiche" && name == "jvmTest") {
                javaLauncher.set(
                    project.extensions.getByType<JavaToolchainService>().launcherFor {
                        languageVersion.set(JavaLanguageVersion.of(requestedLauncher))
                    },
                )
            }
            jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    listOfNotNull(
                        javaLauncher.orNull?.let { "-Dsocket.test.expectedJavaFeature=${it.metadata.languageVersion.asInt()}" },
                    )
                },
            )
            doFirst {
                val launcher = javaLauncher.orNull
                if (launcher == null) {
                    check(requestedLauncher == null) {
                        "$path was asked for a JDK $requestedLauncher launcher (-PjvmTestLauncher) but has none"
                    }
                    return@doFirst
                }
                val metadata = launcher.metadata
                logger.lifecycle(
                    "TEST LAUNCHER $path: JDK ${metadata.jvmVersion} (${metadata.vendor}) at ${metadata.installationPath}",
                )
                if (requestedLauncher != null) {
                    check(metadata.languageVersion.asInt() == requestedLauncher) {
                        "$path was asked for a JDK $requestedLauncher launcher (-PjvmTestLauncher) but would run on " +
                            "JDK ${metadata.languageVersion.asInt()} at ${metadata.installationPath}"
                    }
                }
            }
        }
}

// ─── KSP: one analysis at a time per build ───────────────────────────────────
//
// KSP2 runs inside the Gradle daemon, and every KSP task in a build runs on the SAME Analysis API
// classloader: the KSP plugin's IsolatedClassLoaderCache is keyed by the symbol-processing-aa
// classpath, which is one set of jars for every module. Overlapping KSP tasks therefore share the
// IntelliJ application environment that classloader holds, and when one of them finishes and
// disposes its session, a sibling still mid-analysis can lose its resolution: every reference
// unresolved, the Kotlin stdlib and the JDK included (`listOf`, `Test`, `assertEquals`,
// `DatagramChannel`), and ProtocolMessageProcessor reports "Cannot resolve
// com.ditchoom.buffer.codec.Payload — buffer-codec must be on the classpath". buffer-codec IS on that
// classpath (an `api` dependency of :quic-quiche's main source set); nothing resolved at all.
//
// Seen as ~14,000 such errors from :quic-quiche:kspDebugUnitTestKotlinAndroid in the K/N ktlint
// lane (runs 42303021364, 42345536285, 42387874081). In all three its first error lands 3-5 s after
// its sibling kspDebugAndroidTestKotlinAndroid finishes. Those two and kspTestKotlinJvm all run the
// codec processor over the shared commonJvmTest protocol and become ready at the same moment, so they
// start together; the unit-test one analyses the most sources and is the one still running. ktlintCheck
// executes them at all because the ktlint tasks consume each source set's srcDirs, KSP's output dir
// among them. Not specific to Android or to ktlint: locally, re-running the three tasks together failed
// kspTestKotlinJvm the same way (rarely: once in ~55 builds).
//
// So KSP tasks take a single-slot build service and never overlap. Each is seconds long, and every
// other kind of task keeps running in parallel around them. Matched by class name: the KSP plugin is
// not on the root build script's classpath.
abstract class KspAnalysisSlot : BuildService<BuildServiceParameters.None>

val kspAnalysisSlot =
    gradle.sharedServices.registerIfAbsent("kspAnalysisSlot", KspAnalysisSlot::class) {
        maxParallelUsages.set(1)
    }

allprojects {
    tasks.configureEach {
        if (javaClass.name.startsWith("com.google.devtools.ksp.gradle.KspAATask")) {
            usesService(kspAnalysisSlot)
        }
    }
}

// ─── Apple simulator test lanes: env vars need the SIMCTL_CHILD_ prefix ───────
//
// `simctl spawn` does NOT pass the ambient environment to the process it launches: only variables
// named `SIMCTL_CHILD_<NAME>` reach the child, with the prefix stripped. KGP launches every simulator
// test binary that way, so a variable exported by a CI step arrives at a JVM or host-K/N test worker
// and vanishes on the way into a simulator .kexe. Measured on iosSimulatorArm64Test, same shell:
// `SOCKET_REQUIRE_ALL_TESTS=1` → the test binary reads null; `SIMCTL_CHILD_SOCKET_REQUIRE_ALL_TESTS=1`
// → it reads 1.
//
// This is why the simulator lanes cannot simply set SOCKET_REQUIRE_ALL_TESTS the way the eight clean
// lanes do — the gate would be silently unreachable, which is the false green the gate exists to
// remove. It is also, retroactively, why the QUIC_SIM_BOOTED wiring the old docstrings described
// could not have worked even if the Gradle property they named had ever existed.
//
// Read from the CLIENT environment via the provider API (the daemon may predate the value) and
// forward every variable the test binaries actually read.
//
// QUIC_TEST_TIME_SCALE was deliberately held back when this list was introduced — forwarding it
// triples every `.scaled` budget inside the simulator suites for the first time, and that is a timing
// change to lanes that were passing, so it was left for its own commit. This is that commit.
//
// What made it urgent: the simulator lanes were not merely un-scaled, they were scaled WRONG in the
// direction that manufactures failures. build-apple.yaml sets QUIC_TEST_TIME_SCALE=3 workflow-wide
// because a loaded runner needs proportionally more wall-clock; the simulator lanes silently ran at
// scale 1, i.e. **a third of the budget every other lane gets**, on the slowest hardware in the
// matrix. Measured on PR #430's iosSimulatorArm64 lane, with the workflow env showing
// `QUIC_TEST_TIME_SCALE: 3`: both migration transfer tests failed with
// `TimeoutCancellationException: Timed out waiting for 10000 ms` — 10s, not the intended 30s — while
// the macOS-ARM64 lane, which is not a simulator and does receive the variable, timed out at
// `30000 ms`. Same suite, same commit, budgets 3x apart, and the two tests took turns failing between
// runs, which is what a budget sitting on the edge looks like rather than a defect in either test.
//
// So this is not "make the simulator lanes more tolerant". It is making them agree with the eight
// lanes that already read the variable, and it removes a standing source of false red that was being
// investigated as a QUIC bug.
val simulatorForwardedEnv = listOf("SOCKET_REQUIRE_ALL_TESTS", "QUIC_SIM_BOOTED", "QUIC_TEST_TIME_SCALE")

allprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
        for (name in simulatorForwardedEnv) {
            providers.environmentVariable(name).orNull?.let { environment("SIMCTL_CHILD_$name", it) }
        }

        // ─── The module's testcerts/, by absolute path (issue #359) ───────────────────────────
        //
        // `simctl spawn --standalone` does not inherit the caller's working directory: it starts the
        // binary in the device's own data container. Measured, iPhone 17 Pro simulator:
        //
        //   $ xcrun simctl spawn --standalone <UDID> /bin/pwd
        //   /Users/<user>/Library/Developer/CoreSimulator/Devices/<UDID>/data
        //
        // Nothing named testcerts/ exists there, so the cwd-relative probe in every native suite
        // resolves nothing and the loopback servers cannot bind. 93 test invocations across the
        // three simulator lanes skipped for exactly this, and before #357 every one reported PASS.
        //
        // This works because a simulator is not a VM — it runs on the host kernel and reads host
        // paths. Also measured, not assumed: `simctl spawn --standalone <UDID> /bin/cat` printed the
        // committed PEM from the repo checkout. So export the real path rather than trying to copy
        // fixtures into the sandbox, which would need a per-target staging step and could go stale.
        //
        // Set unconditionally, including for modules with no testcerts/: the Kotlin side probes for
        // the pair and falls through, and a configuration-time isDirectory() check would be wrong
        // for any module whose certs are generated by a later task (quic mints one).
        // projectDir is read at configuration time, so this stays configuration-cache safe.
        environment("SIMCTL_CHILD_SOCKET_TESTCERTS_DIR", projectDir.resolve("testcerts").absolutePath)

        // Booted iOS simulator: `simctl spawn --standalone` runs outside launchd_sim, where QUIC's
        // network daemons are unreachable. A lane that exports IOS_SIMULATOR_BOOTED_UDID runs the iOS
        // tests inside that booted device instead and tells the suites so through QUIC_SIM_BOOTED.
        val bootedUdid = providers.environmentVariable("IOS_SIMULATOR_BOOTED_UDID").orNull
        if (bootedUdid != null && name.startsWith("iosSimulator")) {
            device.set(bootedUdid)
            standalone.set(false)
            environment("SIMCTL_CHILD_QUIC_SIM_BOOTED", "1")
        }
    }
}

// ─── The test time scale, into the instrumented process ───────────────────────────────────
//
// The Android analog of the simulator forwarding above (#291). An instrumented test process is forked from zygote and
// inherits the device's environment, so a QUIC_TEST_TIME_SCALE set beside the build never reaches it. Every Android
// library's runner is handed the host's value as the instrumentation argument of the variable's name, which testkit's
// testTimeScale() reads first, whatever started the run (the emulator script, androidHarness, a bare connectedCheck).
// Unset on the host, the runner is handed 1, the scale an unset variable means, so InstrumentedTimeScaleTests can
// require the argument: a run that was never handed it fails instead of passing at scale 1.
val instrumentedTimeScale = providers.environmentVariable("QUIC_TEST_TIME_SCALE").orElse("1")
allprojects {
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            defaultConfig.testInstrumentationRunnerArguments["QUIC_TEST_TIME_SCALE"] = instrumentedTimeScale.get()
        }
    }
}

// ─── the compileSdk an app needs to use a published AAR ──────────────────────────────────
//
// AGP writes `minCompileSdk` into every AAR (META-INF/com/android/build/gradle/aar-metadata.properties) and an app whose compileSdk
// is lower cannot use the AAR at all. Left alone it is the library's own compileSdk (37): no app on 36 could use us. It is the floor
// of what we really need instead: the largest minCompileSdk of the AARs we depend on (androidx.startup 1.2.0: 34; buffer
// 7.0.0-alpha11: 36), and nothing we expose needs an API above it (no public signature, constant or resource of API 35 or higher).
// One value for every module; `.ci/android-minsdk-consumer` compiles against exactly it, and `checkPublishedAarMetadata` fails when a
// published AAR says anything else. compileSdk stays 37 for the library's own compilation.
val minCompileSdkOfApps = 36
allprojects {
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            defaultConfig.aarMetadata.minCompileSdk = minCompileSdkOfApps
        }
    }
}

// ─── commonTest on a device (ART), not only on the host JVM ──────────────────────────────
//
// An Android library's androidUnitTest runs commonTest on the host JVM against android.jar stubs, never on ART. The
// instrumented variant shares the unit-test variant's source-set tree (`test`), so the same commonTest (and every
// source set under it) is also compiled into the device test APK and run by connectedAndroidTest. One convention for
// every module that has an Android target; the runner and its dependencies come with it, so a module adds nothing.
allprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinAndroidTarget>().configureEach {
                instrumentedTestVariant.sourceSetTree.set(org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetTree.test)
            }
            sourceSets.matching { it.name == "androidInstrumentedTest" }.configureEach {
                dependencies {
                    implementation("androidx.test:runner:1.7.0")
                    implementation("androidx.test.ext:junit:1.3.0")
                    // kotlin.test's JUnit 4 binding, the one androidUnitTest already runs on; a commonTest that
                    // declares only kotlin("test") has no runner on a device without it.
                    implementation(kotlin("test-junit"))
                }
            }

            // commonJvmTest (the JVM-and-Android share of a module's tests) is what androidUnitTest already builds on; a
            // module that has one reaches the device through the same edge, whichever of the two sets is declared first.
            fun reachCommonJvmTest() {
                val device = sourceSets.findByName("androidInstrumentedTest")
                val shared = sourceSets.findByName("commonJvmTest")
                if (device != null && shared != null && shared !in device.dependsOn) device.dependsOn(shared)
            }
            sourceSets.whenObjectAdded { reachCommonJvmTest() }
        }
    }
    pluginManager.withPlugin("com.android.library") {
        // The unit tests run on the host JDK with the buffer library's Android flavour, which reads a direct buffer's address
        // through the reflective `java.nio.Buffer.address` (ART permits it, a JDK 17+ launcher does not without this).
        tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
            jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
        }
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            if (defaultConfig.testInstrumentationRunner == null) {
                defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
        }
    }
}

// ─── Flight recordings of failed QUIC tests ───────────────────────────────────────────────
//
// A recorded body that runs past `core.flight.stall` seconds (180 by default) writes the same evidence while it still
// runs, named `<method>.stalled.*`, under the `core.coroutines.dump` switch.
//
// A failed recorded test (testkit's recordedTest / recordedBlocking) writes the flight recording of each
// connection it touched under its module's build/core-flight, which every CI lane uploads on failure
// (`**/build/core-flight/`), and appends a line naming them to build/core-flight/manifest.jsonl. The test process is
// told the directory, the repository root (the manifest's paths are relative to it) and its lane (`$GITHUB_JOB:<task>`):
// a JVM or Android host test through system properties, a host Kotlin/Native test through the environment, and a
// simulator test through the same variables passed as SIMCTL_CHILD_.
val flightJob = providers.environmentVariable("GITHUB_JOB").orElse("local")
// jvmAllocationC1Test is the same gates with C2 off: it runs with no ring, no probes and no coroutine debug mode, as jvmAllocationTest
// does (with them on, kotlinx.coroutines' CoroutineId renamed the thread on every resume: ~88 B per echo on :tcp's loop thread).
val gatesOnWindows: Boolean =
    org.gradle.internal.os.OperatingSystem
        .current()
        .isWindows
val probeFreeTasks =
    setOf(
        "coreAllocationTest",
        "timingSensitiveTest",
        "http3AllocationTest",
        "jvmAllocationTest",
        "jvmAllocationC1Test",
        "jvmAllocationNarrowCacheTest",
        // Measures what a connection retains: no coroutine debug registry, flight ring or loop guard on the path.
        "retainedMemoryTest",
    )

// A gate that starts with the leak kit on counts the kit's bookkeeping with the code's (HTTP/3's C1 gate did on CI: 328 B a request, and
// 280 B more on some runs, in one half and not in the other). A gate takes jvmTest's properties by copying them, so what it must not take is checked
// where it ends up: the arguments of every gate this build is about to run, before anything runs.
val gatesWithoutLeakKit = probeFreeTasks + "http3AllocationC1Test"
gradle.taskGraph.whenReady {
    allTasks.filterIsInstance<Test>().filter { it.name in gatesWithoutLeakKit }.forEach { gate ->
        val kit = gate.allJvmArgs.filter { it.startsWith("-Dleakkit.") }
        if (kit.isNotEmpty()) {
            throw GradleException(
                "${gate.path} measures and would run with the leak kit on ($kit): leave leakkit.* out of the properties it takes from jvmTest",
            )
        }
    }
}

/**
 * Starts the JVM [java] with [arguments] and nothing to run (`-version`). A JVM that cannot start runs no gate, and Gradle's word for it is
 * only "finished with non-zero exit value 1", once for each test class: 6,664 times in the 78 minutes of CI run 51211728496.
 * Left out are the arguments that name files of the test run (logs, agents), which are not there yet, and system properties.
 */
fun startsGateJvm(
    gate: String,
    java: String,
    arguments: List<String>,
    workingDir: File,
) {
    val ofTheRun = listOf("-D", "-Xlog", "-XX:ErrorFile", "-XX:HeapDumpPath", "-XX:LogFile", "-javaagent", "-agentpath", "-agentlib")
    val started = arguments.filter { argument -> ofTheRun.none { argument.startsWith(it) } }
    val run = ProcessBuilder(listOf(java) + started + "-version").directory(workingDir).redirectErrorStream(true).start()
    val said = run.inputStream.bufferedReader().readText()
    if (run.waitFor() != 0) {
        throw GradleException("$gate: no gate can run, its JVM does not start: $java ${started.joinToString(" ")}\n$said")
    }
}

// -PcoroutineDump=off runs every test task without the probes, to time a suite with and without them.
val coroutineDump = providers.gradleProperty("coroutineDump").getOrElse("on")
allprojects {
    fun flightSettings(task: Task) =
        mapOf(
            "dir" to
                layout.buildDirectory
                    .dir("core-flight")
                    .get()
                    .asFile.path,
            "root" to rootDir.path,
            "lane" to "${flightJob.get()}:${task.path}",
        )
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        for ((key, value) in flightSettings(this)) systemProperty("core.flight.$key", value)
        // The recordings of ended connections go to files on a writer thread as they end, except where a timing or allocation
        // gate (or a Lincheck model) must see the production path: there they stay in memory, within the same limit.
        if (name in probeFreeTasks || name == "lincheckTest" || name == "mainThreadSafetyTest") {
            systemProperty("core.flight.spill", "off")
            // No failure ring either (testkit's FailureBundles): the facts it keeps are allocation on the path being measured.
            systemProperty("core.flight.ring", "off")
            // The JDK's selector boxes each ready descriptor (Integer.valueOf, 16 B) and an Integer is cached only up to 127. A test JVM
            // that already holds more than 127 descriptors (jars, earlier tests' sockets not yet closed: more of them under load) hands
            // its loop thread a fresh box on every event, so an exact-zero gate would measure the host's load and not our code. A cache
            // that covers every descriptor a test JVM holds (65,536) makes the selector allocate nothing, on every host and at any load.
            // A Windows handle is four times its place in the process's table: 16,000 open at once, and the next socket's handle is past
            // 65,536 and boxed again (measured: 0 B a wake at handle 1272, 16 B at 65,540; 0 B at both with the wider cache, 20 MB).
            // The cache is made before the JVM is up, in the young generation, and no collection can run by then: 20 MB does not fit the
            // one a 16 GB host gives JDK 21 (12 MB of its 256 MB first heap), and the JVM ends at its start. So it is given the room.
            if (name in probeFreeTasks && name != "jvmAllocationNarrowCacheTest") {
                if (gatesOnWindows) {
                    jvmArgs("-XX:AutoBoxCacheMax=1048576", "-XX:NewSize=64m")
                } else {
                    jvmArgs("-XX:AutoBoxCacheMax=65536")
                }
            }
            if (name in probeFreeTasks) {
                doFirst("its JVM starts") {
                    val gate = this as org.gradle.api.tasks.testing.Test
                    val launcher = gate.javaLauncher.get()
                    startsGateJvm(gate.path, launcher.executablePath.asFile.path, gate.allJvmArgs, gate.workingDir)
                }
            }
            // Assertions turn coroutine debug mode on, which renames the resuming thread per step: not the production path.
            systemProperty("kotlinx.coroutines.debug", "off")
        }
        // A failed recorded test dumps every coroutine (DebugProbes, which allocates per coroutine) and the JVM names
        // threads after their coroutine. The allocation and timing gates stay off both: they measure the production path.
        // A loop's thread found blocked (a sleep, a latch, runBlocking, a contended monitor) fails the recorded test that ran it, with
        // the loop's name and stack. Off where a timing or allocation gate measures the production path, and under Lincheck.
        if (name !in probeFreeTasks && name != "lincheckTest") systemProperty("core.loop.guard", "on")
        if (name !in probeFreeTasks && coroutineDump != "off") {
            systemProperty("core.coroutines.dump", "on")
            systemProperty("kotlinx.coroutines.debug", "on")
        }
    }
    // `gateJvmsStart`: the JVM of every gate task starts with that task's arguments, in seconds and with nothing compiled, on the JDK the
    // task runs on, or on each of -PgateJvmsStartOn=<n>[,<n>] (a lane has the gates of its own JDK only). CI runs it early on every OS.
    val starting = tasks.withType<org.gradle.api.tasks.testing.Test>().matching { it.name in probeFreeTasks }
    val onVersions =
        providers
            .gradleProperty("gateJvmsStartOn")
            .orNull
            ?.split(",")
            .orEmpty()
    tasks.register("gateJvmsStart") {
        group = "verification"
        description = "Starts the JVM of every allocation and timing gate with that gate's arguments"
        val toolchains = project.extensions.findByType<JavaToolchainService>()
        val jvms =
            starting.flatMap { gate ->
                val asked =
                    onVersions.map { version ->
                        checkNotNull(toolchains) { "$path: no Java toolchains to find JDK $version with" }
                            .launcherFor { languageVersion.set(JavaLanguageVersion.of(version.trim())) }
                            .get()
                    }
                asked.ifEmpty { listOf(gate.javaLauncher.get()) }.map { jdk ->
                    val java = jdk.executablePath.asFile.path
                    { startsGateJvm("${gate.path} on JDK ${jdk.metadata.languageVersion}", java, gate.allJvmArgs, gate.workingDir) }
                }
            }
        doLast {
            jvms.forEach { it() }
            if (jvms.isNotEmpty()) logger.lifecycle("$path: ${jvms.size} gate JVMs start")
        }
    }
    // An instrumented test process inherits the device's environment, so the resume trail's switch reaches it as an
    // instrumentation argument. No benchmark module runs a recorded body, so none of their timings carry the trail.
    pluginManager.withPlugin("com.android.library") {
        if (coroutineDump != "off") {
            extensions.configure<com.android.build.api.dsl.LibraryExtension> {
                defaultConfig.testInstrumentationRunnerArguments["core.coroutines.dump"] = "on"
            }
        }
    }
    // A native test's stall watch runs under the same switch, read from the environment.
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
        for ((key, value) in flightSettings(this)) environment("CORE_FLIGHT_${key.uppercase()}", value)
        if (coroutineDump != "off") environment("CORE_COROUTINES_DUMP", "on")
    }
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
        for ((key, value) in flightSettings(this)) environment("SIMCTL_CHILD_CORE_FLIGHT_${key.uppercase()}", value)
        if (coroutineDump != "off") environment("SIMCTL_CHILD_CORE_COROUTINES_DUMP", "on")
    }
}

// Pin JVM tests to a single sequential fork: the suites share process-wide state (the owned loops and read pools,
// system properties some tests set and restore), which only a single fork running tests sequentially keeps isolated.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    maxParallelForks = 1
    setForkEvery(0L)
}

// ─── harnessUp / harnessDown ──────────────────────────────────────────
// Both tolerant: missing Docker, Windows host, or HARNESS_DISABLED=true
// → silent no-op. Tests then short-circuit at runtime via
// isHarnessAvailable() and the suite stays green.

fun runHarnessCmd(args: List<String>): Int {
    if (System.getenv("HARNESS_DISABLED")?.lowercase() == "true") {
        logger.lifecycle("harness: HARNESS_DISABLED=true — skipping `${args.joinToString(" ")}`")
        return 0
    }
    if (org.gradle.internal.os.OperatingSystem
            .current()
            .isWindows
    ) {
        logger.lifecycle(
            "harness: Windows host — skipping `${args.joinToString(" ")}`; " +
                "run on Linux/macOS (or WSL) for harness coverage",
        )
        return 0
    }
    return try {
        val proc =
            ProcessBuilder(args)
                .directory(harnessDir.asFile)
                .redirectErrorStream(true)
                .start()
        // A pull stalled on a dead connection must not hold every test that wants the harness: past the limit the command is
        // ended and the stack counts as not up, so those tests skip as they do when Docker is missing.
        val reader = Thread { proc.inputStream.bufferedReader().forEachLine { logger.lifecycle("harness: $it") } }
        reader.isDaemon = true
        reader.start()
        if (proc.waitFor(15, TimeUnit.MINUTES)) {
            reader.join()
            proc.exitValue()
        } else {
            logger.lifecycle("harness: `${args.joinToString(" ")}` gave no answer in 15 minutes; ended — tests will skip harness scenarios")
            proc.descendants().forEach { it.destroyForcibly() }
            proc.destroyForcibly()
            1
        }
    } catch (e: Exception) {
        logger.lifecycle("harness: skipped — ${e.message}")
        0
    }
}

// Idempotent cert-matrix generation (TESTING_STRATEGY.md §2b). The script writes
// to test-harness/tls/certs/, which is gitignored. Runs once; subsequent calls
// short-circuit on the `.generated` marker file. Wired before `harnessUp` so
// `docker compose up` sees the cert files on the mounted volume.
val generateHarnessCerts by tasks.registering {
    group = "verification"
    description = "Generate the harness TLS cert matrix (./test-harness/tls/gen-certs.sh)."
    val script = harnessDir.file("tls/gen-certs.sh")
    val marker = harnessDir.file("tls/certs/.generated")
    inputs.file(script)
    outputs.file(marker)
    doLast {
        if (org.gradle.internal.os.OperatingSystem
                .current()
                .isWindows
        ) {
            logger.lifecycle("harness: Windows host — skipping cert generation (need bash + openssl)")
            return@doLast
        }
        try {
            val proc =
                ProcessBuilder("bash", script.asFile.absolutePath)
                    .directory(harnessDir.asFile)
                    .redirectErrorStream(true)
                    .start()
            proc.inputStream.bufferedReader().forEachLine { logger.lifecycle("harness: $it") }
            val rc = proc.waitFor()
            if (rc != 0) {
                logger.lifecycle("harness: gen-certs.sh returned $rc — TLS tests will skip via isHarnessAvailable()")
            }
        } catch (e: Exception) {
            logger.lifecycle("harness: cert generation skipped — ${e.message}")
        }
    }
}

/**
 * A `docker compose` invocation, with the prebuilt-quic-echo overlay applied on hosts that cannot build
 * that image.
 *
 * Non-Linux hosts stage the wrong natives into `quicEchoJar` (see [harnessUp]), so they take the
 * published `ghcr.io/ditchoom/socket-test-harness-quic-echo` instead. That is the image
 * `harness-consumer.yml` already uses, so it needs no token, no artifact retention window and no
 * second implementation of the quiche patch set.
 *
 * ⚠️ Both `up` and `down` must pass the same `-f` list, or compose treats them as different projects
 * and `down` leaves the stack running.
 */
fun composeArgs(vararg command: String): List<String> {
    val files =
        if (isLinux) {
            emptyList()
        } else {
            listOf("-f", "docker-compose.yml", "-f", "docker-compose.prebuilt-quic-echo.yml")
        }
    return listOf("docker", "compose") + files + command.toList()
}

val harnessUp by tasks.registering {
    group = "verification"
    description = "Start the local test harness (docker compose up --wait). No-op if docker unavailable."
    dependsOn(generateHarnessCerts)
    // Phase 4 — make sure the quic-echo image's input artefact (a fat jar of
    // QuicEchoTestServer + its test deps + Linux quiche natives) is current before
    // `docker compose up` reads it. On a Linux host that is a local build; anywhere
    // else the host's natives are the wrong ones, so it is CI's artefact — see
    // [quicEchoContext].
    // The quic-echo image's input, but ONLY where this host can produce one the container can load:
    // `quicEchoJar` stages the host's own natives and the container is Linux. Elsewhere the overlay
    // below swaps in the published image instead, so there is nothing to build and no edge to add.
    //
    // ⚠️ The branch stays INSIDE this configuration block and the subproject edge stays wrapped in
    // `tasks.named`, because both are lazy there. Hoisting either to a top-level `val` resolves the
    // subproject task eagerly, before :quic-quiche has registered it, and every build fails with
    // `Task with name 'quicEchoJar' not found` — on Linux only, so a macOS run cannot see it.
    if (isLinux) {
        dependsOn(project(":quic-quiche").tasks.named("quicEchoJar"))
    }
    // W6 — same treatment for the harness controller image's input artefact
    // (a fat jar of :testsuite's jvmMain HarnessController; see
    // test-harness/controller/Dockerfile and RFC_DETERMINISTIC_SIMULATION §7).
    dependsOn(project(":testsuite").tasks.named("controllerJar"))
    // P1 (unified-harness) — same for the udp-toxi relay image's input artefact
    // (a fat jar of :testsuite's jvmMain UdpToxiServer; see
    // test-harness/udp-toxi/Dockerfile and RFC_UNIFIED_NETWORK_TEST_HARNESS §5).
    dependsOn(project(":testsuite").tasks.named("udpToxiJar"))
    doLast {
        // --build: `up` alone never rebuilds an existing image, so a changed
        // controllerJar/quicEchoJar would silently keep serving a stale build on
        // dev machines (CI runners start imageless, so they build regardless).
        // The compose build cache makes this a no-op when the inputs are unchanged.
        val rc = runHarnessCmd(composeArgs("up", "-d", "--wait", "--build"))
        if (rc != 0) {
            logger.lifecycle(
                "harness: `docker compose up` returned $rc — tests will skip harness scenarios " +
                    "via isHarnessAvailable()",
            )
        }
    }
}

val harnessDown by tasks.registering {
    group = "verification"
    description = "Stop the local test harness (docker compose down -v). No-op if docker unavailable."
    doLast { runHarnessCmd(composeArgs("down", "-v")) }
}

// Wrap both the root module's test tasks AND :quic-quiche's matching test
// tasks with the harness lifecycle. Phase 4 adds quic-echo to the compose
// stack, so :quic-quiche:jvmTest's new QuicHarnessIntegrationTests need it
// running. The exit gate is intentionally two separate gradle invocations
// so the root and quic test tasks don't run
// concurrently — JVM+native workload contention causes the in-process QUIC
// tests' 10 s timeouts to miss on resource-constrained runners.
//
// jsNodeTest (Phase 5): Node has full socket access (`net.Socket`), so
// isHarnessAvailable() returns true when the harness is up and Node-targeted
// harness tests exercise the same conformance suites. Browser/wasmJs stays
// WEBSOCKETS_ONLY and skips via the early-return path — no
// special-case needed; on Windows CI the harnessUp task is a documented no-op
// and the tests skip cleanly through isHarnessAvailable().
//
// Every task that reaches the stack needs BOTH edges. Gradle runs a shared finalizer only after every
// task it finalizes, so `harnessDown` waits for all wired consumers — but never for an unwired one.
// Run 49444767390 (alpha06): `:tcp:testDebugUnitTest` had `harnessUp` neither as a dependency nor a
// finalizer edge; `:harnessDown` (after the wired `:tcp:jvmTest` & co.) removed the netem-blackhole
// container and its bridge network at 02:34:45, and the test's real connect at 02:34:50 got EHOSTUNREACH
// (HostUnreachable) instead of a timeout, after its once-per-process probe had cached "Blackholing"
// against the live stack. `.github/scripts/tests/harness-down-last.test.sh` pins the edges.
fun harnessConsumer(
    project: Project,
    names: Collection<String>,
    excluding: Set<String> = emptySet(),
) {
    project.tasks
        .matching { it.name in names && it.name !in excluding }
        .configureEach {
            dependsOn(harnessUp)
            finalizedBy(harnessDown)
        }
}

// jsNodeTest (Phase 5): Node has full socket access (`net.Socket`), so
// isHarnessAvailable() returns true when the harness is up and Node-targeted
// harness tests exercise the same conformance suites. Browser/wasmJs stays
// WEBSOCKETS_ONLY and skips via the early-return path.
//
// testDebugUnitTest is the same commonTest on the host JVM and is in the Linux checks-tests list
// (#501); without its own edge it could find the stack already torn down (or never up) and either
// skip every live scenario or, once a probe had cached a verdict, fail against a half-removed stack.
//
// Not :quic-quiche's jsNodeTest: there is no QUIC engine on JS, so none of its tests reaches the harness.
// :testsuite's own validation tests (NetworkHarnessTestSuite) exercise the controller + toxiproxy.
val harnessTestTasks = listOf("jvmTest", "linuxX64Test", "jsNodeTest", "testDebugUnitTest")
harnessConsumer(project(":tcp"), harnessTestTasks)
harnessConsumer(project(":quic-quiche"), harnessTestTasks, excluding = setOf("jsNodeTest"))
harnessConsumer(project(":testsuite"), harnessTestTasks)

// :testsuite ONLY: also give the macOS-native lane the harness window, so
// NetworkHarnessTests runs its live scenarios on developer Macs (Docker Desktop).
// Deliberately NOT extended to the root/:quic macos tasks: their TLS harness tests require the
// harness CA in the macOS keychain (never injected on dev machines), so a guaranteed-live harness
// would turn their skip into a guaranteed -9808 trust failure.
harnessConsumer(project(":testsuite"), listOf("macosArm64Test"))

// ── CI dependency-cache warming (issue #427) ───────────────────────────────────────────────────
//
// The `gradle-linux-` / `gradle-macos-` caches every CI job restores are written by
// native-deps-freshness.yaml's `cache-warm` jobs. What they save is shaped by what they RESOLVED,
// and their natives steps run only cargo tasks that touch almost none of the Kotlin graph.
//
// The cache KEY is a hash of the build scripts, not of the cache's contents. So every consumer job
// gets an exact key hit, logs "Cache restored successfully", and re-fetches its half of the graph
// from Maven Central COLD on every single run. That standing burst is what draws rate limiting: on
// 2026-08-20 it killed "Publish Linux targets to Maven Local" (run 32406698331, on
// `:jsNpmAggregated`) and "QUIC quiche JVM (JNI)" (run 32411168329, on :quic-quiche's test
// classpath), each with every module answering 429 at once, seconds into the build.
//
// Resolving the graph in the cache writer, before its save, is what makes the cached entry match
// what consumers actually need — so they restore something that can serve them and never call
// Central.
//
// That includes KSP's tool classpath. Each KSP task resolves `symbol-processing-aa-embeddable`,
// `symbol-processing-common-deps` and its own pinned `kotlinx-coroutines-core-jvm` through a
// DETACHED configuration, which `configurations` never lists, so it is resolved here through the
// task's `kspClasspath`. Unwarmed, every KSP run fetched those from Central (run 36266351401 died
// on a 403 for exactly those three).
//
// ⚠️ Registered PER PROJECT, and this is not a style choice. Gradle forbids resolving another
// project's configuration from a task action ("Resolution of the configuration ... was attempted
// without an exclusive lock. This is unsafe and not allowed"), so a single root task that walked
// `allprojects` resolved 313 configurations and skipped 2889 — it looked like it worked. Each
// project resolving its OWN configurations is what actually warms the cache.
allprojects {
    tasks.register("resolveProjectDependencies") {
        description = "Resolves this project's resolvable configurations, to warm the CI dependency cache."
        group = "build setup"
        notCompatibleWithConfigurationCache("resolves configurations at execution time")
        val resolvable = configurations.matching { it.isCanBeResolved }
        // Realized here, at configuration. Matched by class name: the KSP plugin is not on the root
        // build script's classpath.
        val kspTasks =
            tasks.names
                .filter { it.startsWith("ksp") }
                .map { tasks.getByName(it) }
                .filter { it.javaClass.name.startsWith("com.google.devtools.ksp.gradle.KspAATask") }
        val projectPath = path
        doLast {
            var resolved = 0
            val skipped = mutableListOf<String>()
            // Snapshot before resolving, never iterate the live container. `configurations.matching {}`
            // is a LIVE view, and resolving a configuration can register more of them — which threw
            // ConcurrentModificationException out of seven of the eleven projects here.
            resolvable.toList().forEach { configuration ->
                try {
                    configuration.resolve()
                    resolved++
                } catch (e: Exception) {
                    skipped += "${configuration.name} (${e.message?.lineSequence()?.firstOrNull()?.take(140)})"
                }
            }
            val kspJars = sortedSetOf<String>()
            kspTasks.forEach { task ->
                try {
                    val kspClasspath = task.javaClass.getMethod("getKspClasspath").invoke(task) as FileCollection
                    kspClasspath.files.mapTo(kspJars) { it.name }
                    resolved++
                } catch (e: Exception) {
                    skipped += "${task.name} KSP tool classpath (${e.message?.lineSequence()?.firstOrNull()?.take(140)})"
                }
            }
            if (kspTasks.isNotEmpty()) {
                logger.lifecycle("$projectPath: warmed the KSP tool classpath of ${kspTasks.size} task(s): ${kspJars.joinToString()}")
            }
            // LOUD about what it skipped. A configuration that cannot resolve on this host is
            // expected — Apple klibs on a Linux runner — but a warm step that silently swallowed
            // everything would report success while warming nothing, which is precisely the failure
            // this task exists to end. Warming is a convenience, so a skip must never fail the build.
            logger.lifecycle("$projectPath: warmed $resolved configuration(s), skipped ${skipped.size}")
            skipped.forEach { logger.info("  $projectPath skipped $it") }
        }
    }
}

tasks.register("resolveAllDependencies") {
    description = "Warms the whole dependency graph so the CI cache writer saves something consumers can use (#427)."
    group = "build setup"
    dependsOn(allprojects.map { "${it.path}:resolveProjectDependencies" })
}

// ── Kotlin/JS + Kotlin/Wasm yarn: never fetched from GitHub in CI ─────────────────────────────────
//
// By default the Kotlin plugin resolves yarn as an Ivy artifact from
// https://github.com/yarnpkg/yarn/releases/download/v<ver>/yarn-v<ver>.tar.gz while it builds the task
// graph, on every run that reaches :kotlinYarnSetup or :kotlinWasmYarnSetup. On 2026-11-08 GitHub
// answered that URL with 504 Gateway Time-out for long enough to fail two release runs outright.
// No mirror can stand in for it: the plugin hardcodes the `v[revision]/[artifact](-v[revision]).[ext]`
// pattern and unpacks the archive as-is, expecting a top-level `yarn-v<ver>/` directory, while the npm
// registry's copy (`yarn/-/yarn-<ver>.tgz`) unpacks into `package/`.
//
// So CI hands the build a yarn that is already on the machine instead:
// .github/scripts/provision-kotlin-js-yarn.sh exports KOTLIN_JS_YARN (the runner image's yarn when it is
// this exact version, otherwise one installed from the npm registry — the host `yarn install` needs
// for every package anyway), and with it set both specs skip the download. Unset (any local build)
// the plugin downloads yarn as before; the only difference is that the version now comes from
// `kotlinJsYarnVersion` in gradle.properties, which CI provisions too, instead of the plugin's default.
val kotlinJsYarnVersion = providers.gradleProperty("kotlinJsYarnVersion")
val preinstalledYarn = providers.environmentVariable("KOTLIN_JS_YARN")

fun org.jetbrains.kotlin.gradle.targets.web.yarn.BaseYarnRootEnvSpec.useProjectYarn() {
    version.set(kotlinJsYarnVersion)
    download.set(preinstalledYarn.map { false }.orElse(true))
    command.set(preinstalledYarn.orElse("yarn"))
}
plugins.withType<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin> {
    the<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootEnvSpec>().useProjectYarn()
}
plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin> {
    the<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootEnvSpec>().useProjectYarn()
}

// :quic-quiche-sim (the simulation flavour of quiche, whose random draws a test can seed) is never published, and
// nothing published may depend on it. `checkSimNeverPublished` fails when the simulation module applies a publishing
// plugin, or when a module with a publication reaches it through project dependencies on any configuration that is
// not a test configuration, directly or through other modules. It is part of `check`, and every task that publishes
// to a Maven repository or to Maven Local runs it first.
val simModulePaths = listOf(":quic-quiche-sim", ":quic-quiche-diag", ":quic-quiche-testfixture")
val testConfigurationName = Regex("^test|Test")
val simPublicationProblems = mutableListOf<String>()
gradle.projectsEvaluated {
    // Each module's project dependencies outside its test configurations, with the configuration that declares each.
    val edges =
        allprojects.associate { p ->
            p.path to
                p.configurations
                    .filterNot { testConfigurationName.containsMatchIn(it.name) }
                    .flatMap { c -> c.dependencies.withType<ProjectDependency>().map { it.path to c.name } }
        }
    for (simModulePath in simModulePaths) {
        if (project(simModulePath).plugins.hasPlugin("maven-publish")) {
            simPublicationProblems += "$simModulePath applies a publishing plugin"
        }
    }
    for (published in allprojects.filter { it.plugins.hasPlugin("maven-publish") && it.path !in simModulePaths }) {
        val reached = linkedMapOf(published.path to published.path)
        val queue = ArrayDeque(listOf(published.path))
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            for ((to, configuration) in edges[at].orEmpty()) {
                if (to in reached) continue
                reached[to] = "${reached.getValue(at)} -[$configuration]-> $to"
                queue += to
            }
        }
        for (simModulePath in simModulePaths) {
            reached[simModulePath]?.let { simPublicationProblems += "a published module reaches $simModulePath: $it" }
        }
    }
}
val checkSimNeverPublished =
    tasks.register("checkSimNeverPublished") {
        group = "verification"
        description =
            "Fails if anything published can reach :quic-quiche-sim, :quic-quiche-diag or :quic-quiche-testfixture " +
            "outside a test configuration"
        val problems = simPublicationProblems
        doLast {
            if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n", "checkSimNeverPublished:\n"))
        }
    }
tasks.matching { it.name == "check" }.configureEach { dependsOn(checkSimNeverPublished) }
allprojects {
    tasks.withType<AbstractPublishToMaven>().configureEach { dependsOn(checkSimNeverPublished) }
}

// A recording file of real bytes ("socket-recording vN REAL-BYTES do not share") holds the passwords and messages of whoever
// recorded it, so none belongs in the repository. `checkNoRealBytesRecordings` runs the same script CI runs
// (.github/scripts/real-bytes-guard.sh, proved by its test) over every file git tracks or would track, and is part of `check`.
// The script needs bash, which the Windows lanes lack: CI's Ubuntu and macOS lanes run it there.
val checkNoRealBytesRecordings =
    tasks.register<Exec>("checkNoRealBytesRecordings") {
        group = "verification"
        description = "Fails if a recording file of real bytes (first line REAL-BYTES) is in the repository, tracked or new"
        val repository = layout.projectDirectory.asFile
        val guard = File(repository, ".github/scripts/real-bytes-guard.sh")
        workingDir = repository
        commandLine("bash", guard.path, repository.path)
        outputs.upToDateWhen { false }
        val onWindows = System.getProperty("os.name").startsWith("Windows")
        onlyIf { !onWindows }
    }
tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoRealBytesRecordings) }

// ─── reportSplitPackages ────────────────────────────────────────────────────────────────────────
//
// A read-only report of the Java packages that more than one published module's jvm jar ships. A split
// package is a JPMS no-go (the module path cannot merge two jars that own the same package), so this is
// the standing inventory of what a future `module-info` move has to untangle. It is a report, not a gate:
// it always exits 0 and is deliberately NOT wired into `check`. The gate is `checkSplitPackages` (the layering plugin,
// build-linux.yaml and `check`): it fails when the sources of two modules declare one package.
//
// It reads the jvmJar outputs (the jar files) and so depends on those tasks; it builds nothing of its own.
val reportSplitPackages =
    tasks.register("reportSplitPackages") {
        group = "verification"
        description = "Reports Java packages that appear in more than one published module's jvm jar"
        outputs.upToDateWhen { false }
    }
gradle.projectsEvaluated {
    val jarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> (p.tasks.findByName("jvmJar") ?: p.tasks.findByName("jar")) as? Jar }
    val jarFiles = jarTasks.map { it.archiveFile.get().asFile }
    reportSplitPackages.configure {
        dependsOn(jarTasks.map { "${it.project.path}:${it.name}" })
        inputs.files(jarFiles)
        doLast {
            val packagesToJars = linkedMapOf<String, MutableList<String>>()
            for (jar in jarFiles) {
                if (!jar.exists()) continue
                val packages = linkedSetOf<String>()
                ZipFile(jar).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        if (entry.isDirectory) return@forEach
                        val path = entry.name
                        if (path.startsWith("META-INF/")) return@forEach
                        if (!path.endsWith(".class")) return@forEach
                        val slash = path.lastIndexOf('/')
                        if (slash >= 0) packages += path.substring(0, slash).replace('/', '.')
                    }
                }
                for (pkg in packages) {
                    packagesToJars.getOrPut(pkg) { mutableListOf() } += jar.name
                }
            }
            for ((pkg, jars) in packagesToJars) {
                if (jars.size > 1) logger.lifecycle("split: $pkg in ${jars.joinToString(", ")}")
            }
        }
    }
}

// ─── checkJarModules ────────────────────────────────────────────────────────────────────────────
//
// What a JPMS consumer needs of the published jars, read from the jars themselves (the jvm jar of every module that publishes):
// every jar names itself and no name is shared, no package is in two jars, a multi-release tier adds no package of its own.
// `checkSplitPackages` reads the sources and runs in `check`; this reads what was built, so it sees what generated code and the
// multi-release tiers add. The rules are scripts/JarModulesCheck.java (its self-test is .github/scripts/tests/jar-modules.test.sh).
val checkJarModules =
    tasks.register<Exec>("checkJarModules") {
        group = "verification"
        description = "Fails when a published jvm jar has no module name, shares one or a package, or a versioned tier adds a package"
        outputs.upToDateWhen { false }
        workingDir = layout.projectDirectory.asFile
    }
gradle.projectsEvaluated {
    val jarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> (p.tasks.findByName("jvmJar") ?: p.tasks.findByName("jar")) as? Jar }
    checkJarModules.configure {
        dependsOn(jarTasks.map { "${it.project.path}:${it.name}" })
        val jars =
            jarTasks.map {
                it.archiveFile
                    .get()
                    .asFile.path
            }
        commandLine(listOf("java", "scripts/JarModulesCheck.java") + jars)
    }
}

// ─── checkFfmFirstUse ───────────────────────────────────────────────────────────────────────────
//
// The foreign bindings (the META-INF/versions/21 tier of the published jvm jars) build their handles in static initialisers that a
// load runs, never inside a call: a first call that links keeps a loop's connections waiting for milliseconds, and a second loop
// waits for the first. The rules are scripts/FfmFirstUseCheck.java (self-test: .github/scripts/tests/ffm-first-use.test.sh).
val checkFfmFirstUse =
    tasks.register<Exec>("checkFfmFirstUse") {
        group = "verification"
        description = "Fails when a foreign binding builds a handle inside a call, or no load builds it"
        outputs.upToDateWhen { false }
        workingDir = layout.projectDirectory.asFile
    }
gradle.projectsEvaluated {
    val jarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> (p.tasks.findByName("jvmJar") ?: p.tasks.findByName("jar")) as? Jar }
    checkFfmFirstUse.configure {
        dependsOn(jarTasks.map { "${it.project.path}:${it.name}" })
        val jars =
            jarTasks.map {
                it.archiveFile
                    .get()
                    .asFile.path
            }
        // The project's JDK, not the machine's first `java` nor the one Gradle runs on: the check's class file API came with JDK 24.
        val java =
            project.extensions
                .getByType<JavaToolchainService>()
                .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
                .get()
                .executablePath
        commandLine(listOf(java.asFile.path, "scripts/FfmFirstUseCheck.java") + jars)
    }
}

// ─── checkClassInit ─────────────────────────────────────────────────────────────────────────────
//
// No two classes of the published jars initialise each other: two threads that begin at the two ends wait for each other for ever. The rules
// are scripts/ClassInitCheck.java (self-test: .github/scripts/tests/class-init.test.sh). The Android archives are read where they are staged
// for publication (validate-artifacts.yaml).
val checkClassInit =
    tasks.register<Exec>("checkClassInit") {
        group = "verification"
        description = "Fails when two classes of the published jars initialise each other"
        outputs.upToDateWhen { false }
        workingDir = layout.projectDirectory.asFile
    }
gradle.projectsEvaluated {
    val jarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> (p.tasks.findByName("jvmJar") ?: p.tasks.findByName("jar")) as? Jar }
    checkClassInit.configure {
        dependsOn(jarTasks.map { "${it.project.path}:${it.name}" })
        val jars =
            jarTasks.map {
                it.archiveFile
                    .get()
                    .asFile.path
            }
        // The class file API came with JDK 24, as for checkFfmFirstUse.
        val java =
            project.extensions
                .getByType<JavaToolchainService>()
                .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
                .get()
                .executablePath
        commandLine(listOf(java.asFile.path, "scripts/ClassInitCheck.java") + jars)
    }
}

// ─── checkAndroidApi ────────────────────────────────────────────────────────────────────────────
//
// The classes of the published Android archives name no java.* or javax.* member that the oldest Android supported (minSdk 28) has not,
// but for the accepted ones, whose guard the check looks for in the compiled code. CI runs the same check on the archives it is about
// to publish (validate-artifacts.yaml); this builds them here. The rules are scripts/AndroidApiCheck.java (its self-test runs first).
val checkAndroidApi =
    tasks.register("checkAndroidApi") {
        group = "verification"
        description = "Fails when a published Android class names a JDK member that Android API 28 does not have"
    }
gradle.projectsEvaluated {
    val aarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> p.tasks.findByName("bundleReleaseAar") as? AbstractArchiveTask }
    val sdk = System.getenv("ANDROID_HOME") ?: "ANDROID_HOME-is-not-set"
    val androidJar = "$sdk/platforms/android-28/android.jar"
    // The class file API came with JDK 24, as for checkFfmFirstUse.
    val java =
        project.extensions
            .getByType<JavaToolchainService>()
            .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
            .get()
            .executablePath
            .asFile
            .path
    val aars =
        aarTasks.map {
            it.archiveFile
                .get()
                .asFile.path
        }
    val script = "scripts/AndroidApiCheck.java"
    val selfTest =
        tasks.register<Exec>("checkAndroidApiSelfTest") {
            doFirst { check(File(androidJar).isFile) { "$androidJar is missing: sdkmanager \"platforms;android-28\"" } }
            workingDir = layout.projectDirectory.asFile
            commandLine(java, script, "--selftest", androidJar)
        }
    val archives =
        tasks.register<Exec>("checkAndroidApiArchives") {
            dependsOn(selfTest)
            dependsOn(aarTasks.map { "${it.project.path}:${it.name}" })
            workingDir = layout.projectDirectory.asFile
            commandLine(listOf(java, script, androidJar, "--published") + aars)
        }
    checkAndroidApi.configure { dependsOn(archives) }
}

// ─── checkResourceClashes ───────────────────────────────────────────────────────────────────────
//
// No resource path (a notice, a service-less file, a native library) is shipped by two published jars: Android refuses an app that
// uses two such libraries ("2 files found with path ...", run 50996946971) and a jvm app silently takes one of the two. Reads the
// jvm jars (what the aars carry as Java resources comes from the same source sets); the aars themselves are read from the merged
// maven-local by `java scripts/ResourceClashCheck.java --repo <dir>` in the Android consumer job. Rules and the paths that may
// repeat: scripts/ResourceClashCheck.java (self-test: .github/scripts/tests/resource-clash.test.sh).
val checkResourceClashes =
    tasks.register<Exec>("checkResourceClashes") {
        group = "verification"
        description = "Fails when two published jvm jars ship the same resource path"
        outputs.upToDateWhen { false }
        workingDir = layout.projectDirectory.asFile
    }
gradle.projectsEvaluated {
    val jarTasks =
        allprojects
            .filter { it.plugins.hasPlugin("maven-publish") }
            .mapNotNull { p -> (p.tasks.findByName("jvmJar") ?: p.tasks.findByName("jar")) as? Jar }
    checkResourceClashes.configure {
        dependsOn(jarTasks.map { "${it.project.path}:${it.name}" })
        val jars =
            jarTasks.map {
                it.archiveFile
                    .get()
                    .asFile.path
            }
        commandLine(listOf("java", "scripts/ResourceClashCheck.java") + jars)
    }
}

// compileEverything: every Kotlin source set of every project this host can compile, tests, benchmarks, samples and probes
// included, and nothing else (no test runs, no linking, no packaging). The normal gates compile only the source sets their own
// tasks need, so a rename can leave a benchmark, a hand-driven probe or an instrumented test on the old names unseen; this is the
// gate that sees them. It is the first half of scripts/compile-everything.sh, which adds the builds that consume the published
// artifacts (.ci/consumer-smoke, .ci/android-minsdk-consumer, scripts/footprint).
//
// Picked by task name, so a project that adds a target or a custom compilation is covered with no edit here: a JVM, Android or
// Apple (macOS, iOS) compilation, a plain `compile...Kotlin` of a JVM or Android project, or the metadata compilation of a source
// set (`compile<Set>KotlinMetadata`): a source set shared by several targets is type-checked once against what ALL of them share,
// which no per-target compilation does (a class only the leaf targets see, :udp's Apple engine, failed there on CI and nowhere
// else). Left out: the Android release twin of a debug compilation of the same sources, and the targets this build runs on no host here (Linux, Windows, JS, wasm), which their own lanes compile.
tasks.register("compileEverything") {
    group = "verification"
    description = "Compiles every Kotlin source set of every project for JVM, Android and Apple; no tests run."
    dependsOn(
        provider {
            val hostTargets = listOf("Jvm", "MacosArm64", "IosArm64", "IosSimulatorArm64")
            rootProject.allprojects.flatMap { p ->
                p.tasks
                    .withType(org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask::class.java)
                    .matching { t ->
                        val n = t.name
                        n.startsWith("compile") &&
                            n != "compileReleaseKotlinAndroid" &&
                            n != "compileReleaseUnitTestKotlinAndroid" &&
                            (
                                hostTargets.any { n.endsWith(it) } ||
                                    n.endsWith("KotlinAndroid") ||
                                    n.endsWith("Kotlin") ||
                                    n.endsWith("KotlinMetadata")
                            )
                    }.toList()
            }
        },
    )
}

// The worlds that `everyOrder` (:sans-io-testkit) runs in every order: jvmTest runs a few hundred orders of each, in seconds, and this task
// thousands, in minutes. The nightly deep checks run it by name. A module with such a world has a `*OrdersDeepTest` beside its quick test.
configure(listOf("tcp", "http", "http3", "quic-quiche").map { project(":$it") }) {
    afterEvaluate {
        val deep = "*OrdersDeepTest"
        val quick = tasks.named<Test>("jvmTest").get()
        quick.filter.excludeTestsMatching(deep)
        tasks.register<Test>("ordersDeepTest") {
            description = "Runs the module's worlds in thousands of orders, where jvmTest runs hundreds."
            group = "verification"
            useJUnitPlatform()
            testClassesDirs = quick.testClassesDirs
            classpath = files(Callable { quick.classpath })
            javaLauncher.set(quick.javaLauncher)
            jvmArgumentProviders.add(CommandLineArgumentProvider { quick.jvmArgs.orEmpty() })
            systemProperties(quick.systemProperties - "leakkit.dir")
            dependsOn(provider { quick.taskDependencies.getDependencies(quick) })
            maxParallelForks = 1
            maxHeapSize = "2g"
            testLogging { showStandardStreams = true }
            filter { includeTestsMatching(deep) }
        }
    }
}

// A task that must run alone (a Lincheck run, an allocation gate, a measurement) never has a whole test task in its graph. Taking its
// classes from `jvmTestTask.map { ... }` made the task depend on jvmTest itself: `:http3:lincheckTest` ran all 966 http3 tests first, the
// interop ones included, in a lane that starts no foreign server, and cost 19 minutes. Checked on every build that schedules such a task.
gradle.taskGraph.whenReady {
    val alone = Regex("(?i).*(lincheck|allocation|measure|measurement).*")
    val tests = allTasks.filterIsInstance<org.gradle.api.tasks.testing.Test>()
    val guarded = tests.filter { alone.matches(it.name) }
    if (guarded.isEmpty()) return@whenReady
    val bad = mutableListOf<String>()
    for (g in guarded) {
        val seen = mutableSetOf<Task>()
        val queue = ArrayDeque(getDependencies(g).toList())
        while (queue.isNotEmpty()) {
            val t = queue.removeFirst()
            if (!seen.add(t)) continue
            if (t is org.gradle.api.tasks.testing.Test && !alone.matches(t.name)) bad += "${g.path} depends on ${t.path}"
            queue += getDependencies(t)
        }
    }
    if (bad.isNotEmpty()) {
        throw GradleException(
            "A task that must run alone has a whole test task in its graph (a classpath or classes taken from " +
                "`task.map { }` or `flatMap { }` carries that task as a dependency; " +
                "use files(Callable { task.get().classpath }) or provider { }):\n  " + bad.distinct().joinToString("\n  "),
        )
    }
}

// nativeFreeGraph: no JVM or Android compile, no KSP run for them and no ktlint task waits for a C interop. The lint job,
// the consumer projects and h3specServer run on machines without a cross compiler, and :http3's processor once made all three build liburing
// for arm64 (see `codecLibraries` in http3/build.gradle.kts). Checked on every build that schedules such a task, on a Mac too: the same edge
// brings the Apple interops there. A native target's own KSP run does need its interops, and a publication compiles every metadata.
gradle.taskGraph.whenReady {
    val compiles = "compile(Test)?(Java21)?KotlinJvm|compile(Debug|Release)KotlinAndroid"
    val processors = "ksp(Test)?KotlinJvm|ksp(Debug|Release)KotlinAndroid"
    val starts = Regex("$compiles|$processors|.*[kK]tlint.*")
    val cameFrom = LinkedHashMap<Task, Task?>()
    val queue = ArrayDeque<Task>()
    allTasks.filter { starts.matches(it.name) }.forEach {
        cameFrom[it] = null
        queue += it
    }
    while (queue.isNotEmpty()) {
        val task = queue.removeFirst()
        if (task is org.jetbrains.kotlin.gradle.tasks.CInteropProcess) {
            throw GradleException(
                "a JVM or Android compile, its KSP run or a lint waits for a C interop, which needs every target's native toolchain:\n  " +
                    generateSequence<Task>(task) { cameFrom[it] }.toList().asReversed().joinToString("\n  -> ") { it.path },
            )
        }
        // A task of an included build is in that build's graph, which has no answer about it here.
        for (next in if (hasTask(task)) getDependencies(task) else emptySet()) {
            if (next !in cameFrom) {
                cameFrom[next] = task
                queue += next
            }
        }
    }
}

// ── Baseline profiles ───────────────────────────────────────────────────────────────────────────────────────────────
//
// A baseline profile is a build product, never a committed file: CI generates it (benchmarks/android-app, .github/workflows/baseline-profile.yaml)
// and puts it into the AARs it stages (scripts/BaselineProfileApply.java); a release without one fails (scripts/BaselineProfileClassesCheck.java).
// The modules that carry one are named in ONE place: benchmarks/android-app/baseline-profile-modules.txt.
//
// A local build packages a profile only when `-PbaselineProfileBundle=<dir>` names a directory laid out as the generation leaves it
// (<dir>/<artifactId>/baseline-prof.txt, benchmarks/android-app/build/baseline-profile/bundle); without it the AARs carry none, and the
// build says so in one line.
run {
    val modules =
        file("benchmarks/android-app/baseline-profile-modules.txt")
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.trim().split(Regex("\\s+")).let { it[0] to it[1] } }
    val bundle = providers.gradleProperty("baselineProfileBundle").orNull?.let { file(it) }
    allprojects {
        val artifact = modules[path] ?: return@allprojects
        if (bundle == null) return@allprojects
        pluginManager.withPlugin("com.android.library") {
            (extensions.getByName("android") as com.android.build.api.dsl.LibraryExtension)
                .sourceSets
                .getByName("main")
                .baselineProfiles
                .srcDir(bundle.resolve(artifact))
        }
    }
    if (bundle == null) {
        gradle.taskGraph.whenReady {
            val packs = allTasks.filter { task -> task.project.path in modules && task.name == "bundleReleaseAar" }
            if (packs.isNotEmpty()) {
                logger.lifecycle(
                    "baseline profile: none in this build's AARs (CI generates one before a release; -PbaselineProfileBundle=<dir> adds a generated one)",
                )
            }
        }
    }
}

// quickTest: the JVM tests that need no real time, no foreign server and no thousand connections, to iterate with. It is jvmTest's own
// classes, classpath and settings without the tests scripts/slow-tests.txt names: a new test is quick unless it is named there, and
// jvmTest (what CI runs) still runs every one. `./gradlew quickTest` runs the task of every module that has one.
// The budget: a quick test over `quickTestBudgetSeconds` of wall time fails the task and is told to become quick or to be named. The
// number is high on purpose (10,568 of 11,602 tests take under 50 ms): a loaded machine slows a quick test by a small factor, not by
// forty. Workers per module: `-PquickForks=N` (default: what jvmTest uses).
run {
    val slowFile = file("scripts/slow-tests.txt")
    val budget = providers.gradleProperty("quickTestBudgetSeconds").map { it.toLong() }.orElse(2L)
    val slow =
        slowFile
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split(" | ")
                require(
                    parts.size == 3 && parts.all { it.isNotBlank() },
                ) { "scripts/slow-tests.txt: want '<module> | <Class.method> | <why>': $line" }
                parts[0].trim() to parts[1].trim()
            }
    allprojects {
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            if (!hasJvmTestSources()) return@withPlugin
            val mine = slow.filter { it.first == path }.map { it.second }
            tasks.register<Test>("quickTest") {
                description = "jvmTest without the tests scripts/slow-tests.txt names; red when a quick test takes over the budget"
                group = "verification"
                val jvmTestTask = tasks.named<Test>("jvmTest")
                dependsOn(
                    Callable {
                        jvmTestTask.get().let { from ->
                            from.taskDependencies.getDependencies(from).filter { dep -> dep !is Test }
                        }
                    },
                )
                testClassesDirs = files(Callable { jvmTestTask.get().testClassesDirs })
                classpath = files(Callable { jvmTestTask.get().classpath })
                javaLauncher.set(jvmTestTask.flatMap { it.javaLauncher })
                jvmArgumentProviders.add(CommandLineArgumentProvider { jvmTestTask.get().jvmArgs.orEmpty() })
                useJUnitPlatform()
                doFirst {
                    val from = jvmTestTask.get()
                    systemProperties(from.systemProperties)
                    environment(from.environment)
                    // What jvmTest leaves to a task of its own (Lincheck, allocation gates, timing) stays out here too.
                    filter.setExcludePatterns(*(from.filter.excludePatterns + mine).toTypedArray())
                    filter.setIncludePatterns(*from.filter.includePatterns.toTypedArray())
                }
                maxParallelForks =
                    providers.gradleProperty("quickForks").map { it.toInt() }.getOrElse(1)
                filter.isFailOnNoMatchingTests = false
                val over = ConcurrentLinkedQueue<String>()
                doFirst { over.clear() }
                addTestListener(
                    object : TestListener {
                        override fun beforeSuite(suite: TestDescriptor) = Unit

                        override fun beforeTest(testDescriptor: TestDescriptor) = Unit

                        override fun afterTest(
                            testDescriptor: TestDescriptor,
                            result: TestResult,
                        ) {
                            val took = result.endTime - result.startTime
                            if (took >
                                budget.get() * 1000
                            ) {
                                over.add("${testDescriptor.className}.${testDescriptor.name} took ${took / 1000.0} s")
                            }
                        }

                        override fun afterSuite(
                            suite: TestDescriptor,
                            result: TestResult,
                        ) = Unit
                    },
                )
                doLast {
                    check(over.isEmpty()) {
                        "quickTest: ${over.size} test(s) took over ${budget.get()} s. Make each quick (no real wait), or name it with a " +
                            "reason in scripts/slow-tests.txt (module | Class.method | why):\n" + over.sorted().joinToString("\n")
                    }
                }
            }
        }
    }
}
