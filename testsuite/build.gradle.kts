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

layer(LayerGroup.Support) {
    // the test helpers (TestHelpers capture helpers, trace model) the suites are written over; api
    mayUse(":testkit")
}

// :testsuite holds the stack's cross-module conformance suites (the abstract `*TestSuite`
// classes) plus the shared test harness, in MAIN source sets so consumers can extend them from their
// own per-platform test source sets. Kotlin expect/actual can't cross module boundaries, so the
// harness `expect`s and their per-platform `actual`s live here together (commonJvm/linux/apple).
// PUBLISHED to Maven Central since W7 (RFC_DETERMINISTIC_SIMULATION §8) so consumers can drive the
// container harness via `withNetworkHarness` from their own `commonTest` — consumers depend on it as
// `testImplementation` only (test-support library; never a main-code dependency). Two families today:
//   - QUIC backend conformance (the `Quic*TestSuite`s): extended by :quic-quiche's test
//     source sets on every platform (quiche is the sole QUIC backend — jvm/android/linux/apple).
//     These drive only the public entry points (connectQuic/serveQuic).
//   - WebTransport conformance (`WebTransportTestSuite`): extended by :webtransport's native
//     test source sets. Drives the PUBLIC h3 server (bindHttp3) + the PUBLIC neutral client
//     (connectWebTransport) — never any http3 codec internals, so http3's white-box
//     tests (the internal-codec Http3LoopbackServer) deliberately stay in :http3's own
//     commonTest rather than moving here.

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

kotlin {
    jvmToolchain(25)

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    // Linux quiche-backend consumers (host-gated like :quic-quiche).
    if (linuxTargets) {
        linuxX64()
        linuxArm64()
    }

    // Apple targets — host-gated, since they only build on macOS.
    if (appleTargets) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        // The suites check the stream seam HTTP/3 is written on next to the verbs.
        all {
            languageSettings.optIn("com.ditchoom.quic.InternalQuicApi")
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        commonMain.dependencies {
            // The suites drive QUIC through the public entry points (connectQuic/serveQuic),
            // which live in :quic. No cycle: its *main* code never depends on this test-support
            // module (only its *test* source sets do).
            api(project(":quic-quiche"))
            // WebTransport conformance suite: the PUBLIC h3 server (bindHttp3) lives in
            // :http3, and the PUBLIC neutral client (connectWebTransport) in
            // :webtransport. webtransport's http3Main pulls http3 as
            // `implementation` (not exposed transitively), so http3 is named explicitly here.
            // Both build a superset of this module's targets (jvm/android/linux/apple), so they resolve
            // on every target. Still test-scope-only for consumers → no main-code cycle.
            api(project(":http3"))
            api(project(":webtransport"))
            // Neutral trace model (TraceSink) referenced by TestHelpers' capture helpers
            // (RFC unified-harness P0).
            api(project(":testkit"))
            // Shared-port suite (RFC 9443): the QUIC listener under test rides a UDP socket bound and
            // demultiplexed by :udp, so the suite needs it on EVERY target, not just the jvm
            // sidecar below. This widens nothing in practice — every platform that runs these suites
            // already resolves :udp transitively through the quiche backend.
            api(project(":udp"))
            // The harness suites dial and serve TCP (the toxiproxy client, the controller), and run TCP conformance scenarios.
            api(project(":tcp"))
            api(libs.buffer)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.coroutines.test)
            // kotlin.test in a MAIN source set: the umbrella `kotlin("test")` doesn't pull the
            // common `@Test` annotation artifact the way a test source set does, so add it explicitly.
            api(kotlin("test"))
            api(kotlin("test-annotations-common"))
        }

        // jvm + android share the JVM-flavoured harness actuals (mirrors :quic-quiche).
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                // kotlin.test.Test on JVM aliases org.junit.Test; a MAIN source set doesn't get the
                // framework auto-wired (that's test-source-set magic), so add junit explicitly. Native
                // (linux/apple) has kotlin.test bundled in the platform libs.
                api(kotlin("test-junit"))
            }
        }
        jvmMain.get().dependsOn(commonJvmMain)
        jvmMain.dependencies {
            // udp-toxi sidecar (jvmMain-only): the relay's UDP data plane dogfoods :udp's
            // UdpSocket (ReadBuffer/WriteBuffer at the boundary, no ByteArray) exactly as the controller
            // dogfoods TcpListener. JVM-only — the sidecar ships as a docker image built by udpToxiJar;
            // Android never runs it, so this never widens the android/native published surface.
            implementation(project(":udp"))
        }
        androidMain.get().dependsOn(commonJvmMain)
        androidMain.dependencies {
            // buffer-android doesn't declare atomicfu in its metadata; the QUIC StateFlow path needs
            // it at runtime on Android (see :quic-quiche for the full note).
            implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
        }
    }
}

android {
    compileSdk = 37
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.testsuite"
    // The Android unit-test JVM has android.jar's stubs, not a device: every framework method throws "not mocked"
    // unless it answers its default. The core's loop opens a system-trace section each pass (android.os.Trace), and
    // a pass that throws stops the loop, so every QUIC connect here would end as CoreLoopsClosed.
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

// NetworkHarnessTests' quicEcho scenario stands up a real quiche client, which on JDK 21+ loads
// libquiche via FFM as a classloader resource under META-INF/native/<platform>/. :quic-quiche
// stages those natives onto its OWN jvmTest classpath but doesn't export them to dependents (they're
// not in the base jvmJar), so reuse the same staged dir here and depend on its staging task — exactly
// as :http3 and :webtransport do for jvmTest. Without it, this module's jvmTest (never
// run in CI before #500) failed with "FFM is the required quiche backend on JDK 21+ but no native lib
// could be loaded" the first time it ran with the harness up.
//
// The Android UNIT-test task (testDebugUnitTest / testReleaseUnitTest) needs the same: it is the same
// commonTest running on the host JVM, and the first CI run that executed it (#501, run 3) died in
// `ExceptionInInitializerError <- NativeLibLoader` on that exact scenario. AGP's `AndroidUnitTest` is a
// Gradle `Test`, so one `withType` match covers both; `matching` + `configureEach` is lazy, so AGP's
// variant tasks are covered whenever they are registered. (:http3's second staging block wires
// its `h3specServer` JavaExec, not its Android unit tests — there is no earlier precedent for this.)
afterEvaluate {
    val quicProject = project(":quic-quiche")
    val stagedNatives = quicProject.layout.buildDirectory.dir("generated-native-resources/jvmMain")
    tasks
        .withType<org.gradle.api.tasks.testing.Test>()
        .matching { it.name == "jvmTest" || it.name == "mainThreadSafetyTest" || it.name.matches(Regex("test\\w*UnitTest")) }
        .configureEach {
            dependsOn(quicProject.tasks.named("stageQuicheNativeResources"))
            classpath += files(stagedNatives)
        }
    // The TCP natives too, as an application has them with its tcp-natives-<host> artifact: without the library on the
    // classpath a first TCP open loads nothing, and the main-thread suite could not see a load on the caller's thread.
    val tcpNatives = project(":tcp-natives")
    tasks
        .withType<org.gradle.api.tasks.testing.Test>()
        .matching { it.name == "jvmTest" || it.name == "mainThreadSafetyTest" }
        .configureEach {
            dependsOn(tcpNatives.tasks.named("stageTcpnatNativeResources"))
            classpath += files(tcpNatives.layout.buildDirectory.dir("generated-native-resources/jvmMain"))
        }
}

// The JVM flags every QUIC module already gives its test JVMs (:quic-quiche): FFM native access for quiche on JDK 21+, and --add-opens java.base/java.nio
// for reflective direct-ByteBuffer address access. jvmTest gets by without the latter, but the Android
// UNIT-test JVM runs the buffer library's *Android* variant on the host JDK, whose
// `AndroidBufferHelper.getAddressField` reflects on `java.nio.Buffer.address` — the module system
// blocks that (`InaccessibleObjectException … does not "opens java.nio"`), which is where #501 run 3's
// follow-up failed once the natives were on the classpath.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}

// Main-thread safety: every public operation, called from a UI-like thread, must suspend rather than
// block it (the Android main thread, a desktop UI thread, Dispatchers.Main). BlockHound enforces it:
// the `*MainThreadSafety*` tests drive the public APIs from a single-thread dispatcher BlockHound marks
// non-blocking, so a blocking call on it (file or socket I/O, a park, a native library load, a DNS
// lookup) fails with the stack that made it.
//
// Its own task, the way :lincheckTest is: BlockHound is a Java agent that retransforms JDK classes, and
// Lincheck fails open under any other agent, so neither may share a JVM with the other or with jvmTest.
// forkEvery = 1 gives every test class a fresh JVM, so each one is the FIRST use of what it drives —
// the QUIC classes cover the one-time native library extraction and load, which a warm JVM would hide.
val blockHoundVersion = providers.gradleProperty("blockHoundVersion").get()
kotlin.sourceSets.named("jvmTest") {
    dependencies {
        // The tables of every failure (`failures/`): the modules whose failures no suite here needs, and reflection to make one of each.
        implementation(project(":file"))
        implementation(project(":http"))
        implementation(project(":http-tunnel"))
        implementation(kotlin("reflect"))
        implementation("io.projectreactor.tools:blockhound:$blockHoundVersion")
        // CoroutinesBlockHoundIntegration: teaches BlockHound the coroutine scheduler's own parking.
        implementation(libs.kotlinx.coroutines.debug)
    }
}
val mainThreadSafetyTest =
    tasks.register<Test>("mainThreadSafetyTest") {
        description = "Calls every public API from a non-blocking, main-like thread under BlockHound"
        group = "verification"
        dependsOn("compileTestKotlinJvm")
        forkEvery = 1
        // BlockHound installs itself as an agent at runtime and adds methods to the classes it
        // instruments; JDK 21 refuses both unless told otherwise.
        jvmArgs("-XX:+EnableDynamicAgentLoading", "-XX:+AllowRedefinitionToAddDeleteMethods")
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }
afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    mainThreadSafetyTest.configure {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        // By file name too: with forkEvery = 1 a filter alone gives every class it does not match a JVM that runs nothing.
        include("**/*MainThreadSafety*.class")
        filter { includeTestsMatching("*MainThreadSafety*") }
    }
    jvmTestTask.filter {
        excludeTestsMatching("*MainThreadSafety*")
        isFailOnNoMatchingTests = false
    }
}

// --- Publishing (W7, RFC_DETERMINISTIC_SIMULATION §8) ---
// Mirrors :quic-quiche's block exactly. Publishing this module is what lets a consumer's
// commonTest depend on com.ditchoom:testsuite from Central and call withNetworkHarness
// against the GHCR-published harness stack (test-harness/harness-consumer.yml) — the #188 lesson:
// every consumer-facing artifact must also ride the validate-artifacts.yaml merge/validation loop.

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

// ─── controllerJar ────────────────────────────────────────────────────
// Runnable fat jar of the W6 harness control-plane controller (jvmMain
// `HarnessController` — RFC_DETERMINISTIC_SIMULATION §7), modeled on
// :quic-quiche's quicEchoJar. Output:
// test-harness/controller/harness-controller.jar, where the controller
// service's Dockerfile COPYs it. Wired as a dependsOn of the root
// `harnessUp` so `docker compose up` always sees a jar that matches the
// current source.
//
// Why a fat jar and not a thin jar + classpath script: Docker runs a single
// `java -jar` with zero host knowledge (same rationale as quicEchoJar).
tasks.register<Jar>("controllerJar") {
    group = "build"
    description =
        "Build a runnable fat jar of the harness controller for test-harness/controller. " +
        "Output: test-harness/controller/harness-controller.jar"

    val mainCompilation = kotlin.jvm().compilations.getByName("main")
    dependsOn(mainCompilation.compileTaskProvider)
    // runtimeDependencyFiles carries the buildable project-dependency jars;
    // depending on the FileCollection itself makes Gradle build them first.
    dependsOn(mainCompilation.runtimeDependencyFiles)

    archiveBaseName.set("harness-controller")
    archiveVersion.set("")
    destinationDirectory.set(rootProject.projectDir.resolve("test-harness/controller"))

    manifest {
        attributes(
            "Main-Class" to "com.ditchoom.testsuite.controller.HarnessControllerKt",
            // Dep jars (e.g. quic) are multi-release; preserve that.
            "Multi-Release" to "true",
        )
    }

    from(mainCompilation.output.allOutputs)
    // Unpack every runtime dep jar so the result is `java -jar`-able. Duplicate
    // META-INF entries would break the jar; EXCLUDE keeps the first occurrence.
    from({
        mainCompilation.runtimeDependencyFiles.files
            .filter { it.isFile && it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    // Drop signing metadata from upstream jars — fat-jar invalidates signatures.
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST", "module-info.class")
}

// ─── udpToxiJar ────────────────────────────────────────────────────────
// Runnable fat jar of the udp-toxi relay sidecar (jvmMain `UdpToxiServer` —
// RFC_UNIFIED_NETWORK_TEST_HARNESS §5). Identical shape to controllerJar; output:
// test-harness/udp-toxi/udp-toxi.jar, where the udp-toxi service's Dockerfile COPYs
// it. Wired as a dependsOn of the root `harnessUp` so `docker compose up` always
// sees a jar matching the current source.
//
// Arch-neutral (pure JVM: TCP control plane on TcpListener, UDP data plane on
// :udp's NIO channel, no natives loaded), so the one jar runs under both
// halves of the eclipse-temurin multi-arch base image.
tasks.register<Jar>("udpToxiJar") {
    group = "build"
    description =
        "Build a runnable fat jar of the udp-toxi relay for test-harness/udp-toxi. " +
        "Output: test-harness/udp-toxi/udp-toxi.jar"

    val mainCompilation = kotlin.jvm().compilations.getByName("main")
    dependsOn(mainCompilation.compileTaskProvider)
    dependsOn(mainCompilation.runtimeDependencyFiles)

    archiveBaseName.set("udp-toxi")
    archiveVersion.set("")
    destinationDirectory.set(rootProject.projectDir.resolve("test-harness/udp-toxi"))

    manifest {
        attributes(
            "Main-Class" to "com.ditchoom.testsuite.udptoxi.UdpToxiServerKt",
            "Multi-Release" to "true",
        )
    }

    from(mainCompilation.output.allOutputs)
    from({
        mainCompilation.runtimeDependencyFiles.files
            .filter { it.isFile && it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST", "module-info.class")
}
