import com.ditchoom.conventions.LayerGroup
import com.ditchoom.conventions.UnpackCommonKlibs
import com.ditchoom.conventions.lincheckPart
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Callable

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Protocols) {
    // the HTTP message and codec types HTTP/3 speaks; api
    mayUse(":http-core")
    // the neutral WebTransport session this module implements over Extended CONNECT; api
    mayUse(":webtransport")
}

// :http3 (com.ditchoom:http3, package com.ditchoom.http.h3): HTTP/3 (RFC 9114) and QPACK (RFC 9204). The wire (frames,
// SETTINGS, error codes, field sections, QPACK's encoder and decoder, @InternalHttpApi) is the package itself; the
// client, the server and WebTransport's HTTP/3 side are its `.client`, `.server` and `.webtransport` packages, which run
// on :quic. This module was :http3 (the wire) and :socket-http3 (the runtime) until 5.0.
//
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
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.android")
            includeGroupAndSubgroups("com.google")
        }
    }
    mavenCentral()
}

// HTTP/3 on :quic-quiche: the stream reader, the Http3Connection client, the server and WebTransport, over :http3's
// frames and QPACK. Pure Kotlin (no platform actuals of its own); it
// rides on :quic-quiche's multiplatform QuicConnection and its streams.
//
// Targets mirror :quic-quiche's host-gated matrix exactly: because commonMain
// `api`-depends on :quic-quiche, both modules must expose the SAME target set per host
// or dependency resolution fails. So Apple targets are declared only when `appleTargets` and the
// Linux-native targets only when `linuxTargets` — the same guards :quic-quiche uses.

/** HTTP/3's allocation gates: src/allocationGateTest, counted by each platform's own platformAllocationGate. */
val http3AllocationGateClass = "com.ditchoom.http.h3.Http3AllocationGates"

kotlin {
    jvmToolchain(25)
    explicitApi()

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
        // :quic-quiche (gap-tested), so the live interop/loopback suites have no wasmJs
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
        // Apple QUIC is Cloudflare quiche, provided transitively via
        // :quic-quiche, whose Quiche cinterop klib EMBEDS libquiche.a and carries the Apple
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
        // :quic-quiche Quiche klib's embedded libquiche.a (Gap A) — the old repo-absolute
        // whole-archive here is redundant and removed. BoringSSL is contributed transitively by the
        // base :socket: cinterop's staticLibraries, as before.
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        // HTTP/3 and WebTransport read and write streams through the QUIC stream seam.
        // The frame and QPACK codecs are the HTTP family's own (:http3).
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.trace.InternalTraceApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.quic.InternalQuicApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            // The frame and capsule encoders state their sizes as a QUIC stream writer reads them.
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        // The virtual pair of :quic-quiche's tests takes a standby source, a type for engines. Production sources opt in where they use one.
        matching { it.name.endsWith("Test") }.configureEach { languageSettings.optIn("com.ditchoom.sansio.EngineApi") }
        commonMain.dependencies {
            // The contract only: HTTP/3 takes the engine at the call site (connectHttp3(engine, ...)).
            api(project(":quic"))
            api(project(":http-core"))
            api(project(":webtransport"))
            // A UDP tunnel (RFC 9298) is a :udp channel on the client, and a :udp socket on the proxy.
            api(project(":udp"))
            api(libs.buffer)
            api(libs.buffer.codec)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest {
            // The HTTP/3 loopback suite + its in-process server and hand-rolled frame codec live in a
            // standalone srcDir (not plain src/commonTest), the pattern :webtransport's browserInterop uses.
            // The on-device androidInstrumentedTest shares commonTest's tree, so it compiles the same files.
            kotlin.srcDir("src/loopbackShared/kotlin")
            kotlin.srcDir("src/handwrittenCodec/kotlin")
            // The fake streams the send rig needs, shared the same way.
            kotlin.srcDir("src/seamFakes/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.test)
                // Typed skip reporting (SkipReason / recordSkip). Test-scope only, and no cycle:
                // :testkit depends on root `:` alone. This is also why the Apple simulator
                // gate no longer needs a hand-mirrored copy of :testsuite's — that module
                // `api`s :http3, so depending on IT would be a cycle; :testkit is the
                // shared ancestor both can see.
                implementation(project(":testkit"))
                // The conformance table kit (ConformanceTable, Ledger) the QPACK RFC 9204 table is written on.
                implementation(project(":sans-io-testkit"))
                // WaitSuite: the scenarios in which a wait must have one end, which OneWaitTests's rows are the first of.
                implementation(project(":io-testkit"))
                // The rules of a request's fields every HTTP version answers the same (h2spec's 8.1.2 rows, moved down); this module runs them.
                implementation(project(":http-testkit"))
                // The engine the loopback suites pass, with the cinterop klib the native test binaries link.
                implementation(project(":quic-quiche"))
                // The public door the loopback suite opens the client with (withHttp3), compiled on every platform it runs on.
                implementation(project(":http-quic"))
            }
        }
        // The 0-RTT tests bind the server's UDP socket themselves, to drop the client's Handshake packets.
        // HTTP/3's send of a body chunk with no transport under it, which every platform's allocation gate counts.
        jvmTest.get().kotlin.srcDir("src/http3SendRig/kotlin")
        // The allocation gates on Kotlin/Native, counted by the collector's heap account; the counting is shared with
        // quic's gates.
        // Every layer's observer on one connection and one config (AllLayersStackedSuite): the transports below HTTP/3 are
        // the other modules' public entry points, so the suite sees them as test dependencies only (jvm and native).
        for (stacked in listOf("jvmTest", "nativeTest")) {
            findByName(stacked)?.apply {
                kotlin.srcDir("src/stackShared/kotlin")
                kotlin.srcDir("../tcp/src/commonTestSupport/kotlin/com/ditchoom/tcp")
                // The rows of a compressed answer, which :http runs over HTTP/1.1 and HTTP/2.
                kotlin.srcDir("../http/src/wholeResponse/kotlin")
                dependencies {
                    implementation(project(":tcp"))
                    implementation(project(":http"))
                    implementation(project(":http2"))
                    implementation(project(":io-testkit"))
                    implementation(project(":udp"))
                    implementation(libs.buffer.compression)
                }
            }
        }
        findByName("nativeTest")?.kotlin?.apply {
            srcDir("src/allocationGateTest/kotlin")
            srcDir("src/http3SendRig/kotlin")
            srcDir("../quic-quiche/src/allocationCountTest/kotlin")
            srcDir("../quic-quiche/src/allocationCountNativeTest/kotlin")
        }
        jvmTest.dependencies {
            // VirtualPair: HTTP/3 over real quiche on a virtual clock (the QUIC core's own L2 substrate).
            implementation(project(":quic-quiche-testfixture"))
            implementation(project(":udp"))
            // recordedTest / recordedBlocking dump every coroutine of a failed test through DebugProbes when it is on the classpath.
            implementation(libs.kotlinx.coroutines.debug)
            // Model checks of the lock-free WebTransport session state, run by `lincheckTest` alone.
            implementation(libs.lincheck)
        }
        // Android instrumented (on-device) HTTP/3 loopback conformance — the 27-test parity gap vs
        // JVM/Linux/Apple. Android runs the same quiche backing as the JVM; the quiche JNI `.so` merges
        // into the test APK transitively from :quic-quiche's androidMain/jniLibs. The shared suite compiles in through the srcDir; coroutines-test + the
        // AndroidJUnit runner come with the shared convention (root build.gradle.kts): androidInstrumentedTest shares
        // commonTest's source-set tree, so the loopback suite, the handwritten codec and the fakes compile in with it.
        val androidInstrumentedTest by getting {
            // The allocation gates on ART, counted by ART's allocation counter; run alone (see testInstrumentationRunnerArguments).
            kotlin.srcDir("src/allocationGateTest/kotlin")
            kotlin.srcDir("src/http3SendRig/kotlin")
            kotlin.srcDir("../quic-quiche/src/allocationCountTest/kotlin")
            kotlin.srcDir("../quic-quiche/src/allocationCountArtTest/kotlin")
        }
    }
}

// VirtualPair and the core it drives are `internal` to :quic-quiche; the HTTP/3 JVM tests see them as friends (a friend path,
// through the task's property so the absolute paths are not a build-cache input).
evaluationDependsOn(":quic-quiche-testfixture")
kotlin.targets
    .getByName("jvm")
    .compilations
    .getByName("test")
    .compileTaskProvider
    .configure {
        (this as org.jetbrains.kotlin.gradle.tasks.KotlinCompile).friendPaths.from(
            project(":quic-quiche-testfixture").extra["friendClasses"],
        )
    }

// Third-party notice: the QPACK static table (RFC 9204 Appendix A) is copied from an IETF RFC (code components, Revised BSD), and its licence travels with the artifact:
// META-INF/third-party/http3/ietf-rfc.md in the jar and the aar, and `ThirdPartyNotices.TEXTS` in the klibs (see GenerateThirdPartyNoticeHolder).
val thirdPartyNoticesDir = layout.buildDirectory.dir("generated/third-party-notices")
val syncThirdPartyNotices by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md")) { into("META-INF/third-party/http3") }
    into(thirdPartyNoticesDir)
}
val thirdPartyNoticeFiles = files(thirdPartyNoticesDir).builtBy(syncThirdPartyNotices)
// AGP's source set does not carry a file collection's task dependency: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(syncThirdPartyNotices) }
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/nativeMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(rootProject.file("THIRD_PARTY_NOTICES/ietf-rfc.md"))
    artifactId.set("http3")
    packageName.set("com.ditchoom.http.h3")
    about.set("The licence of the QPACK static table (RFC 9204 Appendix A).")
    outputDir.set(thirdPartyNoticeHolderDir)
}
kotlin.sourceSets.named("commonMain") { resources.srcDir(thirdPartyNoticeFiles) }
kotlin.sourceSets.matching { it.name == "nativeMain" }.configureEach {
    kotlin.srcDir(generateThirdPartyNoticeHolder.map { thirdPartyNoticeHolderDir })
}

android {
    compileSdk = 37
    // AGP 9 + legacy-DSL opt-out: reach the source set via the new DSL interface (the
    // `sourceSets[...]` Kotlin accessor casts to the removed old API). Mirrors :quic.
    (this as com.android.build.api.dsl.LibraryExtension).sourceSets.getByName("main").apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
    }
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .resources
        .srcDir(thirdPartyNoticeFiles)
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The allocation gates measure one device at a time, run alone with `am instrument -e class`, never in connectedAndroidTest.
        testInstrumentationRunnerArguments["notClass"] = http3AllocationGateClass
    }
    namespace = "com.ditchoom.http.h3"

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

// The live HTTP/3 interop test (Http3PublicEndpointInteropTests) needs :quic-quiche's quiche
// native lib on the JVM test classpath — on JDK 21+ FFM loads `libquiche.so` as a classloader
// resource under META-INF/native/<platform>/. :quic-quiche stages those natives onto its own
// jvmTest classpath but doesn't export them to dependents, so reuse the same staged dir here and
// depend on its staging task. (Scripted unit tests don't need this — only the gated interop GET,
// which otherwise skips with "no native lib could be loaded".)
afterEvaluate {
    val quicProject = project(":quic-quiche")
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
// Coordinates come from http3/gradle.properties (artifactName=http3); the rest of
// the POM mirrors :quic. Signing + Maven Central upload only engage on a main-branch CI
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

// --- Coverage-guided fuzzing (Jazzer) ----------------------------------------
// `http3CodecFuzz` drives Http3CodecFuzzer (src/jvmTest) — the hand-rolled HTTP/3 + QPACK *decoder*,
// the module's real RFC-9114/9204 risk surface — under Jazzer/libFuzzer. The code under test is pure
// Kotlin, so unlike :quic-quiche's native header-info fuzzer this gets REAL edge coverage of the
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

/** This module and the codecs it runs on (:http3, :http-core): Jazzer separates patterns as a classpath. */
val http3FuzzedPackages = listOf("com.ditchoom.http.h3.**", "com.ditchoom.http.**").joinToString(File.pathSeparator)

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
            "--target_class=com.ditchoom.http.h3.fuzz.Http3CodecFuzzer",
            "--instrumentation_includes=$http3FuzzedPackages",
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
            "--target_class=com.ditchoom.http.h3.fuzz.WebTransportCapsuleFuzzer",
            "--instrumentation_includes=$http3FuzzedPackages",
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
            "--target_class=com.ditchoom.http.h3.fuzz.Http3RoundTripFuzzer",
            "--instrumentation_includes=$http3FuzzedPackages",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// --- h3spec conformance server (Phase 2 STEP 2) ------------------------------------------------
// `h3specServer` runs the PRODUCTION bindHttp3 (H3SpecServerMain, src/jvmTest) so the external
// h3spec client (github.com/kazu-yamamoto/h3spec) can probe it and externally prove the Phase-0/STEP-1
// typed Http3Violation error codes — the inverse of the aioquic docker-interop, where WE are the client.
// The QUIC transport needs :quic-quiche's native lib on the classpath, so this stages it exactly
// like the jvmTest task does (the afterEvaluate block above). Driven by http3/h3spec/run-h3spec.sh.
//
// Run by CI's Linux lane (build-linux `run-h3spec`) and locally via http3/h3spec/run-h3spec.sh (Docker + a built quiche native).
afterEvaluate {
    val quicProject = project(":quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks.register<JavaExec>("h3specServer") {
        group = "verification"
        description = "Run the production bindHttp3 (H3SpecServerMain) for the external h3spec " +
            "conformance client. Configure via env H3SPEC_PORT/H3SPEC_CERT/H3SPEC_KEY/H3SPEC_QPACK_CAPACITY."
        dependsOn("jvmTestClasses")
        dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))

        // Reuse the jvm test compilation's output + runtime deps (which include bindHttp3 and the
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
        mainClass.set("com.ditchoom.http.h3.h3spec.H3SpecServerMain")
        // Default cert paths (testcerts/cert.{crt,key}) resolve relative to the module dir.
        workingDir = projectDir
    }
    // Everything h3specServer runs on, without the server: run-h3spec.sh builds this first, so its limit for "the server is ready" counts no build.
    tasks.register("h3specServerClasses") {
        group = "verification"
        description = "Build what h3specServer needs, without starting it."
        dependsOn("jvmTestClasses")
        dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))
        dependsOn(kotlin.jvm().compilations["test"].runtimeDependencyFiles)
    }
}

// --- The server a real browser dials (webtransport/scripts/browser-interop.sh) ---------------------
// The script runs BrowserInteropServerMain (src/jvmTest) as a process of its own, with these arguments for `java`, so it knows the server's pid
// and Gradle is free for the browser tests meanwhile.
kotlin.sourceSets.named("jvmTest") { kotlin.srcDir("../webtransport/src/browserInteropShared/kotlin") }
afterEvaluate {
    val quicProject = project(":quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks.register("browserInteropServerArgs") {
        group = "verification"
        description = "Writes the `java` argument file that starts the browser interop server (build/browser-interop/server.args)"
        dependsOn("jvmTestClasses", quicProject.tasks.named("stageQuicheNativeResources"))
        val jvmTestCompilation = kotlin.jvm().compilations["test"]
        val serverClasspath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles, stagedNatives)
        val argsFile = layout.buildDirectory.file("browser-interop/server.args")
        inputs.files(serverClasspath)
        outputs.file(argsFile)
        doLast {
            argsFile.get().asFile.writeText(
                "--enable-native-access=ALL-UNNAMED\n-cp\n\"${serverClasspath.asPath}\"\ncom.ditchoom.http.h3.browser.BrowserInteropServerMain\n",
            )
        }
    }
}

// Lincheck model checking runs in its own task, on a JVM with no other agent (see the root build's `lincheckTest`):
// jvmTest leaves the *Lincheck* classes out, and `lincheckTest` runs them alone.
val lincheckTest by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    // Callable, not a provider mapped from the jvmTest task: a mapped provider makes this task depend on jvmTest itself, which then ran
    // every http3 test (the foreign-server ones included, red where no aioquic runs) for 19 minutes before the first model check.
    val jvmTestTask = tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest")
    dependsOn("jvmTestClasses", ":quic-quiche:stageQuicheNativeResources")
    testClassesDirs = files(Callable { jvmTestTask.get().testClassesDirs })
    classpath = files(Callable { jvmTestTask.get().classpath })
    filter { includeTestsMatching("*Lincheck*") }
    lincheckPart("http3")
}
// The allocation gates run in a JVM of their own: C2 removes an object only where it inlines the call it is passed to, and
// a call site that earlier tests' fakes reached in the same JVM is no longer inlined (HotSpot inlines the profile's
// types), so jvmTest's other classes would set what a gate counts. `http3AllocationTest` runs them after jvmTest.
val http3AllocationGates = "com.ditchoom.http.h3.*AllocationTest"

/** Whether a gate takes jvmTest's property [key]: not its flight lane, its leak kit, its loop guard (a sampler thread) or its coroutine probes. */
fun gateTakes(key: String): Boolean =
    !key.startsWith("core.flight.") &&
        !key.startsWith("leakkit.") &&
        key != "core.loop.guard" &&
        key != "core.coroutines.dump" &&
        key != "kotlinx.coroutines.debug"

fun org.gradle.api.tasks.testing.Test.configureHttp3Gate(gates: String = http3AllocationGates) {
    group = "verification"
    val jvmTestTask = tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest")
    dependsOn("jvmTestClasses", ":quic-quiche:stageQuicheNativeResources")
    testClassesDirs = files(Callable { jvmTestTask.get().testClassesDirs })
    classpath = files(Callable { jvmTestTask.get().classpath })
    javaLauncher.set(provider { jvmTestTask.get().javaLauncher.get() })
    // jvmTest's flags and properties but its flight lane and the coroutine probes: the gates measure the production path.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val test = jvmTestTask.get()
            test.jvmArgs.orEmpty() +
                test.systemProperties
                    .filterKeys(::gateTakes)
                    .map { (key, value) -> "-D$key=$value" }
        },
    )
    doFirst { environment(jvmTestTask.get().environment) }
    // Assertions turn on coroutine debug mode, which names each coroutine's thread per step: not the production path.
    systemProperty("kotlinx.coroutines.debug", "off")
    // Compiled on the calling thread (settledRounds requires it): the code a gate measures is set by its calls, not by
    // how busy the host's compiler threads are. A loaded runner's C2 queue once held a gate's caller in C1 for every round.
    jvmArgs("-Xbatch")
    filter { includeTestsMatching(gates) }
    // Each gate in a JVM of its own: one that ran before another changed what the other counted (the lane's share, 656 B and then 712 B).
    // By file name too, or every other test class gets a JVM that runs nothing.
    forkEvery = 1
    include("**/*AllocationTest.class")
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
val http3AllocationTest by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Runs HTTP/3's allocation gates in a JVM no other test class profiled"
    configureHttp3Gate()
}
// The lane's gate with C2 off: bytes that only C2's escape analysis removes show here. The other gates are C2 gates (the WebTransport
// read gate allocates 694 B a read more on C1 and was never bound there), so only the one that names both numbers runs on C1.
val http3AllocationC1Test by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Runs HTTP/3's lane allocation gate with -XX:TieredStopAtLevel=1 (no C2)"
    configureHttp3Gate("com.ditchoom.http.h3.client.Http3LaneAllocationTest")
    jvmArgs("-XX:TieredStopAtLevel=1")
}
tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest").configure {
    filter {
        excludeTestsMatching("*Lincheck*")
        excludeTestsMatching(http3AllocationGates)
        isFailOnNoMatchingTests = false
    }
    finalizedBy(http3AllocationTest, http3AllocationC1Test)
}

// The QPACK offline-interop corpus (github.com/qpackers/qifs, MIT) at the commit the generated QpackQifVectors.kt was cut from,
// for QpackQifCorpusTest: every encoded file of every encoder decoded on the JVM (the common table carries a subset as data).
// Fetched into the build directory, checked against the pinned SHA-256, and only what the test reads is extracted.
val qifsCommit = "da52cd936b3e34dac7ac12aa8066fc57676af106"
val qifsSha256 = "2c0c04bab6ff5b8c93a6a7ce1a4fdda5f6ef158b2e1ad112e7dbca26125f3f47"
val qifsDir = layout.buildDirectory.dir("qifs")
val fetchQifs by tasks.registering {
    description = "Fetches the pinned qpackers/qifs corpus into the build directory (QpackQifCorpusTest)"
    val marker = qifsDir.map { it.file("qifs-$qifsCommit/.fetched") }
    outputs.file(marker)
    doLast {
        val dir = qifsDir.get().asFile.also { it.mkdirs() }
        val tarball = File(dir, "qifs-$qifsCommit.tar.gz")
        if (!tarball.exists()) {
            URI("https://github.com/qpackers/qifs/archive/$qifsCommit.tar.gz").toURL().openStream().use { input ->
                tarball.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        tarball.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) digest.update(buffer, 0, read)
        }
        val actual = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        if (actual != qifsSha256) {
            tarball.delete()
            throw GradleException("qifs SHA256 mismatch: expected $qifsSha256, got $actual")
        }
        val root = "qifs-$qifsCommit"
        val extracted =
            ProcessBuilder("tar", "xzf", tarball.name, "$root/qifs", "$root/encoded/qpack-05", "$root/encoded/errors", "$root/LICENSE.md")
                .directory(dir)
                .inheritIO()
                .start()
                .waitFor()
        if (extracted != 0) throw GradleException("tar failed extracting the qifs corpus: $extracted")
        marker.get().asFile.writeText(qifsSha256)
    }
}
tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest").configure {
    dependsOn(fetchQifs)
    systemProperty(
        "qifs.dir",
        qifsDir
            .get()
            .asFile
            .resolve("qifs-$qifsCommit")
            .absolutePath,
    )
}

// The guarded WebTransport stream read and datagram lend again with C2 off, as :quic's and :file's jvmAllocationC1Test: a 0 B pass that
// only C2's escape analysis earns (the lease's number, the block's receiver) shows here as bytes, as on a cold JVM or Android's interpreter.
// Part of `check`.
val jvmAllocationC1Test by tasks.registering(org.gradle.api.tasks.testing.Test::class) {
    description = "Runs HTTP/3's allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
    group = "verification"
    val jvmTestTask = tasks.named<org.gradle.api.tasks.testing.Test>("jvmTest")
    dependsOn("jvmTestClasses", ":quic-quiche:stageQuicheNativeResources")
    testClassesDirs = files(Callable { jvmTestTask.get().testClassesDirs })
    classpath = files(Callable { jvmTestTask.get().classpath })
    javaLauncher.set(provider { jvmTestTask.get().javaLauncher.get() })
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val test = jvmTestTask.get()
            test.jvmArgs.orEmpty() +
                test.systemProperties
                    .filterKeys(::gateTakes)
                    .map { (key, value) -> "-D$key=$value" }
        },
    )
    doFirst { environment(jvmTestTask.get().environment) }
    systemProperty("kotlinx.coroutines.debug", "off")
    // -Xbatch as http3AllocationTest: a gate counts the code its calls set, not the host's load
    jvmArgs("-XX:TieredStopAtLevel=1", "-Xbatch")
    filter {
        includeTestsMatching(http3AllocationGates)
        isFailOnNoMatchingTests = false
    }
    testLogging {
        showStandardStreams = true
    }
}
tasks.named("check") { dependsOn(jvmAllocationC1Test) }

// Android host tests run Android's buffer on a desktop JVM, which reads a direct buffer's address
// by reflection into java.nio: the encoder's unmoved copy takes that path, as QUIC's tests do.
tasks.withType<Test>().configureEach {
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}

// KSP-for-main: run the buffer-codec processor once on the common metadata compilation so the
// generated declarative codecs land in commonMain and every target compilation sees the same
// symbols (the KSP2 common-multiplatform shape; per-target runs would scatter sources). Mirrors
// buffer's own buffer-codec-test wiring.
dependencies {
    add("kspCommonMainMetadata", libs.buffer.codec.processor)
    add("kspCommonMainMetadata", libs.buffer.codec)
}

// What the processor reads beside this module's sources: the common klibs of the buffer library, and of no project of this build. The
// plugin hands it commonMain's metadata class path, for which each project on it builds the metadata of ALL its source sets: the native
// ones with their commonized cinterops, and the C libraries under those. Every compile of this module and its ktlint wait for the
// processor, so once this module took `api(project(":udp"))`, the lint job, the consumer projects and h3specServer built liburing for
// arm64, which needs a cross compiler. A wire message is written in buffer's types and this module's own, and needs none of that. The root
// build fails any task graph in which a JVM compile or a lint waits for a cinterop ("nativeFreeGraph").
val codecLibraries by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "kotlin-metadata"))
        attribute(
            org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.attribute,
            org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.common,
        )
    }
}
dependencies {
    codecLibraries(libs.buffer)
    codecLibraries(libs.buffer.codec)
    codecLibraries(kotlin("stdlib"))
}
val unpackCodecLibraries by tasks.registering(UnpackCommonKlibs::class) {
    metadataJars.from(codecLibraries)
    outputDir.set(layout.buildDirectory.dir("codec-libraries"))
}
// When all is evaluated: the plugin registers the task, and fills the same property, later than this project's afterEvaluate.
gradle.projectsEvaluated {
    tasks.named<com.google.devtools.ksp.gradle.KspAATask>("kspCommonMainKotlinMetadata") {
        val markers =
            listOf(
                "http-core/src/commonMain/kotlin/com/ditchoom/http/ExperimentalHttpApi.kt",
                "http-core/src/commonMain/kotlin/com/ditchoom/http/InternalHttpApi.kt",
                "outcome/src/commonMain/kotlin/com/ditchoom/outcome/Value.kt",
            ).map { rootProject.file(it) }
        markers.forEach { check(it.isFile) { "$it is gone: name the marker's new place here" } }
        val klibs =
            codecLibraries.elements.zip(unpackCodecLibraries.flatMap { it.outputDir }) { jars, dir ->
                jars.map { File(dir.asFile, UnpackCommonKlibs.klibOf(it.asFile)) }.filter { it.isDirectory }
            }
        kspConfig.libraries.setFrom(files(klibs).builtBy(unpackCodecLibraries))
        // The other modules' markers on the messages, as sources. The processor leaves out, without a word, a message with an annotation it
        // cannot resolve; the compile then misses its codec.
        kspConfig.sourceRoots.from(markers)
        kspConfig.commonSourceRoots.from(markers)
    }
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

// Publishing tasks package commonMain sources, which include the KSP-generated srcDir, so they read
// `kspCommonMainKotlinMetadata`'s output: order them after it by name (the KMP source Jars are the base `Jar` task).
tasks
    .matching {
        it.name == "sourcesJar" ||
            it.name.endsWith("SourcesJar") ||
            it.name == "javadocJar" ||
            it.name.endsWith("JavadocJar")
    }.configureEach {
        dependsOn("kspCommonMainKotlinMetadata")
    }
