import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.concurrent.Callable

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
}

// K/N targets: Apple on a macOS host, Linux on a Linux host, unless `-PappleTargets=false` /
// `-PlinuxTargets=false` (see the root build.gradle.kts).
val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)
val isRunningOnGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

repositories {
    google()
    mavenCentral()
}

// HTTP/3 layer on top of :socket-quic — the frame + QPACK codecs, the stream reader,
// and the Http3Connection client. Pure Kotlin (no platform actuals of its own); it
// rides on :socket-quic's multiplatform QuicConnection and its streams.
//
// Targets mirror :socket-quic's host-gated matrix exactly: because commonMain
// `api`-depends on :socket-quic, both modules must expose the SAME target set per host
// or dependency resolution fails. So Apple targets are declared only when `appleTargets` and the
// Linux-native targets only when `linuxTargets` — the same guards :socket-quic uses.

/** HTTP/3's allocation gates: src/allocationGateTest, counted by each platform's own platformAllocationGate. */
val http3AllocationGateClass = "com.ditchoom.socket.http3.Http3AllocationGates"

kotlin {
    jvmToolchain(21)

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        // Java 17 bytecode, the JVM floor shared by every module (the toolchain is 21).
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // jvmTarget only stamps the class-file version; -Xjdk-release=17 also limits the visible JDK API to 17,
        // so a newer java.* call fails to compile instead of failing on a JDK 17 runtime. Main compilation only.
        compilations.named("main").configure {
            compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xjdk-release=17") }
        }
    }
    js {
        browser()
        nodejs {
            // The seeded codec fuzzers (Http3DecoderCorpusFuzzTests etc.) run thousands of decode
            // iterations and exceed Mocha's 2s default on Node; match the root module's 30s budget.
            testTask {
                useMocha {
                    timeout = "30s"
                }
            }
        }
    }
    wasmJs {
        // Pure-Kotlin codecs compile here; QUIC itself is unimplemented on wasmJs in
        // :socket-quic (gap-tested), so the live interop/loopback suites have no wasmJs
        // concrete subclass and don't run — only the deterministic codec tests do.
        browser()
        nodejs {
            testTask {
                useMocha {
                    timeout = "30s"
                }
            }
        }
    }

    if (appleTargets) {
        // Apple QUIC is Cloudflare quiche, provided transitively via :socket-quic-default →
        // :socket-quic-quiche, whose Quiche cinterop klib EMBEDS libquiche.a and carries the Apple
        // frameworks in its manifest linkerOpts, so the live H3 loopback test.kexe links quiche +
        // frameworks straight from that klib. tvOS/watchOS have no quiche target
        // (UnsupportedQuicEngine), so they link no quiche.
        macosArm64 {
            // The allocation gates (src/allocationGateTest) on an optimized test binary, the code that ships:
            // macosArm64AllocationGateTest. Every other native test task leaves them out.
            binaries { test(listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)) }
            testRuns.create("allocationGate") {
                setExecutionSourceFrom(binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
                filter { includeTestsMatching(http3AllocationGateClass) }
            }
        }
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    if (linuxTargets) {
        // linuxX64/linuxArm64: codecs are pure common Kotlin, so the full common suite runs here. The
        // live interop GET opens a real QUIC connection (calls into quiche), now linked from the
        // :socket-quic-quiche Quiche klib's embedded libquiche.a (Gap A) — the old repo-absolute
        // whole-archive here is redundant and removed. BoringSSL is contributed transitively by the
        // base :socket: cinterop's staticLibraries, as before.
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            api(project(":socket-quic"))
            // The connectQuic/serveQuic entrypoints that WithHttp3* call live in
            // :socket-quic-default (which selects the per-platform engine: quiche on
            // jvm/android/linux/macOS/iOS, a typed refusal on tvOS/watchOS and js/wasm). It transitively
            // contributes the quiche backend (+ root :socket BoringSSL) on jvm/linux. implementation,
            // not api: connectQuic/serveQuic are called internally; no :socket-quic-default type is in http3's API.
            implementation(project(":socket-quic-default"))
            api(libs.buffer)
            api(libs.buffer.flow)
            api(libs.buffer.codec)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest {
            // The HTTP/3 loopback suite + its in-process server and hand-rolled frame codec live in a
            // standalone srcDir (not plain src/commonTest) so the on-device androidInstrumentedTest set —
            // which does NOT dependsOn commonTest — can compile the SAME abstract suite without dragging in
            // the rest of commonTest (the fuzzers, codec unit tests, gated interop). Mirrors the
            // browserInterop pattern in :socket-webtransport. The other commonTest files that use
            // HandwrittenHttp3FrameCodec still see it here (same compilation).
            kotlin.srcDir("src/loopbackShared/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.test)
                // Typed skip reporting (SkipReason / recordSkip). Test-scope only, and no cycle:
                // :socket-testkit depends on root `:` alone. This is also why the Apple simulator
                // gate no longer needs a hand-mirrored copy of :socket-testsuite's — that module
                // `api`s :socket-http3, so depending on IT would be a cycle; :socket-testkit is the
                // shared ancestor both can see.
                implementation(project(":socket-testkit"))
            }
        }
        // The 0-RTT tests bind the server's UDP socket themselves, to drop the client's Handshake packets.
        // HTTP/3's send of a body chunk with no transport under it, which every platform's allocation gate counts.
        jvmTest.get().kotlin.srcDir("src/http3SendRig/kotlin")
        // The allocation gates on Kotlin/Native, counted by the collector's heap account; the counting is shared with
        // socket-quic-quiche's gates.
        findByName("nativeTest")?.kotlin?.apply {
            srcDir("src/allocationGateTest/kotlin")
            srcDir("src/http3SendRig/kotlin")
            srcDir("../socket-quic-quiche/src/allocationCountTest/kotlin")
            srcDir("../socket-quic-quiche/src/allocationCountNativeTest/kotlin")
        }
        jvmTest.dependencies {
            implementation(project(":socket-udp"))
            // recordedTest / recordedBlocking dump every coroutine of a failed test through DebugProbes when it is on the classpath.
            implementation(libs.kotlinx.coroutines.debug)
            // Model checks of the lock-free WebTransport session state, run by `lincheckTest` alone.
            implementation(libs.lincheck)
        }
        // Android instrumented (on-device) HTTP/3 loopback conformance — the 27-test parity gap vs
        // JVM/Linux/Apple. Android runs the same quiche backing as the JVM; the quiche JNI `.so` merges
        // into the test APK transitively from :socket-quic-quiche's androidMain/jniLibs (via
        // :socket-quic-default). The shared suite compiles in through the srcDir; coroutines-test + the
        // AndroidJUnit runner are explicit because androidInstrumentedTest does NOT dependsOn commonTest.
        val androidInstrumentedTest by getting {
            kotlin.srcDir("src/loopbackShared/kotlin")
            // The allocation gates on ART, counted by ART's allocation counter; run alone (see testInstrumentationRunnerArguments).
            kotlin.srcDir("src/allocationGateTest/kotlin")
            kotlin.srcDir("src/http3SendRig/kotlin")
            kotlin.srcDir("../socket-quic-quiche/src/allocationCountTest/kotlin")
            kotlin.srcDir("../socket-quic-quiche/src/allocationCountArtTest/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":socket-testkit"))
                implementation("androidx.test:runner:1.7.0")
                implementation("androidx.test.ext:junit:1.3.0")
            }
        }
    }
}

android {
    compileSdk = 37
    // AGP 9 + legacy-DSL opt-out: reach the source set via the new DSL interface (the
    // `sourceSets[...]` Kotlin accessor casts to the removed old API). Mirrors :socket-quic.
    (this as com.android.build.api.dsl.LibraryExtension).sourceSets.getByName("main").apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
    }
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The allocation gates measure one device at a time, run alone with `am instrument -e class`, never in connectedAndroidTest.
        testInstrumentationRunnerArguments["notClass"] = http3AllocationGateClass
    }
    namespace = "com.ditchoom.socket.http3"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The allocation gates (src/allocationGateTest) count what HTTP/3's send of one body chunk allocates: on Kotlin/Native
// with the collector's heap account, on ART with its allocation counter. Their pins are measured on one platform at a
// time, so they run in a task of their own, never in a native test lane.
tasks
    .withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>()
    .matching { it.name != "macosArm64AllocationGateTest" }
    .configureEach { filter.excludeTestsMatching(http3AllocationGateClass) }
tasks.matching { it.name == "macosArm64AllocationGateTest" }.configureEach {
    doNotTrackState("an allocation gate measures the run it is in; a cached result is not a measurement")
}

tasks.register("nativeAllocationGate") {
    group = "verification"
    description = "Runs HTTP/3's allocation gates on the macOS arm64 release test binary"
    dependsOn("macosArm64AllocationGateTest")
}

// The live HTTP/3 interop test (Http3PublicEndpointInteropTests) needs :socket-quic's quiche
// native lib on the JVM test classpath — on JDK 21+ FFM loads `libquiche.so` as a classloader
// resource under META-INF/native/<platform>/. :socket-quic stages those natives onto its own
// jvmTest classpath but doesn't export them to dependents, so reuse the same staged dir here and
// depend on its staging task. (Scripted unit tests don't need this — only the gated interop GET,
// which otherwise skips with "no native lib could be loaded".)
afterEvaluate {
    val quicProject = project(":socket-quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest").configure {
        dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))
        classpath += files(stagedNatives)
    }
}

// The Apple Http3 loopback suite's quiche server loads a loose PEM cert+key directly from the committed
// testcerts/cert.{crt,key} — exactly like JVM/Linux — so the Apple K/N test tasks need no
// cert-generation dependency.

// --- Publishing ---
// Coordinates come from socket-http3/gradle.properties (artifactName=socket-http3); the rest of
// the POM mirrors :socket-quic. Signing + Maven Central upload only engage on a main-branch CI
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

// --- Coverage-guided fuzzing (Jazzer) ----------------------------------------
// `http3CodecFuzz` drives Http3CodecFuzzer (src/jvmTest) — the hand-rolled HTTP/3 + QPACK *decoder*,
// the module's real RFC-9114/9204 risk surface — under Jazzer/libFuzzer. The code under test is pure
// Kotlin, so unlike :socket-quic-quiche's native header-info fuzzer this gets REAL edge coverage of the
// parser, not just crash signals. Jazzer is runtime-only: the target uses the `byte[]` entry-point form
// so nothing in jvmTest compiles against Jazzer; the driver comes from the dedicated `jazzer`
// configuration. The committed seed corpus (fuzz/corpus/http3-codec) starts every run warm with the
// Phase-0 crafted vectors; new inputs and crash repros go under build/ (gitignored).
//
// NOTE: this task is staged-but-dormant in CI until buffer 5.13.2 publishes to Central (the whole
// redesign branch is buffer-blocked); run it locally with -PquicFuzzSeconds=<n> (default 60).
val http3JazzerConfig =
    configurations.create("jazzer") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies { add("jazzer", libs.jazzer) }

val http3FuzzCorpusDir = projectDir.resolve("fuzz/corpus/http3-codec")
val http3FuzzWorkDir = layout.buildDirectory.dir("fuzz/http3-codec")

tasks.register<JavaExec>("http3CodecFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of the HTTP/3 + QPACK decoder (Http3CodecFuzzer). " +
        "Configure runtime with -PquicFuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    // Build the classpath from the jvm test compilation (compiled main+test output + all runtime
    // deps) WITHOUT referencing the jvmTest *task*, so launching the fuzzer doesn't first run the
    // whole suite. The Jazzer driver itself comes from the dedicated `jazzer` configuration.
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + http3JazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("quicFuzzSeconds").orElse("60")
    val corpusDir = http3FuzzCorpusDir
    val workDir = http3FuzzWorkDir

    doFirst {
        corpusDir.mkdirs()
        workDir
            .get()
            .asFile
            .resolve("corpus")
            .mkdirs()
    }

    // libFuzzer writes crash-*/oom-*/timeout-* repro files to artifact_prefix, and new interesting
    // inputs only to the FIRST positional corpus dir. We make that a gitignored build/ dir so the
    // committed seed corpus (passed second) stays pristine across local runs.
    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.socket.http3.fuzz.Http3CodecFuzzer",
            "--instrumentation_includes=com.ditchoom.socket.http3.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// `wtCapsuleFuzz` drives WebTransportCapsuleFuzzer (src/jvmTest) — the WebTransport-over-HTTP/3 Capsule
// Protocol parser (RFC 9297 / draft-ietf-webtrans-http3 §5–§6), the peer's CONNECT-stream control
// channel. It was the last adversarial parser in the WebTransport stack without a dedicated fuzzer
// (http3CodecFuzz covers DATA-frame reassembly but not the capsules carried inside). Same pure-Kotlin
// real-coverage + byte[]-entry-point + corpus discipline as http3CodecFuzz above.
val wtCapsuleFuzzCorpusDir = projectDir.resolve("fuzz/corpus/wt-capsule")
val wtCapsuleFuzzWorkDir = layout.buildDirectory.dir("fuzz/wt-capsule")

tasks.register<JavaExec>("wtCapsuleFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of the WebTransport Capsule Protocol parser " +
        "(WebTransportCapsuleFuzzer). Configure runtime with -PquicFuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + http3JazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("quicFuzzSeconds").orElse("60")
    val corpusDir = wtCapsuleFuzzCorpusDir
    val workDir = wtCapsuleFuzzWorkDir

    doFirst {
        corpusDir.mkdirs()
        workDir
            .get()
            .asFile
            .resolve("corpus")
            .mkdirs()
    }

    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.socket.http3.fuzz.WebTransportCapsuleFuzzer",
            "--instrumentation_includes=com.ditchoom.socket.http3.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// `http3RoundTripFuzz` is the encoder-side twin: it drives Http3RoundTripFuzzer (src/jvmTest), which
// feeds the same Jazzer byte[] into the shared Http3FuzzGenerators to build a STRUCTURALLY VALID frame /
// QPACK header list, then asserts `encode → decode` returns it unchanged. Where http3CodecFuzz hunts
// untyped decoder crashes, this hunts wire-format bijection breaks (encode/decode disagreement, lossy
// round-trips). Same dormancy + corpus discipline as above; separate committed seed corpus.
val http3RoundTripCorpusDir = projectDir.resolve("fuzz/corpus/http3-roundtrip")
val http3RoundTripWorkDir = layout.buildDirectory.dir("fuzz/http3-roundtrip")

tasks.register<JavaExec>("http3RoundTripFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of the HTTP/3 + QPACK encode→decode round-trip " +
        "(Http3RoundTripFuzzer). Configure runtime with -PquicFuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + http3JazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("quicFuzzSeconds").orElse("60")
    val corpusDir = http3RoundTripCorpusDir
    val workDir = http3RoundTripWorkDir

    doFirst {
        corpusDir.mkdirs()
        workDir
            .get()
            .asFile
            .resolve("corpus")
            .mkdirs()
    }

    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.socket.http3.fuzz.Http3RoundTripFuzzer",
            "--instrumentation_includes=com.ditchoom.socket.http3.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// --- h3spec conformance server (Phase 2 STEP 2) ------------------------------------------------
// `h3specServer` runs the PRODUCTION withHttp3Server (H3SpecServerMain, src/jvmTest) so the external
// h3spec client (github.com/kazu-yamamoto/h3spec) can probe it and externally prove the Phase-0/STEP-1
// typed Http3Violation error codes — the inverse of the aioquic docker-interop, where WE are the client.
// The QUIC transport needs :socket-quic-quiche's native lib on the classpath, so this stages it exactly
// like the jvmTest task does (the afterEvaluate block above). Driven by socket-http3/h3spec/run-h3spec.sh.
//
// NOTE: this is staged-but-dormant — it is wired but not run by CI (the build-linux `run-h3spec` input
// defaults false, and the whole redesign branch is buffer-blocked until buffer 5.13.2 publishes to
// Central). Run it locally via socket-http3/h3spec/run-h3spec.sh once Docker + a built quiche native exist.
afterEvaluate {
    val quicProject = project(":socket-quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks.register<JavaExec>("h3specServer") {
        group = "verification"
        description = "Run the production withHttp3Server (H3SpecServerMain) for the external h3spec " +
            "conformance client. Configure via env H3SPEC_PORT/H3SPEC_CERT/H3SPEC_KEY/H3SPEC_QPACK_CAPACITY."
        dependsOn("jvmTestClasses")
        dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))

        // Reuse the jvm test compilation's output + runtime deps (which include withHttp3Server and the
        // QuicTlsConfig types), plus the staged quiche native resources the FFM backend loads at runtime —
        // mirroring how the jvmTest task is wired above. Built WITHOUT referencing the jvmTest *task*, so
        // launching the server doesn't first run the whole suite.
        val jvmTestCompilation = kotlin.jvm().compilations["test"]
        classpath =
            files(
                jvmTestCompilation.output.allOutputs,
                jvmTestCompilation.runtimeDependencyFiles,
                stagedNatives,
            )
        mainClass.set("com.ditchoom.socket.http3.h3spec.H3SpecServerMain")
        // Default cert paths (testcerts/cert.{crt,key}) resolve relative to the module dir.
        workingDir = projectDir
    }
}

// Lincheck model checking runs in its own task, on a JVM with no other agent (see the root build's `lincheckTest`):
// jvmTest leaves the *Lincheck* classes out, and `lincheckTest` runs them alone.
val lincheckTest by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    val jvmTestTask = tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest")
    testClassesDirs = files(jvmTestTask.map { it.testClassesDirs })
    classpath = files(jvmTestTask.map { it.classpath })
    filter { includeTestsMatching("*Lincheck*") }
}
// The allocation gates run in a JVM of their own: C2 removes an object only where it inlines the call it is passed to, and
// a call site that earlier tests' fakes reached in the same JVM is no longer inlined (HotSpot inlines the profile's
// types), so jvmTest's other classes would set what a gate counts. `http3AllocationTest` runs them after jvmTest.
val http3AllocationGates = "com.ditchoom.socket.http3.*AllocationTest"
val http3AllocationTest by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Runs HTTP/3's allocation gates in a JVM no other test class profiled"
    group = "verification"
    val jvmTestTask = tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest")
    dependsOn("jvmTestClasses", ":socket-quic-quiche:stageQuicheNativeResources")
    testClassesDirs = files(jvmTestTask.map { it.testClassesDirs })
    classpath = files(Callable { jvmTestTask.get().classpath })
    javaLauncher.set(jvmTestTask.flatMap { it.javaLauncher })
    // jvmTest's flags and properties but its flight lane and the coroutine probes: the gates measure the production path.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val test = jvmTestTask.get()
            test.jvmArgs.orEmpty() +
                test.systemProperties
                    .filterKeys { !it.startsWith("core.flight.") && it != "core.coroutines.dump" && it != "kotlinx.coroutines.debug" }
                    .map { (key, value) -> "-D$key=$value" }
        },
    )
    doFirst { environment(jvmTestTask.get().environment) }
    // Assertions turn on coroutine debug mode, which names each coroutine's thread per step: not the production path.
    systemProperty("kotlinx.coroutines.debug", "off")
    // Compiled on the calling thread (settledRounds requires it): the code a gate measures is set by its calls, not by
    // how busy the host's compiler threads are. A loaded runner's C2 queue once held a gate's caller in C1 for every round.
    jvmArgs("-Xbatch")
    filter { includeTestsMatching(http3AllocationGates) }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest").configure {
    filter {
        excludeTestsMatching("*Lincheck*")
        excludeTestsMatching(http3AllocationGates)
        isFailOnNoMatchingTests = false
    }
    finalizedBy(http3AllocationTest)
}

// Android host tests run Android's buffer on a desktop JVM, which reads a direct buffer's address
// by reflection into java.nio: the encoder's unmoved copy takes that path, as QUIC's tests do.
tasks.withType<Test>().configureEach {
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}
