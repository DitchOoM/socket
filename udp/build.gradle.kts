import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines) {
    // the owned selector loops a channel waits for readiness on, shared with TCP
    mayUse(":io-loop")
    // the datagram engine native library (qnet): its JNI and FFM bindings and the load that checks them
    mayUse(":udp-natives")
    // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is :transport-network,
    // which they do not depend on either. A new edge from one of them to either is a red build.
    runtimeNeverDependsOn(":network-monitor")
    runtimeNeverDependsOn(":transport-network")
    // UDP and QUIC are datagram transports: no runtime path of theirs, however long, may reach :tcp.
    runtimeNeverReaches(":tcp")
}

val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
// K/N targets: Apple on a macOS host, Linux on a Linux host, unless `-PappleTargets=false` /
// `-PlinuxTargets=false` (see the root build.gradle.kts).
val appleTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsMac &&
        providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)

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

// --- Native cinterop wiring (RFC Phase 3) ---
//
// Deliberately POSIX-ONLY on Linux and Network.framework-ONLY on Apple: UDP has no TLS, so unlike
// root :socket's LinuxSockets.def (which bundles BoringSSL for K/N TLS) the UDP datapath needs neither
// OpenSSL nor BoringSSL. The io_uring ring (liburing, its binding and the engine) is :io-loop's, shared with
// :tcp: this module prepares its datagram operations with :io-loop's `io_uring_prep_*` and hands them to its IoUringManager.

// Configure the Linux POSIX socket/cmsg C shims (no liburing, no OpenSSL).
fun KotlinNativeTarget.configureLinuxUdpCinterop(arch: String) {
    val systemIncludeDirs =
        if (arch == "x64") {
            listOf("/usr/include", "/usr/include/x86_64-linux-gnu")
        } else {
            val crossRoot = "/usr/aarch64-linux-gnu"
            val crossInclude = "/usr/include/aarch64-linux-gnu"
            when {
                File(crossRoot).exists() -> listOf("$crossRoot/include")
                File(crossInclude).exists() -> listOf(crossInclude)
                else -> listOf("/usr/include/aarch64-linux-gnu")
            }
        }

    compilations["main"].cinterops {
        create("UdpSockets") {
            defFile("src/nativeInterop/cinterop/UdpSockets.def")
            includeDirs(*systemIncludeDirs.toTypedArray())
        }
    }
}

// The ONE Kotlin/Native binding of qnet: the same C sources the JVM's libditchoom_qnet is built from (:udp-natives, which links neither
// quiche nor BoringSSL), compiled into this klib and nowhere else. :quic-quiche imports it from here (com.ditchoom.udp.qnet) rather than
// compiling the C into a klib of its own: two klibs defining the same C symbols would both be linked into every binary that uses both.
// On iOS qnet leaves Darwin's batched calls out (TARGET_OS_IPHONE, in qnet.c).
fun KotlinNativeTarget.configureQnetCinterop() {
    compilations["main"].cinterops {
        create("Qnet") {
            defFile("src/nativeInterop/cinterop/Qnet.def")
            includeDirs("../udp-natives/src/qnet")
            // The def includes qnet.c, which includes the rest: every source is an input of the klib.
            tasks.named(interopProcessingTaskName) { inputs.files(fileTree("../udp-natives/src/qnet") { exclude("test/**") }) }
        }
    }
}

// Configure the Apple Network.framework cinterop (plain-UDP NWConnection + POSIX server helpers).
fun KotlinNativeTarget.configureNwUdpCinterop() {
    compilations["main"].cinterops {
        create("NwUdp") {
            defFile("src/nativeInterop/cinterop/NwUdp.def")
            includeDirs("src/nativeInterop/cinterop")
        }
    }
}

// :udp — a first-class UDP datagram substrate (RFC_UDP_MODULE.md).
//
// Deliberately a SEPARATE published module, not folded into root :socket: a consumer (../webrtc,
// or quiche's datapath in a later phase) can depend on UDP without dragging in TCP + TLS. It provides
// the datagram trichotomy (Datagrams.OnePeer / Datagrams.AnyPeer + SocketAddress) and opens it
// on real sockets.
//
// Phase 2 shipped JVM + Android (NIO DatagramChannel). Phase 3 adds Linux io_uring + Apple
// Network.framework native actuals. Node dgram and the QUIC cutover land in later phases.
kotlin {
    jvmToolchain(25)

    // A failure that a caller drops is warned about, where the module marks what answers one (@MustUseReturnValues, MustUseReturnCheck).
    compilerOptions.freeCompilerArgs.add("-Xreturn-value-checker=check")

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        // Java 17 bytecode, the JVM floor shared by every module. JDK-version-specific socket options are
        // resolved reflectively via DatagramChannel.supportedOptions().
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    // Node.js `dgram` UDP (RFC Phase 4). The single JS target compiles for both runtimes; the
    // production actual guards on `global.window` and throws UnsupportedOperationException in the
    // browser (parity with root :socket's TCP), while `require('dgram')` is only reached at runtime
    // on Node (dynamic require, never webpack-bundled). Only jsNodeTest runs the conformance suite —
    // the browser has no raw UDP, so jsBrowserTest is disabled to avoid a headless-browser dependency.
    js {
        nodejs {
            testTask {
                useMocha { timeout = "30s" }
            }
        }
        browser {
            testTask { enabled = false }
        }
    }

    // No raw UDP here (UdpSocket throws, as in a JS browser): the target exists for the datagram types, which
    // :quic-quiche's common API names on every target it has.
    wasmJs {
        nodejs {
            testTask {
                // The suites that open a real socket.
                filter.excludeTestsMatching("com.ditchoom.udp.UdpConformanceTests")
                filter.excludeTestsMatching("com.ditchoom.udp.UdpSendBufferKindsTests")
                filter.excludeTestsMatching("com.ditchoom.udp.ReceiveCancellationTests")
                filter.excludeTestsMatching("com.ditchoom.udp.OthersTurnTests")
                // The send-visibility, pooled-send and native-memory suites send over a real socket too.
                filter.excludeTestsMatching("com.ditchoom.udp.SendVisibilityTests")
                filter.excludeTestsMatching("com.ditchoom.udp.PooledSendLifetimeTests")
                filter.excludeTestsMatching("com.ditchoom.udp.NativeMemoryRequirementTests")
                // The owner suite binds and connects real UDP channels.
                filter.excludeTestsMatching("com.ditchoom.udp.UdpOwnerTests")
                filter.excludeTestsMatching("com.ditchoom.udp.DialCheckUdpTests")
                filter.excludeTestsMatching("com.ditchoom.udp.UdpNameTests")
                filter.excludeTestsMatching("com.ditchoom.udp.MulticastRefusalTests")
                filter.excludeTestsMatching("com.ditchoom.udp.SocketAddressEqualityTests.aRelayWritten*")
                filter.excludeTestsMatching("com.ditchoom.udp.SocketAddressEqualityTests.theSenderOfADatagram*")
                // The datagram contract over real sockets.
                filter.excludeTestsMatching("com.ditchoom.udp.UdpOnePeerDatagramsContractTests")
                filter.excludeTestsMatching("com.ditchoom.udp.UdpAnyPeerDatagramsContractTests")
            }
        }
        browser {
            testTask { enabled = false }
        }
    }

    // Linux io_uring UDP (K/N). ARM64 must be cross-compiled from x64 (no prebuilt K/N linux-aarch64
    // compiler); both targets are always registered on Linux x64 for source-set resolution.
    if (linuxTargets) {
        linuxX64 {
            configureLinuxUdpCinterop("x64")
            configureQnetCinterop()
        }
        linuxArm64 {
            configureLinuxUdpCinterop("arm64")
            configureQnetCinterop()
        }
    }

    // Apple Network.framework UDP (K/N) — all eleven Apple targets, matching root :socket and
    // :network-monitor. The datagram trichotomy is the same API on every one.
    //
    // Nothing platform-specific is missing either: Network.framework is watchOS 6+ / tvOS 12+ (K/N's
    // floors are watchos 8.0 / tvos 15.0) and root :socket already ships NWConnection TCP on these same
    // targets.
    if (appleTargets) {
        macosArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        iosArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        iosSimulatorArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        tvosArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        tvosSimulatorArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        watchosDeviceArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
        watchosSimulatorArm64 {
            configureNwUdpCinterop()
            configureQnetCinterop()
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        // The platform openers `UdpSocket.bind/connect/bindMulticast` are @InternalSocketApi (the owner forms `bindUdp`, `openUdp`,
        // `bindUdpMulticast` are the public ones); this module's own tests drive the platform openers directly.
        all {
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.io.datagram.InternalLinkLoopApi")
            languageSettings.optIn("com.ditchoom.udp.InternalDatagramLoopApi")
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
        }
        commonMain.dependencies {
            // api: the SocketAddress family (SocketAddress, SocketAddressResolver, AddressFamily, LocalAddress,
            // ExperimentalDatagramApi) is :transport's, and this module's datagram API is written in it.
            api(project(":"))
            api(libs.buffer)
            // buffer-codec: SocketAddressCodec (Codec<SocketAddress>) is the type-safe sockaddr SPI the
            // QUIC cutover consumes — encode a resolved SocketAddress into native C-sockaddr bytes for
            // quiche's recv_info/send_info FFI. api (not implementation): the Codec type is in its
            // public surface.
            api(libs.buffer.codec)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            // RFC unified-harness P1: the transport-neutral FaultSchedule + ImpairmentEngine that the
            // UDP Tier-A sim (ImpairedDatagramPipe) drives. Test-scope only — no production dependency.
            implementation(project(":testkit"))
            // The virtual datagram net the STUN and ICE proof runs on, with the same body that runs on real loopback.
            implementation(project(":io-testkit"))
        }

        // Shared JVM/Android implementation (NIO DatagramChannel), mirroring root :socket's manually
        // created commonJvmMain — the default hierarchy template has no such intermediate set.
        val qnetLinkDir = file("src/qnetLinkMain/kotlin")
        val commonJvmMain by creating {
            dependsOn(commonMain.get())
            // The datagram link over qnet's sockets, written once for the JVM, Android, Linux and Apple; what carries its calls is per platform.
            kotlin.srcDir(qnetLinkDir)
            // The owned selector loops a channel waits for readiness on, shared with TCP (JVM and Android only).
            dependencies {
                implementation(project(":io-loop"))
                // The datagram engine's native library (qnet): its JNI and FFM bindings and the load that checks them.
                implementation(project(":udp-natives"))
            }
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)

        // Shared Apple implementation, added per-target instead of living in `appleMain` — the same
        // shape root :socket and :network-monitor use, and for the same reason they adopted it.
        //
        // An `appleMain` source set forces a `compileAppleMainKotlinMetadata` compilation that must
        // type-check ONE source against ALL Apple targets at once; the per-target srcDir keeps that
        // metadata compilation out of the picture, as in the other two modules.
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
                // The datagram engine over qnet's sockets, shared with Linux.
                findByName(sourceSetName)?.kotlin?.srcDir(file("src/qnetNativeImpl/kotlin"))
                findByName(sourceSetName)?.kotlin?.srcDir(qnetLinkDir)
                // The port, deadlines and driver the shared datagram loop waits with.
                findByName(sourceSetName)?.dependencies { implementation(project(":io-loop")) }
            }
        }

        if (linuxTargets) {
            // The process's one io_uring ring: the engine (IoUringManager) and the liburing binding are :io-loop's, shared with :tcp.
            named("linuxMain") {
                // The datagram engine over qnet's sockets, shared with Apple.
                kotlin.srcDir(file("src/qnetNativeImpl/kotlin"))
                kotlin.srcDir(qnetLinkDir)
                dependencies { implementation(project(":io-loop")) }
            }
        }

        // The link contract (LinkRig, SocketLinkContract) and what it needs from a platform (a waiter, native or JDK memory), written once
        // for the targets that have a datagram engine: JVM, Android, Linux and Apple. JS and wasm have none, so they do not compile it.
        val linkContractTest by creating {
            dependsOn(commonTest.get())
        }
        if (linuxTargets) {
            named("linuxTest") { dependsOn(linkContractTest) }
        }
        if (appleTargets) {
            named("appleTest") { dependsOn(linkContractTest) }
        }
        val commonJvmTest by creating {
            dependsOn(linkContractTest)
        }
        jvmTest.get().dependsOn(commonJvmTest)
        val androidUnitTest by getting
        androidUnitTest.dependsOn(commonJvmTest)
        androidUnitTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // The shared loop over a scripted system (ScriptedSystem of :io-loop-testkit), in exact numbers: on the JVM, Linux and macOS, the
        // targets the kit has. No source set of its own: the loop is internal to each target's compilation.
        targets.names
            .filter { it == "jvm" || it == "macosArm64" || it.startsWith("linux") }
            .forEach {
                named("${it}Test") {
                    kotlin.srcDir("src/loopScriptTest/kotlin")
                    dependencies { implementation(project(":io-loop-testkit")) }
                }
            }
        // A test that starts a program does it by fork and exec, which Apple's tvOS and watchOS do not have.
        targets.names
            .filter { it.startsWith("macos") || it.startsWith("ios") || it.startsWith("linux") }
            .forEach { named("${it}Test") { kotlin.srcDir("src/forkTest/kotlin") } }
        targets.names
            .filter { it.startsWith("tvos") || it.startsWith("watchos") }
            .forEach { named("${it}Test") { kotlin.srcDir("src/noForkTest/kotlin") } }
    }
}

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
    namespace = "com.ditchoom.udp"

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

// --- JVM tests that load qnet ---
// The engine over qnet is tested on real loopback sockets with this host's libditchoom_qnet, staged by :udp-natives under META-INF/native.
// FFM (JDK 21 and newer) needs native access enabled for the unnamed module; a launcher older than that runs the JNI binding.
afterEvaluate {
    // The tasks that copy jvmTest's classpath carry this host's qnet library on it, which a copied classpath does not say it needs built.
    listOf("lincheckTest", "jvmAllocationTest", "jvmAllocationC1Test").forEach { sharesJvmTestClasspath ->
        tasks.matching { it.name == sharesJvmTestClasspath }.configureEach { dependsOn(":udp-natives:stageQnetNativeResources") }
    }
    tasks.named<Test>("jvmTest").configure {
        dependsOn(":udp-natives:stageQnetNativeResources")
        classpath += files(project(":udp-natives").layout.buildDirectory.dir("generated-native-resources/jvmMain"))
        if (javaLauncher
                .get()
                .metadata.languageVersion
                .asInt() >= 21
        ) {
            jvmArgs("--enable-native-access=ALL-UNNAMED")
        }
    }
}

// libditchoom_qnet is built for Linux and macOS (QnetHost); on Windows the JDK engine is the engine, and the suites and gates over qnet have no
// engine to open. That a Windows host has none, and falls back to the JDK engine saying so, is NativeFirstEngineTests' to assert.
if (org.gradle.internal.os.OperatingSystem
        .current()
        .isWindows
) {
    tasks.withType<Test>().matching { it.name in setOf("jvmTest", "jvmAllocationTest", "jvmAllocationC1Test") }.configureEach {
        filter.excludeTestsMatching("com.ditchoom.udp.Qnet*EngineTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetDatagramLinkContractTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetEarlyRefusalTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetGroupLinkTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetLinkFactsTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetSharedLoopTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetLoopPollerTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetLoopsCloseTests")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetNoticeTests")
        filter.excludeTestsMatching("com.ditchoom.udp.FullInterfaceQueueTests.aQnetLink*")
        filter.excludeTestsMatching("com.ditchoom.udp.QnetPayloadLimitTests")
        filter.excludeTestsMatching("com.ditchoom.udp.LinkBatchSizeAllocationTest")
        filter.excludeTestsMatching("com.ditchoom.udp.LinkPeerCountAllocationTest.theQnetEngine*")
        filter.excludeTestsMatching("com.ditchoom.udp.LinkPeerCountAllocationTest.aRoundTheSystemLosesABatchOfIsLeftOut")
        filter.excludeTestsMatching("com.ditchoom.udp.LinkPeerCountAllocationTest.aDatagramReadAndNotDeliveredIsTheLinksLoss")
    }
}

// --- Publishing ---
// Coordinates from udp/gradle.properties (artifactName=udp). Signing + Central upload
// engage only on a main-branch CI build supplying the in-memory PGP key; publishToMavenLocal needs none.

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
