import com.ditchoom.conventions.LayerGroup
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    // Version pinned in settings.gradle.kts (pluginManagement resolutionStrategy -> boringsslPluginVersion,
    // default 0.0.6). Provisions the BoringSSL headers the Linux TLS cinterop compiles against.
    id("com.ditchoom.boringssl.provision")
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines) {
    // the owned selector loop the seat runs on (JVM and Android: NIO selector; Linux: epoll; Apple: the deadline heap)
    mayUse(":io-loop")
    // the unsent limit native calls on a JVM (TCP_NOTSENT_LOWAT, unsent bytes, the round trip)
    mayUse(":tcp-natives")
    // The transport, TCP, UDP and the I/O layers never depend on the network monitor: what joins the two is :transport-network,
    // which they do not depend on either. A new edge from one of them to either is a red build.
    runtimeNeverDependsOn(":network-monitor")
    runtimeNeverDependsOn(":transport-network")
}

// :tcp -- TCP and its TLS on every platform: the owned selector loops (JVM, Android), Network.framework (Apple),
// Node `net` (JS) and epoll (Linux). The shared transport types QUIC also uses (TransportConfig, the failure types,
// the observer, the byte verbs) stay in the root :socket module, which holds no network code and never depends on this one.

val boringsslBundleVersion = providers.gradleProperty("boringsslBundleVersion").getOrElse("0.0.6")
val boringsslLocalBundle = providers.gradleProperty("boringsslLocalBundle").orNull

boringssl {
    version = boringsslBundleVersion
    // -PboringsslLocalBundle=<dir> points at a :boringssl-build build/dist holding
    // boringssl-<version>-<triple>.tar.gz(+.sha256). Relative paths resolve against rootDir; absolute
    // paths are used as-is. Left unset → the plugin falls back to its baked checksums + release fetch.
    boringsslLocalBundle?.let { p ->
        val f = file(p)
        localDist = if (f.isAbsolute) f else rootDir.resolve(p)
    }
}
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

/** The TCP server handshake's allocation gate (src/appleTest), run by `nativeAllocationGate`. */
val tcpAllocationGateClass = "com.ditchoom.tcp.AppleServerHandshakeGates"

// Configure cinterop for NW helpers (C bridge for dispatch_data_t → NSData, connection creation, WS support)
fun KotlinNativeTarget.configureNWHelpersCinterop() {
    compilations["main"].cinterops {
        create("NWHelpers") {
            defFile("src/nativeInterop/cinterop/NWHelpers.def")
            includeDirs("src/nativeInterop/cinterop")
        }
    }
}

// Configure cinterop for Linux targets with BoringSSL. liburing is not here: the io_uring ring and its
// binding are :io-loop's, shared with :udp.
// Requires: sudo apt install build-essential cmake
// For ARM64 cross-compilation: sudo apt install gcc-aarch64-linux-gnu
fun KotlinNativeTarget.configureLinuxCinterop(arch: String) {
    // BoringSSL headers come from the canonical bundle via the provision plugin. No archive is
    // embedded here (EXTERNAL mode): the :boringssl-canonical owner klib is the single archive owner.
    // boringsslDir(triple) returns <cache>/<version>/<triple>/{include,lib}.
    val boringsslDir = boringssl.boringsslDir(if (arch == "x64") "linuxX64" else "linuxArm64")
    val boringsslIncDir = boringsslDir.resolve("include")
    // System include paths for standard headers
    val systemIncludeDirs =
        if (arch == "x64") {
            listOf("/usr/include", "/usr/include/x86_64-linux-gnu")
        } else {
            // ARM64 cross-compilation from x64
            val crossRoot = "/usr/aarch64-linux-gnu"
            val crossInclude = "/usr/include/aarch64-linux-gnu"
            when {
                File(crossRoot).exists() -> listOf("$crossRoot/include")
                File(crossInclude).exists() -> listOf(crossInclude)
                else -> listOf("/usr/include/aarch64-linux-gnu")
            }
        }

    // Generate the .def file with the linker flags the final link needs
    val generatedDefFile = projectDir.resolve("build/generated/cinterop/LinuxSockets-$arch.def")

    val generateDefTask =
        tasks.register("generateLinuxSocketsDef${arch.replaceFirstChar { it.uppercase() }}") {
            inputs.file("src/nativeInterop/cinterop/LinuxSockets.def")
            outputs.file(generatedDefFile)
            doLast {
                val baseDefContent = file("src/nativeInterop/cinterop/LinuxSockets.def").readText()
                // getentropy is referenced by OpenSSL but requires glibc 2.25+. Since io_uring
                // requires Linux 5.1+ (which ships glibc 2.29+), getentropy is available at runtime.
                // Use --unresolved-symbols=ignore-in-object-files to allow linking.
                val modifiedContent =
                    baseDefContent.replace(
                        "linkerOpts.linux = -lssl -lcrypto -lpthread -ldl",
                        "linkerOpts.linux = -lpthread -ldl --unresolved-symbols=ignore-in-object-files",
                    )
                check(modifiedContent != baseDefContent) { "LinuxSockets.def lost its linkerOpts placeholder" }
                generatedDefFile.parentFile.mkdirs()
                generatedDefFile.writeText(modifiedContent)
            }
        }

    compilations["main"].cinterops {
        create("LinuxSockets") {
            defFile(generatedDefFile)
            // Include: system headers and BoringSSL/OpenSSL headers
            // BoringSSL headers FIRST — must shadow system OpenSSL headers
            // to avoid cinterop picking up system's SSL_ctrl macro
            val allIncludes =
                listOf(boringsslIncDir.absolutePath) +
                    systemIncludeDirs
            includeDirs(*allIncludes.toTypedArray())

            tasks.named(interopProcessingTaskName) {
                dependsOn(generateDefTask)
            }
        }
    }
    // No binaries.all linkerOpts block here: the old -L...boringssl -lssl -lcrypto was a SECOND
    // BoringSSL owner (duplicate-symbol hazard). BoringSSL symbols now resolve from the single
    // :boringssl-canonical owner klib (added as `api` to linuxMain). liburing.a is embedded by :io-loop's cinterop (the one ring
    // binding), and the pthread/dl floor rides this def's linkerOpts.linux, so both still propagate to the final link.
}

// The socket calls of a connection on the epoll loop: no library, and nothing of the ring.
fun KotlinNativeTarget.configureLinuxSeatCinterop() {
    compilations["main"].cinterops.create("LinuxSeat") { defFile(file("src/nativeInterop/cinterop/linuxSeat.def")) }
}

/**
 * A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1` that Apple's TLS server requirements accept (30 days,
 * serverAuth only), made with the macOS build host's LibreSSL and compiled into the Apple tests as a constant: a test
 * process on iOS, tvOS or watchOS can run no other program. Made again each week, so it is never near its end.
 */
abstract class AppleTestCertificate
    @Inject
    constructor(
        private val exec: ExecOperations,
    ) : DefaultTask() {
        @get:Input
        abstract val week: Property<Long>

        @get:OutputDirectory
        abstract val outputDir: DirectoryProperty

        @TaskAction
        fun make() {
            val work = temporaryDir
            val config = File(work, "req.cnf")
            val key = File(work, "key.pem")
            val cert = File(work, "cert.pem")
            val store = File(work, "both.p12")
            config.writeText(
                listOf(
                    "[req]",
                    "distinguished_name = dn",
                    "x509_extensions = ext",
                    "prompt = no",
                    "[dn]",
                    "CN = localhost",
                    "[ext]",
                    "subjectAltName = DNS:localhost,IP:127.0.0.1,IP:::1",
                    "extendedKeyUsage = serverAuth",
                    "basicConstraints = critical,CA:FALSE",
                    "keyUsage = critical,digitalSignature",
                ).joinToString("\n", postfix = "\n"),
            )
            // One key in 256 begins with a zero byte. LibreSSL leaves it out, and SecPKCS12Import gives no identity for a store with such a key
            // (AppleServerTlsTests.aPemKeyWithoutItsLeadingZeroIsAnIdentity): another key then.
            do {
                exec.exec { commandLine("/usr/bin/openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key.path) }
                val der =
                    Base64.getDecoder().decode(
                        key
                            .readLines()
                            .dropWhile { "BEGIN EC PRIVATE KEY" !in it }
                            .drop(1)
                            .takeWhile { !it.startsWith("-----") }
                            .joinToString(""),
                    )
                // ECPrivateKey (RFC 5915): SEQUENCE header, version (3 bytes), then the key's OCTET STRING and its length.
                val keyBytes = der[6].toInt()
            } while (keyBytes != 32)
            exec.exec {
                commandLine(
                    "/usr/bin/openssl",
                    "req",
                    "-x509",
                    "-new",
                    "-key",
                    key.path,
                    "-days",
                    "30",
                    "-sha256",
                    "-config",
                    config.path,
                    "-out",
                    cert.path,
                )
            }
            exec.exec {
                commandLine(
                    "/usr/bin/openssl",
                    "pkcs12",
                    "-export",
                    "-inkey",
                    key.path,
                    "-in",
                    cert.path,
                    "-passout",
                    "pass:test",
                    "-out",
                    store.path,
                )
            }
            val out =
                outputDir
                    .get()
                    .asFile
                    .resolve("com/ditchoom/tcp")
                    .apply { mkdirs() }
            val q = "\"\"\""
            File(out, "CompliantTestCertificatePem.kt").writeText(
                "package com.ditchoom.tcp\n\n" +
                    "/** Made by the build's generateAppleTestCertificate task (tcp/build.gradle.kts). */\n" +
                    "internal object CompliantTestCertificatePem {\n" +
                    "    const val CERT: String = $q${cert.readText()}$q\n\n" +
                    "    const val KEY: String = $q${key.readText()}$q\n\n" +
                    "    /** Both as PKCS#12, with the password `test`, in base64. */\n" +
                    "    const val P12: String = \"${Base64.getEncoder().encodeToString(store.readBytes())}\"\n" +
                    "}\n",
            )
        }
    }

/**
 * The certificates of the table of server checks (test-shared/trust-table), made with the build JDK's `keytool` and compiled into the tests as
 * constants, so that every platform has the same ones and no key is in the repository. Pins and hashes are worked out here, apart from the code
 * under test. Made again each week: the good one is valid for 14 days, from the day before.
 */
@DisableCachingByDefault(because = "It makes private keys, which belong into no cache.")
abstract class TrustTableCertificates : DefaultTask() {
    @get:Input
    abstract val week: Property<Long>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private val pass = "changeit"

    private fun keytool(
        vararg args: String,
        input: ByteArray = ByteArray(0),
    ): ByteArray {
        val errors = File(temporaryDir, "keytool.err")
        val process =
            ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/keytool").path) + args).redirectError(errors).start()
        process.outputStream.use { it.write(input) }
        val out = process.inputStream.readBytes()
        if (process.waitFor() != 0) throw GradleException("keytool ${args.first()} failed: ${String(out)}${errors.readText()}")
        return out
    }

    @TaskAction
    fun make() {
        val store = File(temporaryDir, "table.p12").apply { delete() }
        val at = arrayOf("-keystore", store.path, "-storetype", "PKCS12", "-storepass", pass)

        fun pair(
            alias: String,
            name: String,
            vararg more: String,
        ) = keytool("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=$name", *more, *at)

        fun signed(
            alias: String,
            by: String,
            host: String,
            from: String,
            days: Int,
        ) {
            pair(alias, host)
            val request = keytool("-certreq", "-alias", alias, *at)
            val certificate =
                keytool(
                    *arrayOf("-gencert", "-alias", by, "-rfc", "-startdate", from, "-validity", "$days"),
                    *arrayOf("-ext", "san=dns:$host", "-ext", "eku=serverAuth", "-ext", "ku:c=digitalSignature"),
                    *at,
                    input = request,
                )
            keytool("-importcert", "-alias", alias, "-noprompt", *at, input = certificate)
        }
        val authority = arrayOf("-ext", "bc:c", "-ext", "ku:c=keyCertSign,cRLSign", "-validity", "3650")
        pair("authority", "socket test table authority", *authority)
        pair("stranger", "socket test table stranger", *authority)
        signed("good", "authority", "table.test", "-1d", 14)
        signed("wrong_name", "authority", "other.test", "-1d", 14)
        signed("expired", "authority", "table.test", "-20d", 10)
        signed("unknown_authority", "stranger", "table.test", "-1d", 14)
        signed("another_key", "authority", "table.test", "-1d", 14)
        signed("ninety_days", "authority", "table.test", "-1d", 90)
        pair("self_signed", "table.test", "-ext", "san=dns:table.test", "-ext", "bc=ca:false", "-startdate", "-1d", "-validity", "14")

        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, pass.toCharArray()) } }
        val sha256 = { bytes: ByteArray -> MessageDigest.getInstance("SHA-256").digest(bytes) }
        val pin = { alias: String -> "sha256/" + Base64.getEncoder().encodeToString(sha256(keys.getCertificate(alias).publicKey.encoded)) }

        fun pem(
            label: String,
            der: ByteArray,
        ) = "-----BEGIN $label-----\\n" +
            Base64
                .getEncoder()
                .encodeToString(der)
                .chunked(64)
                .joinToString("\\n") +
            "\\n-----END $label-----\\n"

        val made =
            keys.aliases().toList().filter { it != "authority" && it != "stranger" }.sorted().joinToString("\n\n") { alias ->
                val own = keys.getCertificate(alias)
                "    val ${alias.uppercase()} =\n        TableIdentity(\n            \"${pem("CERTIFICATE", own.encoded)}\",\n" +
                    "            \"${pem("PRIVATE KEY", keys.getKey(alias, pass.toCharArray()).encoded)}\",\n" +
                    "            \"${pin(
                        alias,
                    )}\",\n            \"${sha256(own.encoded).joinToString("") { "%02x".format(it) }}\",\n        )"
            }
        store.delete()
        outputDir.get().asFile.resolve("com/ditchoom/trusttable").apply { mkdirs() }.resolve("TableCertificates.kt").writeText(
            "package com.ditchoom.trusttable\n\n" +
                "/** Made by the build's generateTrustTableCertificates task (tcp/build.gradle.kts). */\n" +
                "object TableCertificates {\n    const val AUTHORITY_PEM: String = \"${pem(
                    "CERTIFICATE",
                    keys.getCertificate("authority").encoded,
                )}\"\n\n" +
                "    fun authorityPin() = TableIdentity(\"\", \"\", \"${pin("authority")}\", \"\").keyPin()\n\n$made\n}\n",
        )
    }
}

val generateTrustTableCertificates by tasks.registering(TrustTableCertificates::class) {
    week.set(providers.provider { System.currentTimeMillis() / (7L * 24 * 60 * 60 * 1000) })
    outputDir.set(layout.buildDirectory.dir("generated/trustTableCertificates/kotlin"))
}

val generateAppleTestCertificate by tasks.registering(AppleTestCertificate::class) {
    week.set(providers.provider { System.currentTimeMillis() / (7L * 24 * 60 * 60 * 1000) })
    outputDir.set(layout.buildDirectory.dir("generated/appleTestCertificate/kotlin"))
}

kotlin {
    // Ensure consistent JDK version across all developer machines and CI
    jvmToolchain(25)

    // connect, bind and every write answer an Outcome a caller must read (Connect.kt, Bind.kt, :io's verbs are @MustUseReturnValues).
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
        // The seams :socket exposes to its own transport modules (the byte-verb engine, the observer's constructors).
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
        browser {
            testTask {
                // The base TCP socket has no raw-socket surface in a browser:
                // Socket.kt's browser actuals throw UnsupportedOperationException
                // ("Sockets are not supported in the browser"). These suites spin up
                // real TCP echo servers and/or connect over TCP (and the Node-specific
                // error-mapping suites exercise Node internals), so they can only run
                // under Node. They stay green in jsNodeTest; the WebSocket/WebTransport
                // surface is what the browser actually provides.
                listOf(
                    "ClientCancellationTests",
                    "DataIntegrityTests",
                    "ErrorHandlingTests",
                    "ExceptionIntegrationTests",
                    "NodeBufferPoolTests",
                    "PartialBufferWriteTests",
                    "ResourceCleanupTests",
                    "ServerCancellationTests",
                    "SimpleSocketTests",
                    "WrapNodeErrorTests",
                    // Spins up a TCP echo server and connects through the resolver seam.
                    "HostResolverTests",
                    // Spins up a TCP echo server to prove a cancelled handler still closes its socket.
                    "AcceptedSocketScopeTests",
                    // The read-timeout contract suite spins up an in-process TCP SilentPeer, so it too
                    // can only run under Node (note the `.harness.` subpackage — the prefix below still
                    // resolves to its fully-qualified name).
                    "@harness.ReadTimeoutContractTests",
                    // The write-timeout contract suite spins up an in-process TCP NonDrainingPeer, and the
                    // Node backpressure suite drives a raw `net.createServer` — both are Node-only
                    // (`net` has no browser surface; the contract suite early-returns via
                    // nonDrainingPeerIsReliable()=false, but exclude it for parity with the read suite).
                    "@harness.WriteTimeoutContractTests",
                    "NodeWriteBackpressureTests",
                    // Spins up a TCP server and a raw Node `net` peer.
                    "ReadEndsTruthfullyTests",
                    // Spins up a TCP server and dials it from a stranger and a client.
                    "AcceptLogTests",
                    // Spins up a TCP server and writes a foreign ReadBuffer to it.
                    "ForeignReadBufferWriteTests",
                    // These two bind TCP listeners / dial TCP; the range check beside them runs everywhere.
                    "RefusedPortTests.noEphemeralListenerIsHandedTheRefusedPort",
                    "RefusedPortTests.aConnectToTheRefusedPortFailsFast",
                    // The Transport suite serves and dials TCP; the Node close suite drives a raw `net` server.
                    "SocketTransportTests",
                    // Serves HTTP/1.1 over accepted TCP connections and dials them.
                    "sansio.H1ServerOverTcpTests",
                    "NodeServerCloseEndsReadsTests",
                    // Serves TLS over a Node `tls` server and connects to it.
                    "TlsAlpnTests",
                    "TlsReconnectTests",
                    "NodeTlsReconnectTests",
                    "HostnameCheckTests",
                    // Ends one direction of loopback TCP and TLS connections and reads on.
                    "HalfCloseTests",
                    // Pumps a session over loopback TCP.
                    "sansio.ReofferPumpTests",
                    // Reads `os.networkInterfaces()`, which the browser bundle does not have.
                    "IPv6SocketTests",
                    // Binds a loopback TCP listener and dials it: the byte-link rules over a real socket.
                    "TcpByteLinkContractTests",
                    "TlsByteLinkContractTests",
                    // Sends one large buffer over loopback TCP and TLS to a peer that does not read at first.
                    "TcpUploadMovesTests",
                    "TlsUploadMovesTests",
                    // Binds a loopback TCP listener and dials it: the BidiStream rules over a real socket, plain and under TLS.
                    "TcpBidiStreamContractTests",
                    "edge.TcpBufferKindsTests",
                    "TcpTlsBidiStreamContractTests",
                    // Starts a loopback TLS server and dials it: the half-close rules over a real socket.
                    "TcpTlsHalfCloseContractTests",
                    // `@`-prefixed names are outside this module's package (com.ditchoom.tcp).
                ).forEach {
                    // The package is named once, here: the split moved every suite to .tcp and a stale
                    // prefix un-excluded all of them silently (the browser run dialled `net` in Chrome).
                    val qualified =
                        if (it.startsWith("@")) "com.ditchoom.socket.${it.drop(1)}" else "com.ditchoom.tcp.$it"
                    filter.excludeTestsMatching(qualified)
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
    // No sockets here (the TCP actuals throw, as in a JS browser): the target exists for the types the shared code names.
    wasmJs {
        browser {
            testTask {
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpByteLinkContractTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpUploadMovesTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpBidiStreamContractTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.edge.TcpBufferKindsTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpTlsHalfCloseContractTests")
            }
        }
        nodejs {
            testTask {
                // Binds a loopback TCP listener and dials it: the byte-link rules over a real socket.
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpByteLinkContractTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpUploadMovesTests")
                // Binds a loopback TCP listener and dials it: the BidiStream rules over a real socket.
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpBidiStreamContractTests")
                filter.excludeTestsMatching("com.ditchoom.tcp.edge.TcpBufferKindsTests")
                // Starts a loopback TLS server and dials it: the half-close rules over a real socket.
                filter.excludeTestsMatching("com.ditchoom.tcp.TcpTlsHalfCloseContractTests")
            }
        }
    }

    // Apple targets with Network.framework zero-copy socket implementation
    if (appleTargets) {
        // macOS
        macosArm64 {
            configureNWHelpersCinterop()
            // The allocation gates (AppleServerHandshakeGates) on an optimized test binary, the code that ships:
            // macosArm64AllocationGateTest. Every other native test task leaves them out.
            binaries { test(listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)) }
            testRuns.create("allocationGate") {
                setExecutionSourceFrom(binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
                filter { includeTestsMatching(tcpAllocationGateClass) }
            }
        }

        // iOS
        iosArm64 { configureNWHelpersCinterop() }
        iosSimulatorArm64 { configureNWHelpersCinterop() }

        // tvOS
        tvosArm64 { configureNWHelpersCinterop() }
        tvosSimulatorArm64 { configureNWHelpersCinterop() }

        // watchOS (64-bit device and simulators only; arm64_32 and arm32 are not built)
        watchosDeviceArm64 { configureNWHelpersCinterop() }
        watchosSimulatorArm64 { configureNWHelpersCinterop() }
    }

    // Linux targets: epoll loops and statically-linked BoringSSL
    // NOTE: Kotlin/Native doesn't have a prebuilt compiler for linux-aarch64,
    // so ARM64 must be cross-compiled from x64. Both targets are always registered
    // on Linux x64 for proper source set resolution.
    if (linuxTargets) {
        // x64 target - always available on Linux x64
        linuxX64 {
            configureLinuxCinterop("x64")
            configureLinuxSeatCinterop()
        }

        linuxArm64 {
            configureLinuxCinterop("arm64")
            configureLinuxSeatCinterop()
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            // The shared transport types (TransportConfig, the failures, the observer, the byte verbs) and, through its
            // `api` dependencies, sans-io and outcome, which this module's public surface names.
            api(project(":"))
            implementation(libs.buffer)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.get().kotlin.srcDir(generateTrustTableCertificates)
        commonTest.get().kotlin.srcDir(rootProject.file("test-shared/trust-table/kotlin"))
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.test)
            // Tier-A fault-injection vocabulary (FaultSchedule/ImpairmentEngine). testkit does
            // api(project(":")), so this is a test→testkit→main chain, not a cycle (main has no
            // back-edge to test). RFC_UNIFIED_NETWORK_TEST_HARNESS.md §3: TCP Tier-A builds on testkit.
            implementation(project(":testkit"))
            // ByteLinkContract: ByteStreamLink is held to the same rules as every other link.
            implementation(project(":io-testkit"))
            // The TCP contract suites (TcpBidiStreamContract, TcpTlsHalfCloseContract, TcpByteLinkContract) every TCP engine runs, run on this one.
            implementation(project(":tcp-testkit"))
            // The sans-io test kit: the pump is driven by sessions over real loopback sockets.
            implementation(project(":sans-io-testkit"))
            // The HTTP/1.1 server machine runs on accepted connections through the pump (H1ServerOverTcpTests).
            implementation(project(":http1"))
            // A file goes out over a real socket and a socket's bytes go into a file (FileSocketZeroCopyTests).
            implementation(project(":file"))
        }
        jsMain.dependencies {
            implementation(libs.kotlin.js)
        }
        jsTest.dependencies {
            implementation(kotlin("test-js"))
            implementation(npm("tcp-port-used", "1.0.2"))
        }
        val androidInstrumentedTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation("androidx.test:runner:1.7.0")
                implementation("androidx.test.ext:junit:1.3.0")
                // NetworkMonitorRecorder + TraceSink: the device capture lane records a real
                // AndroidNetworkMonitor's emissions as v1 trace lines, which get committed as a fixture
                // and replayed hermetically on every platform (see AndroidNetworkMonitorTraceCapture).
                // Same test→testkit→main chain commonTest already uses, not a cycle.
                implementation(project(":testkit"))
            }
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        // The TCP seat's loop-side logic (read state, gathers, deadlines, send cost), written once for the targets that run an
        // owned loop: JVM, Android and Linux. Not commonMain: Apple and the JS targets have no such loop. Its OS seam
        // (ChannelRead, Writev, ThreadMark) has one actual per target: NIO in commonJvmMain, the descriptor's own calls in linuxMain.
        val seatShared by creating {
            dependsOn(commonMain.get())
            // The owned loop the seat runs on (JVM and Android: NIO's selector; Linux: epoll).
            dependencies { implementation(project(":io-loop")) }
        }
        val commonJvmMain by creating {
            dependsOn(seatShared)
        }
        jvmMain.get().dependsOn(commonJvmMain)
        // The unsent limit's native calls on a JVM (the library of tcp-natives-<host> is the application's to add, runtimeOnly).
        jvmMain.dependencies { implementation(project(":tcp-natives")) }
        androidMain.get().dependsOn(commonJvmMain)
        // The seat logic's tests that need no thread, socket or JVM: they run wherever the seat does (JVM, Android, Linux).
        val seatSharedTest by creating {
            dependsOn(commonTest.get())
        }
        val commonJvmTest by creating {
            dependsOn(seatSharedTest)
        }
        jvmTest.get().dependsOn(commonJvmTest)
        // The seat tapes (one folder for each operating system they were recorded on) play on the JVM and on Android's unit tests.
        jvmTest.get().resources.srcDir("src/commonJvmTest/resources")
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.debug)
            // The loop over a scripted system (ScriptedSystem): what an operation costs it and whom it lets wait, in exact numbers.
            implementation(project(":io-loop-testkit"))
            implementation(libs.lincheck)
            // Android's SSLEngine (Conscrypt, BoringSSL) on the JVM: the TLS read path is checked against both engines.
            implementation(libs.conscrypt.openjdk.uber)
            // The whole client over the library's TLS in every order of events (SafeCallsOverTlsOrdersTest): test -> http -> main, no cycle.
            implementation(project(":http"))
            // The compiler itself, to prove that `reset` / `stop` on a TcpConnection do not compile (TcpHalvesDoNotCompileTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
        androidUnitTest.dependsOn(commonJvmTest)
        androidUnitTest.resources.srcDir("src/commonJvmTest/resources")
        androidUnitTest.dependencies {
            implementation(libs.kotlinx.coroutines.debug)
        }

        // Add shared Apple implementation to all Apple target source sets.
        // Cannot use appleMain directly because compileAppleMainKotlinMetadata
        // can't resolve Apple-specific types (NSDataBuffer, NSData, etc.) from dependencies.
        // POSIX code every native target shares (the pump thread), added per leaf for the same reason appleNativeImpl is.
        val posixNativeImplDir = file("src/posixNativeImpl/kotlin")
        // POSIX tests every native target shares (setrlimit), added to appleTest and linuxTest.
        val posixNativeTestDir = file("src/posixNativeTest/kotlin")
        if (appleTargets) {
            val appleNativeImplDir = file("src/appleNativeImpl/kotlin")
            // The Network.framework waits' timer thread runs the loop's deadline heap (AppleDeadlineTimer in appleLoopTimer):
            // on the targets :io-loop has. tvOS and watchOS have none, and keep a delay per wait (appleDelayTimer).
            val appleLoopTimerDir = file("src/appleLoopTimer/kotlin")
            val appleDelayTimerDir = file("src/appleDelayTimer/kotlin")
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
                if (sourceSetName.startsWith("macos") || sourceSetName.startsWith("ios")) {
                    findByName(sourceSetName)?.kotlin?.srcDir(appleLoopTimerDir)
                    findByName(sourceSetName)?.dependencies { implementation(project(":io-loop")) }
                } else {
                    findByName(sourceSetName)?.kotlin?.srcDir(appleDelayTimerDir)
                }
            }
            findByName("appleTest")?.kotlin?.srcDir(posixNativeTestDir)
            findByName("appleTest")?.kotlin?.srcDir(generateAppleTestCertificate)
        }

        // Linux implementation uses standard KMP hierarchy:
        // src/linuxMain is automatically shared by linuxX64 and linuxArm64.
        // The canonical BoringSSL owner klib (the SINGLE embedded libcrypto.a/libssl.a of every linux K/N final link)
        // comes from the root :socket module's linuxMain, which every module of this build depends on.
        if (linuxTargets) {
            val linuxMain by getting {
                dependsOn(seatShared)
                kotlin.srcDir(posixNativeImplDir)
            }
            named("linuxTest") {
                // The one-ring test runs TCP and UDP in one process.
                dependencies { implementation(project(":udp")) }
                dependsOn(seatSharedTest)
                kotlin.srcDir(posixNativeTestDir)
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
    // AGP 9 + legacy-DSL opt-out: the `sourceSets[...]` Kotlin accessor casts to the
    // removed old API. Reach the source set via the new DSL interface instead.
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    // The seat tapes (src/commonJvmTest/resources) are read as class-path resources by the host unit tests: AGP takes only the
    // `test` source set's own resource folders, not the ones Kotlin's androidUnitTest names.
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("test")
        .resources
        .srcDir("src/commonJvmTest/resources")
    // And on a device, where the same tests run: packed into the test's own APK.
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("androidTest")
        .resources
        .srcDir("src/commonJvmTest/resources")
    // The trust ProcessWideNameCheckInstrumentedTest needs: the test's certificate, for the test's names alone.
    (this as com.android.build.api.dsl.LibraryExtension).sourceSets.getByName("androidTest").run {
        manifest.srcFile("src/androidInstrumentedTest/AndroidManifest.xml")
        res.srcDir("src/androidInstrumentedTest/res")
    }
    defaultConfig {
        // Same floor as :socket and :network-monitor.
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    namespace = "com.ditchoom.tcp"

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

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
    }
}

// The tests that make real calls on a socket's descriptor (the unsent limit) load libditchoom_tcpnat from the classpath, as an
// application does with its tcp-natives-<host> artifact: this host's library, staged by :tcp-natives.
afterEvaluate {
    tasks.named<Test>("jvmTest") {
        classpath += files(project(":tcp-natives").layout.buildDirectory.dir("generated-native-resources/jvmMain"))
        // TlsPostHandshakeTests seals a handshake message no public call of a JSSE engine sends, through the engine's record layer.
        jvmArgs("--add-opens=java.base/sun.security.ssl=ALL-UNNAMED")
    }
    // The other JVM test tasks (allocation gates, lanes) copy that classpath, so each one waits for the staging too.
    // (The model-checking and retained-memory tasks copy it too.)
    val copiesTheClasspath = setOf("lincheckTest", "retainedMemoryTest", "bogoJvmTest")
    tasks
        .withType<Test>()
        .matching { it.name.startsWith("jvm") || it.name in copiesTheClasspath }
        .configureEach {
            dependsOn(":tcp-natives:stageTcpnatNativeResources")
        }
}

// Lincheck model checking runs in its own task, isolated from the rest of the JVM suite.
//
// Lincheck fails *open*: when its bytecode instrumentation cannot hook a class it logs
// "Unable to transform <class>, proceeding without instrumentation", explores nothing, and reports
// the run as PASSING. Any other JVM agent on the same test JVM can cause that. This task keeps the
// model-checking JVM free of agents by construction, and [LincheckHarnessProbe] fails loudly if anything changes that.
tasks.register<Test>("lincheckTest") {
    description = "Model checks concurrent code with Lincheck (runs on a JVM with no other agents)"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}

// BoringSSL's BoGo runner against our TLS on the JVM (tcp/bogo/README): its own task, off the normal suites; it needs the runner that
// tcp/bogo/build-runner.sh builds (-Pbogo.runner=<its out dir>) and the ledger it is held to (-Pbogo.ledger, default tcp/bogo/ledger-jvm.txt).
tasks.register<Test>("bogoJvmTest") {
    description = "Runs BoringSSL's BoGo runner against the JVM TLS stack and holds every result to tcp/bogo/ledger-jvm.txt"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    jvmArgs("--add-opens=java.base/sun.security.ssl=ALL-UNNAMED")
    // The runner's certificates all carry a placeholder OCSP staple ("this is a test OCSP response"). The JDK client parses a staple
    // it asked for the moment a TLS 1.3 Certificate arrives and answers internal_error: 90 tests then say nothing else about us.
    // The run does not ask for one (a JDK property of the test JVM, not a change to anything we publish); the 90 are in the ledger notes.
    jvmArgs("-Djdk.tls.client.enableStatusRequestExtension=false")
    providers.gradleProperty("bogo.jvmArgs").orNull?.let { jvmArgs(it.split(" ")) }
    systemProperty(
        "bogo.ledger",
        providers
            .gradleProperty("bogo.ledger")
            .orElse(
                layout.projectDirectory
                    .file("bogo/ledger-jvm.txt")
                    .asFile.path,
            ).get(),
    )
    listOf("bogo.runner", "bogo.out", "bogo.workers", "bogo.only").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
    testLogging { showStandardStreams = true }
}

afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("bogoJvmTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*BogoJvmTest*") }
    }
    tasks.named<Test>("lincheckTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("*Lincheck*") }
        // -PlincheckPart=1/2: one part of the model checks, for a CI job of its own. The checks' classes are dealt out in the order of their
        // names, so every class is in exactly one part, and a new one too.
        providers.gradleProperty("lincheckPart").orNull?.let { asked ->
            val part = asked.substringBefore('/').toInt()
            val parts = asked.substringAfter('/').toInt()
            require(part in 1..parts) { "lincheckPart=$asked: a part from 1 to $parts" }
            val dirs = testClassesDirs

            fun outer(file: String) = file.substringBefore('$').removeSuffix(".class")
            val names by lazy {
                val files = dirs.asFileTree.files
                files.mapTo(sortedSetOf()) { outer(it.name) }.filter { "Lincheck" in it }
            }
            include { it.isDirectory || names.indexOf(outer(it.name)).let { at -> at >= 0 && at % parts == part - 1 } }
        }
    }
    tasks.named<Test>("jvmTest") {
        filter {
            excludeTestsMatching("*Lincheck*")
            excludeTestsMatching("*BogoJvmTest*")
            excludeTestsMatching("com.ditchoom.tcp.retained.*")
            isFailOnNoMatchingTests = false
        }
    }
}

// What the library retains per idle connection (live heap and direct memory, slope between 1k and 10k connections): its own
// task, because it opens ten thousand descriptors and settles the heap between counts, which no timing-sensitive lane should
// share. `-Pretained.report=<dir>` adds the class-histogram diff and the NMT summary per case.
// Two retained-memory runs at once (an agent's, a gate's) exhaust the machine's ephemeral ports (each leaves ten thousand connections in
// TIME_WAIT), and every other test then fails to bind or dial. One run at a time, machine-wide: a file lock in the temp dir, waited for
// with a bound, released by a finalizer task that runs even when the tests fail.
class RetainedLock {
    var channel: FileChannel? = null
    var lock: FileLock? = null
}
val retainedLock = RetainedLock()
tasks.register("releaseRetainedMemoryLock") {
    doLast {
        retainedLock.lock?.release()
        retainedLock.channel?.close()
        retainedLock.lock = null
        retainedLock.channel = null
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
        // Polls for up to 90 minutes (a full run is about 40): the message names the file, and its holder is the other run.
        repeat(5_400) {
            val taken =
                try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
            if (taken != null) {
                retainedLock.channel = channel
                retainedLock.lock = taken
                return@doFirst
            }
            Thread.sleep(1_000)
        }
        channel.close()
        throw GradleException("another retained-memory run held $file for 90 minutes")
    }
    description = "Measures and gates the heap and direct bytes the TCP and TLS sockets retain per idle connection"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
    maxHeapSize = "2g"
    jvmArgs("-XX:NativeMemoryTracking=summary")
    listOf("retained.report", "retained.few", "retained.many", "retained.classpathFile").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
    testLogging { showStandardStreams = true }
}

afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    // By class file, as :quic-quiche's: the meter of these needs java.lang.foreign, which a JDK 17 launcher does not have.
    tasks.withType<Test>().matching { it.name != "retainedMemoryTest" }.configureEach { exclude("com/ditchoom/tcp/retained/**") }
    tasks.named<Test>("retainedMemoryTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter { includeTestsMatching("com.ditchoom.tcp.retained.*Test") }
    }
}

// The TCP seat's and TLS write path's allocation gates again with C2 off: a 0 B pass that only C2's escape analysis earns
// shows here as bytes, as it would on a cold JVM, on Android's interpreter, or under a profiler. Part of `check`.
tasks.register<Test>("jvmAllocationC1Test") {
    description = "Runs the TCP seat's and the TLS write path's allocation gates with -XX:TieredStopAtLevel=1 (no C2)"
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
            includeTestsMatching("com.ditchoom.tcp.internal.seat.*AllocationTest")
            includeTestsMatching("com.ditchoom.tcp.SelectorBoxesAllocationTest")
            includeTestsMatching("com.ditchoom.tcp.TlsRecordsAllocationTest")
            includeTestsMatching("com.ditchoom.tcp.TcpLoopCallbackAllocationTest")
            includeTestsMatching("com.ditchoom.tcp.TcpSuspendHandlerAllocationTest")
            includeTestsMatching("com.ditchoom.tcp.internal.seat.LoopBuffersTest.aTakeAndGiveBackAllocateNothingOnceWarm")
            includeTestsMatching(
                "com.ditchoom.tcp.internal.seat.SeatReaderUnreadTest.rawReadsWithUnreadRestsCostNothingBeyondTheReadersOwnFrames",
            )
        }
    }
}
tasks.named("check") { dependsOn("jvmAllocationC1Test") }

// The JDK's selector boxes every ready descriptor past Integer's cache (above 127) into a 16 B Integer, which no code of ours can
// remove. The other allocation tasks widen that cache (-XX:AutoBoxCacheMax, root build.gradle.kts) so a gate measures our code and not
// how many descriptors its JVM holds; this one leaves the JVM's cache as a server runs it and pins the 16 B (a wait's and a write
// ready's box, SeatAllocationTest's high-descriptor tests): the cost a server with over 127 open descriptors pays on every event.
tasks.register<Test>("jvmAllocationNarrowCacheTest") {
    description = "Pins the JDK selector's 16 B Integer box on a descriptor past Integer's cache, with the cache at its default"
    group = "verification"
    dependsOn("compileTestKotlinJvm")
}

afterEvaluate {
    val jvmTestTask = tasks.named<Test>("jvmTest").get()
    tasks.named<Test>("jvmAllocationNarrowCacheTest") {
        testClassesDirs = jvmTestTask.testClassesDirs
        classpath = jvmTestTask.classpath
        filter {
            val seat = "com.ditchoom.tcp.internal.seat.SeatAllocationTest"
            includeTestsMatching("$seat.aReadThatWaitsOnAHighDescriptorCostsTheLoopOnlyTheJdkSelectorsBoxes")
            includeTestsMatching("$seat.aWriteParkedOnAHighDescriptorCostsTheLoopOnlyTheJdkSelectorsBoxes")
        }
    }
}
tasks.named("check") { dependsOn("jvmAllocationNarrowCacheTest") }

// Test helpers that commonTest and androidInstrumentedTest both need: the instrumented tests share commonTest's
// source-set tree (root build.gradle.kts), so one srcDir on commonTest reaches both. Kept one internal copy, unpublished.
val acceptedSocketScopeDir = layout.projectDirectory.dir("src/acceptedSocketScope/kotlin")
kotlin.sourceSets.named("commonTest") { kotlin.srcDir(acceptedSocketScopeDir) }

// Test helpers shared with :socket's byte-verb tests (read-helpers, scripted links, a frame machine).
kotlin.sourceSets.named("commonTest") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("src/commonTestSupport/kotlin")) }

// The test certificate this module's TLS tests (and :http3's stacked suite) serve.
kotlin.sourceSets.named("commonTest") { kotlin.srcDir(layout.projectDirectory.dir("src/commonTestSupport/kotlin")) }

// The harness endpoints the root project generates from test-harness/harness.env (`:generateHarnessConfig`).
val rootHarnessConfig = rootProject.tasks.named("generateHarnessConfig")
kotlin.sourceSets.named("commonTest") {
    kotlin.srcDir(
        rootHarnessConfig.map {
            rootProject.layout.buildDirectory
                .dir("generated/harness/commonTest")
                .get()
        },
    )
    // The random model of the byte verbs (TextCodec, bytesOf), which :socket's and :quic-quiche's tests run too.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("src/scopedIoModel/kotlin"))
}
tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
    dependsOn(rootHarnessConfig)
}

// The TCP server handshake's allocation gate (AppleServerHandshakeGates): counted on the optimized macOS arm64 test binary
// with the collector's heap account, so it runs in a task of its own, never in a native test lane.
tasks
    .withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>()
    .matching { it.name != "macosArm64AllocationGateTest" }
    .configureEach { filter.excludeTestsMatching(tcpAllocationGateClass) }
tasks.matching { it.name == "macosArm64AllocationGateTest" }.configureEach {
    doNotTrackState("an allocation gate measures the run it is in; a cached result is not a measurement")
}

tasks.register("nativeAllocationGate") {
    group = "verification"
    description = "Runs the TCP server handshake's allocation gate on the macOS arm64 release test binary"
    dependsOn("macosArm64AllocationGateTest")
}

// The Linux native tests' default trust, with the harness root added, for that test process alone.
// TlsConformanceTests and TlsValidPathConformanceTests connect with TlsConfig.Default to the harness's valid.test certificate,
// which the harness's own root signs. That root is regenerated with each worktree's certs, so one installed in the system store
// goes stale. CI still installs it there; a local run needs no system change: the task writes a bundle of the system's roots
// plus the current harness root under build/ and names it in SSL_CERT_FILE, which the Linux client reads for its default trust. With no harness root, or no system
// bundle, the variable is left unset and the system's roots alone are trusted, as before.
val harnessCaFile =
    rootProject.layout.projectDirectory
        .file("test-harness/tls/certs/ca.crt")
        .asFile
val harnessCaBundle =
    layout.buildDirectory
        .file("harness-ca/ca-bundle.crt")
        .get()
        .asFile
listOf("linuxX64Test", "linuxArm64Test").forEach { name ->
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().matching { it.name == name }.configureEach {
        // BoGo (tcp/bogo): the runner's directory, the ledger it is held to and the run's folder, for BogoLinuxTest only (it does nothing without).
        providers.gradleProperty("bogo.runner").orNull?.let { environment("BOGO_RUNNER", it) }
        providers.gradleProperty("bogo.out").orNull?.let { environment("BOGO_OUT", it) }
        environment("BOGO_ENGINE", "BoringSSL bundle $boringsslBundleVersion")
        providers.gradleProperty("bogo.only").orNull?.let { environment("BOGO_ONLY", it) }
        environment(
            "BOGO_LEDGER",
            providers
                .gradleProperty("bogo.ledger")
                .orElse(
                    layout.projectDirectory
                        .file("bogo/ledger-linux.txt")
                        .asFile.path,
                ).get(),
        )
        doFirst {
            val systemBundle =
                listOf(
                    "/etc/ssl/certs/ca-certificates.crt",
                    "/etc/pki/tls/certs/ca-bundle.crt",
                    "/etc/ssl/ca-bundle.pem",
                    "/etc/ssl/cert.pem",
                ).map(::File).firstOrNull { it.isFile }
            if (harnessCaFile.isFile && systemBundle != null) {
                harnessCaBundle.parentFile.mkdirs()
                harnessCaBundle.writeText(systemBundle.readText().trimEnd() + "\n" + harnessCaFile.readText().trimEnd() + "\n")
                environment("SSL_CERT_FILE", harnessCaBundle.absolutePath)
            }
        }
    }
}
