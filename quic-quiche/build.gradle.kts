import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.maven.publish)
    // Version pinned in settings.gradle.kts (pluginManagement resolutionStrategy → boringsslPluginVersion,
    // default 0.0.6). The plugin resolves from the Gradle Plugin Portal.
    id("com.ditchoom.boringssl.provision")
    signing
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Engines) {
    // the shared-port connect and serve take an AnyPeerDatagramChannel; the engine datapath is its UdpSocket; api
    mayUse(":udp")
    // the JNI/FFM binding of libditchoom_qnet and its load; the library ships in udp-natives-<host>
    mayUse(":udp-natives")
    // the owned loop shared parts: poller seam, port, inbox, deadlines
    mayUse(":io-loop")
    // UDP and QUIC are datagram transports: no runtime path of theirs, however long, may reach :tcp.
    runtimeNeverReaches(":tcp")
}

// :quic-quiche is the QUIC engine: Cloudflare quiche on jvm, android, linux, macOS and iOS, the natives' build, and the
// entry (`Quiche`, a QuicEngine) an application passes to :quic-quiche's `QuicConnection.connect` / `QuicListener.bind`.
// js, wasmJs, tvOS and watchOS have no engine: a connect or a serve there answers a typed refusal. The contract is
// :quic-quiche, whose API this module implements.

// The host OS decides which quiche shared library and JNI shim the JVM tests load (isMacOS / isLinux). It
// is the JVM's own answer, on any architecture: Kotlin/Native's `HostManager.hostIsLinux` is true only on
// linux-x64, the one Linux host its compiler runs on, and a linux-arm64 host builds JVM natives too.
// K/N targets: Apple on a macOS host, Linux on a Linux host Kotlin/Native compiles on, unless
// `-PappleTargets=false` / `-PlinuxTargets=false` (see the root build.gradle.kts).
val isMacOS = org.jetbrains.kotlin.konan.target.HostManager.hostIsMac
val isLinux = System.getProperty("os.name") == "Linux"

// :udp-natives' multi-release tier (the FFM binding of libditchoom_qnet), as classes: this module's own FFM tier and its tests
// reach it directly, where a consumer of the jar gets it through the jar's META-INF/versions/21.
evaluationDependsOn(":udp-natives")
val udpNativesJava21Classes: FileCollection =
    project(":udp-natives")
        .extensions
        .getByType<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension>()
        .jvm()
        .compilations["java21"]
        .output
        .classesDirs
val appleTargets =
    isMacOS && providers.gradleProperty("appleTargets").map(String::toBooleanStrict).getOrElse(true)
val linuxTargets =
    org.jetbrains.kotlin.konan.target.HostManager.hostIsLinux &&
        providers.gradleProperty("linuxTargets").map(String::toBooleanStrict).getOrElse(true)
val isRunningOnGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

// ⚠️ NATIVE-INPUT REGIONS. Every line between a `region quiche-native-inputs` marker and its
// `endregion` is an input of a quiche native binary: the source patches, the cargo / NDK / clang
// invocations, the JNI shim build, the BoringSSL bundle pin. Two things hash exactly those lines, so a
// change here rebuilds the natives and nothing else does:
//   * quichePatchDigest below, embedded in the `.built-…` markers of the cached natives, and
//   * .github/scripts/quiche-native-inputs.sh, which keys every CI native cache (with the quiche
//     version, the boring-crate pin, quiche_jni.c and quiche.h).
// Code that decides what a native binary contains goes INSIDE a region. Test, fuzz, packaging and
// publishing config goes OUTSIDE, so editing it does not recompile quiche. Both consumers fail loudly if
// the markers are not exactly two balanced regions.
// region quiche-native-inputs
// quiche version — centralized in gradle/libs.versions.toml
val quicheVersion = libs.versions.quiche.get()

/**
 * rustc flags of every quiche build: opt-level=3 as quiche's own release profile, because the packet-path
 * calls (`quiche_conn_recv`, `quiche_conn_send`) are the largest part of a connection's CPU. One codegen unit,
 * and no LTO: BoringSSL's archives carry no bitcode.
 */
val quicheRustcOpt = "-C opt-level=3 -C codegen-units=1"

/**
 * cargo profile of every quiche build, as environment (`-C lto` cannot ride RUSTFLAGS: cargo adds `-C embed-bitcode=no` to a
 * staticlib, which rustc refuses beside it). Fat LTO is over the Rust crates only (BoringSSL's C objects stay as they are, which
 * is what the "no LTO" note above was about: thin LTO/embed-bitcode want bitcode from them). `panic = abort` costs no behaviour:
 * quiche's ffi is `extern "C"`, where a panic aborts the process already. Measured (x86-64 Linux, in-process pairs, 8 interleaved
 * rounds, one pinned core): 192 MiB bulk +10%, 64-byte echoes +26%, handshakes +3%; iOS arm64 app zip -7%.
 */
val quicheCargoProfile = mapOf("CARGO_PROFILE_RELEASE_LTO" to "fat", "CARGO_PROFILE_RELEASE_PANIC" to "abort")

/**
 * Whether the PRODUCTION natives are built with quiche's cargo `qlog` feature. They are not: qlog is a diagnostic, and carrying
 * serde_json, the qlog crate and the event plumbing in every shipped library cost size and hot-path time. The one flavour that
 * ships (`libquiche`) therefore has no qlog, and `quiche_conn_set_qlog_path` stays exported as a stub that answers false
 * ([patchQuicheQlogStub]), so no binding changes and a connection that asked for qlog runs on, told so
 * (`TraceEvent.QlogUnavailable`). qlog comes from `libquiche_diag` (`:quic-quiche-diag`, JVM hosts), which tests, the interop
 * gate, device probes and walks use. `-PquicheQlog=true` builds the production-named natives WITH qlog for a probe or walk
 * app on a target that has no diag flavour (Android, Apple static, Linux static); it is never set by a release build.
 */
val quicheQlogOptIn: Boolean = providers.gradleProperty("quicheQlog").orNull == "true"

/** Whether this flavour is built with quiche's `qlog` feature: the diagnostic and simulation ones always, the production one only on request. */
val QuicheFlavour.qlog: Boolean
    get() = if (this === QuicheFlavour.Production) quicheQlogOptIn else true

/** The cargo feature list of a quiche build: [base] plus `qlog` when this build carries it. */
fun quicheFeatureList(
    base: String,
    qlog: Boolean,
): String = if (qlog) "$base,qlog" else base
val quicheSha256 = libs.versions.quicheSha256.get()
val quicheBoringCrateVersion = libs.versions.quicheBoringCrate.get()
val quicheBuildDir = layout.buildDirectory.dir("quiche")

// Digest of the native-input regions of THIS build script — the single source of truth for every quiche
// source patch (patchQuicheForCallerClock + the build.rs patches). Embedded in the .built marker so ANY
// change to how quiche source is patched changes the marker and forces a rebuild from the newly-patched
// clone. Fixes the caller-clock cache-coherence bug (#260/#263): the marker used to be version-only, so
// #260's source patch left it byte-identical and a cached pre-patch libquiche.dylib (missing
// quiche_set_virtual_time_nanos / quiche_clear_virtual_time) satisfied it → JNI shim link failure. A
// content digest can't be forgotten the way a hand-bumped version token can — which is exactly the
// failure mode that caused the incident. It covers the regions, not the whole file: this script is 7,000
// lines and most of them configure tests, so a digest of all of it invalidated the natives on nearly
// every commit.
// The boring-crate pin is folded in because it changes the source build too, and lives in the version
// catalog rather than this script.
val quichePatchDigest: String =
    run {
        val regionMarker = "// region quiche-native-inputs"
        val endMarker = "// endregion quiche-native-inputs"
        val inputs = StringBuilder()
        var inRegion = false
        var regions = 0
        for (line in buildFile.readLines()) {
            when (line.trim()) {
                regionMarker -> {
                    check(!inRegion) { "nested `$regionMarker` in $buildFile" }
                    inRegion = true
                    regions++
                }
                endMarker -> {
                    check(inRegion) { "`$endMarker` without a region in $buildFile" }
                    inRegion = false
                }
                else -> if (inRegion) inputs.append(line).append('\n')
            }
        }
        check(!inRegion && regions == 2) { "expected exactly 2 `$regionMarker` regions in $buildFile, found $regions" }
        MessageDigest
            .getInstance("SHA-256")
            .digest(inputs.toString().toByteArray() + quicheBoringCrateVersion.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(12)
    }

repositories {
    // Scoped mavenLocal: resolves the canonical :boringssl-canonical OWNER klib from ~/.m2, filtered to
    // com.ditchoom.boringssl.* so no unrelated ~/.m2 artifact can shadow a real Central dependency
    // (mirrors settings.gradle.kts). No-op for the stable 0.0.6 default resolve (from Maven Central).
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

// Canonical BoringSSL bundle (commit 44b3df6f) via the provision plugin. quiche's Linux libquiche.a is
// built against THIS external bundle (ffi,qlog), and its external SSL_/EVP_ refs resolve at the final
// K/N link against the single :boringssl-canonical owner klib (contributed transitively via project(":")).
// Defaults resolve the published stable 0.0.6 (checksum-pinned bundle from the GitHub Release); every
// value is overridable via -P (see the base :socket build.gradle.kts for the full property set).
val boringsslBundleVersion = providers.gradleProperty("boringsslBundleVersion").getOrElse("0.0.6")
val boringsslLocalBundle = providers.gradleProperty("boringsslLocalBundle").orNull
val boringsslOwnerVersion = providers.gradleProperty("boringsslOwnerVersion").getOrElse("0.0.6")

boringssl {
    version = boringsslBundleVersion
    boringsslLocalBundle?.let { p ->
        val f = file(p)
        localDist = if (f.isAbsolute) f else rootDir.resolve(p)
    }
}

/**
 * The Rust toolchain every cargo build in this file runs, addressed by its own `bin` directory. Each cargo
 * child gets that directory first on its PATH, so the `rustc` cargo resolves belongs to the same toolchain.
 */
sealed interface RustToolchain {
    val binDir: File

    /**
     * rustup's active toolchain. Preferred over a `cargo` earlier on PATH: Homebrew's `rust` formula has its
     * own sysroot, which holds only the host target and sees none of the targets rustup installed.
     */
    data class Rustup(
        override val binDir: File,
    ) : RustToolchain

    /** No rustup: the `cargo` on PATH. */
    data class Unmanaged(
        override val binDir: File,
    ) : RustToolchain
}

val RustToolchain.cargo: String get() = binDir.resolve("cargo").absolutePath

fun RustToolchain.childPath(): String = binDir.absolutePath + File.pathSeparator + System.getenv("PATH").orEmpty()

/** Trimmed stdout of [command], run in the repository root (so rustup reads `rust-toolchain.toml`), or why it did not exit 0 with output. */
fun commandOutput(vararg command: String): Result<String> =
    runCatching {
        val process =
            ProcessBuilder(*command)
                .directory(rootDir)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val out =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        val exit = process.waitFor()
        if (exit != 0 || out.isEmpty()) throw GradleException("`${command.joinToString(" ")}` exited $exit")
        out
    }

/**
 * The one Rust version every build of a published binary uses: the `channel` of `rust-toolchain.toml` at the repository root. CI installs it
 * from the same file (`.github/actions/rust-toolchain`) and `quiche-native-inputs.sh` keys the native caches on it. Updating it:
 * docs/docs/quic/cargo-lock.md.
 */
val pinnedRust: String by lazy {
    val file = rootDir.resolve("rust-toolchain.toml")
    Regex("""(?m)^\s*channel\s*=\s*"([^"]+)"""").find(file.readText())?.groupValues?.get(1)
        ?: throw GradleException("$file has no `channel = \"<version>\"`: it names the one Rust version every native build uses")
}

val rustToolchain: RustToolchain by lazy {
    val home = System.getProperty("user.home")
    val toolchain: RustToolchain =
        commandOutput("rustup", "which", "cargo")
            .recoverCatching { commandOutput("$home/.cargo/bin/rustup", "which", "cargo").getOrThrow() }
            .map<RustToolchain, String> { RustToolchain.Rustup(File(it).parentFile) }
            .recoverCatching { RustToolchain.Unmanaged(File(commandOutput("which", "cargo").getOrThrow()).parentFile) }
            .getOrElse {
                throw GradleException(
                    "cargo not found. Install Rust $pinnedRust: " +
                        "curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- --default-toolchain $pinnedRust",
                )
            }
    // rustup honours rust-toolchain.toml, but a cargo that rustup does not manage (Homebrew's, a distro's) ignores it, and so does a
    // rustup whose override was changed by hand: whatever cargo this is, its rustc must be the pinned version, or the published bytes
    // would depend on the machine.
    val rustc = commandOutput(toolchain.binDir.resolve("rustc").absolutePath, "--version").getOrElse { "unknown (${it.message})" }
    if (rustc.split(" ").getOrNull(1) != pinnedRust) {
        throw GradleException(
            "The Rust toolchain at ${toolchain.binDir} is `$rustc`, but rust-toolchain.toml pins $pinnedRust, " +
                "and published native binaries are built with exactly that version. " +
                when (toolchain) {
                    is RustToolchain.Rustup -> "Run: rustup toolchain install $pinnedRust (run in this repository, rustup then selects it)."
                    is RustToolchain.Unmanaged ->
                        "This cargo is not managed by rustup, which is the only thing that reads rust-toolchain.toml: install rustup " +
                            "(https://rustup.rs), then `rustup toolchain install $pinnedRust`, or install Rust $pinnedRust by other means and put it first on PATH."
                },
        )
    }
    logger.lifecycle("quiche cargo builds use $toolchain (rustc $pinnedRust)")
    toolchain
}

/**
 * Fails before cargo does when this toolchain's sysroot has no std for [target]. Cargo's own E0463 note
 * says `rustup target install` even when rustup has the target and a different toolchain's cargo ran.
 */
fun RustToolchain.requireTarget(target: String) {
    val sysroot = File(commandOutput(binDir.resolve("rustc").absolutePath, "--print", "sysroot").getOrThrow())
    if (sysroot.resolve("lib/rustlib/$target/lib").isDirectory) return
    throw GradleException(
        "Rust target '$target' is not installed in $this (sysroot $sysroot). " +
            when (this) {
                is RustToolchain.Rustup -> "Run: rustup target add $target"
                is RustToolchain.Unmanaged ->
                    "This cargo is not managed by rustup, so rustup cannot add targets to it: install rustup, " +
                        "then `rustup target add $target`."
            },
    )
}

// --- quiche build infrastructure ---

/** Which quiche a native build produces. */
sealed interface QuicheFlavour {
    /** The file-name stem of the engine library; its JNI shim is `<stem>_jni`. */
    val stem: String

    /**
     * The published library. Its source carries no way to steer a random draw, and (unless `-PquicheQlog=true`, for a
     * probe build) no qlog: [patchQuicheQlogStub] keeps `quiche_conn_set_qlog_path` exported as a stub that fails.
     */
    object Production : QuicheFlavour {
        override val stem = "quiche"
    }

    /**
     * The diagnostic library of [owner], which is never published: the same source and patches as [Production] built WITH
     * qlog, from a clone and a cargo target directory of [owner]'s own, under file names no published artifact uses. The
     * tests that read qlog (and the interop gate) run on it, as the seeded tests run on [Sim].
     */
    class Diag(
        val owner: Project,
    ) : QuicheFlavour {
        override val stem = "quiche_diag"
    }

    /**
     * The simulation library of [owner], which is never published: the same source and patches plus
     * [patchQuicheForSimEntropy], compiled with `--cfg socket_sim` from a clone and a cargo target directory of
     * [owner]'s own, under file names no published artifact uses.
     */
    class Sim(
        val owner: Project,
    ) : QuicheFlavour {
        override val stem = "quiche_sim"
    }
}

/** Where this flavour's natives for [platform] (`<os>-<arch>`) are written. */
fun QuicheFlavour.libsDir(platform: String): File =
    when (this) {
        QuicheFlavour.Production -> projectDir.resolve("libs/quiche/$platform")
        is QuicheFlavour.Sim -> owner.projectDir.resolve("libs/quiche-sim/$platform")
        is QuicheFlavour.Diag -> owner.projectDir.resolve("libs/quiche-diag/$platform")
    }

/** The directory holding this flavour's quiche clone and, inside it, its cargo target directory. */
fun QuicheFlavour.cloneParent(): File =
    when (this) {
        QuicheFlavour.Production -> quicheBuildDir.get().asFile
        is QuicheFlavour.Sim ->
            owner.layout.buildDirectory
                .dir("quiche")
                .get()
                .asFile
        is QuicheFlavour.Diag ->
            owner.layout.buildDirectory
                .dir("quiche")
                .get()
                .asFile
    }

/** What this flavour adds to every rustc invocation of its quiche build. */
fun QuicheFlavour.rustCfg(): String =
    when (this) {
        QuicheFlavour.Production -> ""
        is QuicheFlavour.Sim -> " --cfg socket_sim --check-cfg=cfg(socket_sim)"
        is QuicheFlavour.Diag -> ""
    }

/** The word this flavour puts in its task names and build markers. */
fun QuicheFlavour.label(): String =
    when (this) {
        QuicheFlavour.Production -> ""
        is QuicheFlavour.Sim -> "Sim"
        is QuicheFlavour.Diag -> "Diag"
    }

/** [label], and a `Q` for a production-named build that carries qlog: what a build marker and a patch stamp must tell apart. */
fun QuicheFlavour.markerTag(): String = label() + if (this === QuicheFlavour.Production && qlog) "Q" else ""

/** The names only the simulation library may contain: the entropy pin, its state, its generator and the marker. */
val quicheSimOnlyNames =
    listOf(
        "quiche_set_thread_random_state",
        "quiche_clear_thread_random_state",
        "SOCKET_RANDOM_STATE",
        "socket_splitmix64",
        "socket_quiche_sim_build",
    )

/**
 * Fails unless [library] is what [flavour] says: a production library with none of [quicheSimOnlyNames] in its
 * bytes, or a simulation library exporting the marker. Runs on each library as it is built, so a tree patched
 * for the other flavour cannot leave a library under this one's name.
 */
fun requireFlavour(
    library: File,
    flavour: QuicheFlavour,
    engine: Boolean = true,
) {
    val bytes = String(library.readBytes(), Charsets.ISO_8859_1)
    when (flavour) {
        QuicheFlavour.Production -> {
            val found = quicheSimOnlyNames.filter { it in bytes }
            if (found.isNotEmpty()) {
                throw GradleException("${library.absolutePath} is a production quiche library but contains $found")
            }
            if (engine) requireQlogAs(library, flavour, bytes)
        }
        is QuicheFlavour.Sim ->
            if ("socket_quiche_sim_build" !in bytes) {
                throw GradleException("${library.absolutePath} is a simulation quiche library without its marker symbol")
            }
        is QuicheFlavour.Diag -> {
            val found = quicheSimOnlyNames.filter { it in bytes }
            if (found.isNotEmpty()) {
                throw GradleException("${library.absolutePath} is a diagnostic quiche library but contains $found")
            }
            if (engine) requireQlogAs(library, flavour, bytes)
        }
    }
}

/** The stub's marker `socket_quiche_no_qlog_build` is in a library built without qlog and in no library built with it. */
private fun requireQlogAs(
    library: File,
    flavour: QuicheFlavour,
    bytes: String,
) {
    val stubbed = "socket_quiche_no_qlog_build" in bytes
    if (stubbed == flavour.qlog) {
        throw GradleException(
            "${library.absolutePath} is a ${flavour.stem} library that " +
                (if (flavour.qlog) "has the no-qlog stub but its flavour carries qlog" else "has qlog but its flavour ships without it") +
                ": a tree or a cache built for the other qlog setting left it here",
        )
    }
}

fun downloadQuicheSource(
    buildDir: File,
    version: String,
    @Suppress("UNUSED_PARAMETER") sha256: String,
    flavour: QuicheFlavour = QuicheFlavour.Production,
): File {
    val sourceDir = File(buildDir, "quiche-$version")

    if (!sourceDir.exists()) {
        buildDir.mkdirs()

        // git clone with --recursive to include BoringSSL submodule
        // (GitHub tarballs don't include submodules)
        logger.lifecycle("Cloning quiche $version (with BoringSSL submodule)...")
        val result =
            ProcessBuilder(
                "git",
                "clone",
                "--recursive",
                "--depth",
                "1",
                "--branch",
                version,
                "https://github.com/cloudflare/quiche.git",
                sourceDir.name,
            ).directory(buildDir)
                .inheritIO()
                .start()
                .waitFor()

        if (result != 0) {
            throw GradleException("Failed to clone quiche $version")
        }
    }

    // ⚠️ RESET THE CLONE BEFORE PATCHING. Every patch below anchors on PRISTINE upstream text, so it
    // can only be applied to an unpatched tree — and this tree is very often NOT one. CI caches
    // `quic-quiche/build/quiche` (the cargo target dir AND the clone inside it) with a
    // `restore-keys:` prefix fallback, so a change to this file misses the exact key and then restores
    // the PREVIOUS commit's already-patched source; a dev machine keeps the same clone across
    // branches for the same reason. Both then present a tree carrying the old version of a patch.
    //
    // Every edit is marker-guarded, and that guard used to be the whole story: same marker, skip,
    // "idempotent". But a marker only says "some version of this patch is present", which silently
    // built the OLD predicate under a NEW quichePatchDigest when #459's patch changed — permanently
    // wrong and self-certified fresh. Making the marker version-specific turned that into a loud
    // failure instead (`missingAnchor`: the pristine anchor is gone, because the old patch replaced
    // it), which is better and still a broken build.
    //
    // Resetting removes the whole class. The clone is a git checkout, so this is cheap and exact, and
    // it leaves `target/` alone — that is untracked, so the cargo cache this directory exists to hold
    // survives. After this, patching always starts from the same state whatever the cache held, and
    // "idempotent" means what it says. See #392.
    resetQuicheSourceToPristine(sourceDir)

    // Applied to every consumer of this clone (idempotent). Only affects the boringssl-boring-crate
    // code path; external `ffi,qlog` builds are untouched.
    patchQuicheBoringCratePin(sourceDir, quicheBoringCrateVersion)
    patchQuicheBuildRsForBoringCrate(sourceDir)
    // Make the linux cdylib emit an UNVERSIONED soname (idempotent; no-op off-linux).
    patchQuicheBuildRsForUnversionedSoname(sourceDir)
    // Make quiche's internal clock caller-drivable (RFC §6.1 caller-clock, P7). Idempotent, marker-guarded,
    // fails loudly if a quiche bump adds an un-clocked time read. Simulation-only; production keeps the real
    // clock (nothing sets the thread-local).
    patchQuicheForCallerClock(sourceDir)
    // Only the simulation library can have its own random draws (packet-number skips, path-challenge data)
    // driven from a seed. A production tree is never given that code, and the code is compiled only under a
    // cfg the production build never sets.
    when (flavour) {
        QuicheFlavour.Production -> Unit
        is QuicheFlavour.Sim -> patchQuicheForSimEntropy(sourceDir)
        is QuicheFlavour.Diag -> patchQuicheDiagSoname(sourceDir)
    }
    // Without the qlog feature `quiche_conn_set_qlog_path` stays exported as a failing stub (the production library has no
    // qlog), so the JNI, FFM and Kotlin/Native bindings are unchanged. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheQlogStub(sourceDir)
    // quiche's qlog file is written through a BufWriter: a connection still open when its process ends leaves the file cut off mid-record.
    // A LineWriter puts every whole record on disk as it is logged. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheQlogWholeRecords(sourceDir)
    // A server given as an IP address is matched against the certificate's IP SANs and sends no SNI. Idempotent, fails loudly.
    patchQuicheHostNameForIpLiteral(sourceDir)
    // Give Apple targets a real `quiche_send_info.at` (upstream writes zero there). Applied after the caller
    // clock so it reads `crate::now()`. Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePacingTimeOnApple(sourceDir)
    // The same for Windows, on the clock System.nanoTime reads there. Idempotent, fails loudly on drift.
    patchQuichePacingTimeOnWindows(sourceDir)
    // Give ffi.rs' `TransportParams` the `#[repr(C)]` it is missing upstream, so its ABI matches what
    // quiche.h declares. Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheTransportParamsRepr(sourceDir)
    // Stop `retire_dcid` from re-linking a spare DCID to a path that is no longer active, so a
    // migrated-from path becomes evictable and the 4th migration stops failing (#395). Idempotent,
    // fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheRetireDcidNoRelink(sourceDir)
    // Let an ACK that acknowledges nothing a given path sent still advance that path's loss detection,
    // so a path the peer migrated away from cannot orphan its in-flight packets forever (#393).
    // Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheOrphanPathLoss(sourceDir)
    // Requeue the frames an evicted path still owed the peer onto the active path, so evicting a path
    // with data in flight cannot leave a permanent hole in a stream. Idempotent, fails loudly on drift.
    // See the KDoc.
    patchQuicheEvictedPathFramesRequeued(sourceDir)
    // Let a server retire the connection id of a path its peer abandoned, so late probes cannot fill the
    // path table and refuse every new 4-tuple for the rest of the connection. Idempotent, fails loudly on
    // drift. See the KDoc.
    patchQuicheServerReleasesAbandonedPaths(sourceDir)
    // Let a server retire the connection id of a validated path its peer left without a probe (a NAT rebinding), once
    // the path it moved to validates. Applied after patchQuicheServerReleasesAbandonedPaths, whose function it extends.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheServerReleasesLeftPaths(sourceDir)
    // Let a server follow a peer back onto an address whose validation failed with a fresh validation, instead of making
    // that failed path active, which leaves no active path and closes the connection with PROTOCOL_VIOLATION.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheFailedPathRevalidates(sourceDir)
    // A PATH_CHALLENGE that loss detection (not a loss timer) declares lost is asked again, so a server whose challenge was
    // dropped while the connection carries traffic does not wait for a loss timer that traffic keeps pushing back.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheLostChallengeIsAskedAgain(sourceDir)
    // Make a packet whose DCID quiche has already retired a DROP instead of a fatal InvalidState, so a
    // reordered in-flight packet from a path the peer just migrated away from cannot kill a healthy
    // connection (#437 residue). Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheRetiredCidRecvIsDrop(sourceDir)
    // Never queue a NEW_CONNECTION_ID for a source id the peer has retired, so a lost advertisement the peer
    // answered with RETIRE_CONNECTION_ID cannot make every later send fail with InvalidState (the interop
    // runner's handshakeloss / handshakecorruption against quinn). Idempotent, fails loudly on drift.
    patchQuicheRetiredScidIsNotAdvertised(sourceDir)
    // Ignore a RETIRE_CONNECTION_ID for an id already retired even when one id is left, instead of closing
    // with PROTOCOL_VIOLATION (the interop runner's handshakeloss / handshakecorruption against quinn, after
    // the previous patch). Idempotent, fails loudly on drift.
    patchQuicheRepeatedRetirementIsIgnored(sourceDir)
    // Receive a packet bearing a source id the peer has just retired when it arrives on a path quiche still
    // holds, so a peer's last packets on a slower path the client left are not dropped behind the faster
    // RETIRE_CONNECTION_ID. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheRetiredScidStillReceivedOnAHeldPath(sourceDir)
    // Send a CONNECTION_CLOSE made before the handshake is confirmed in a 1-RTT packet as well as the
    // Handshake one, so a peer that has already confirmed and discarded its Handshake keys can read it.
    // Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheCloseBeforeConfirmationAlsoInOneRtt(sourceDir)
    // A closing connection picks a handshake packet number space only for the ACK it owes there, so a PTO probe, lost
    // frames or CRYPTO data it will never send cannot take every packet and keep its CONNECTION_CLOSE from leaving.
    // Applied after patchQuicheCloseBeforeConfirmationAlsoInOneRtt, whose edits share write_pkt_type. Idempotent, fails
    // loudly on drift. See the KDoc.
    patchQuicheClosingSendsNoProbes(sourceDir)
    // An unvalidated server pads each datagram carrying an Initial to 1200 bytes and charges the padding against its
    // anti-amplification budget, waiting for more client bytes when the budget cannot pay for it. Idempotent, fails
    // loudly on drift. See the KDoc.
    patchQuicheInitialPaddingWithinAmplificationBudget(sourceDir)
    // Export `Connection::early_data_reason` through the C FFI, the one 0-RTT fact the C API lacks:
    // whether the server accepted early data. Idempotent, fails loudly if upstream exports it itself.
    patchQuicheEarlyDataReasonFfi(sourceDir)
    // Export whether any stream still has data (or a FIN) the peer has not acknowledged, the fact a
    // graceful close waits for. Idempotent, fails loudly on drift OR on an upstream export. See the KDoc.
    patchQuicheStreamDataUnacknowledgedFfi(sourceDir)
    // Count the ack-eliciting packets that arrive after a gap of at least two packet numbers (a loss or a
    // reorder: RFC 9000 §13.2.1's immediate-ACK trigger) and export the count, so a receiver that never has packets of
    // its own lost can still see loss. Idempotent, fails loudly on drift OR on an upstream export. See the KDoc.
    patchQuicheRecvGapCounter(sourceDir)
    // Export the peer's certificate chain (quiche's C API has only the leaf), for SecTrust on iOS and
    // ServerCertVerifier. Idempotent, fails loudly on drift OR on an upstream export. See the KDoc.
    patchQuichePeerCertChainFfi(sourceDir)
    // Keep a stream's FIN queued until a frame carries it and owed until the peer acknowledges it, so a
    // FIN written behind a retransmission is still sent and a send side is not complete before its FIN
    // is delivered. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheFinIsSentUntilAcknowledged(sourceDir)
    // Export a stream's send-side counts (bytes written, sent, acknowledged) and keep them after the stream's send side is
    // reset, so a cancelled stream block can be reset once what it wrote is acknowledged, and a shutdown can report what
    // each stream left undelivered. Applied after patchQuicheFinIsSentUntilAcknowledged, whose `reset()` edits it anchors
    // beside. Idempotent, fails loudly on drift OR on an upstream export. See the KDoc.
    patchQuicheStreamSendCountsFfi(sourceDir)
    // Keep the FIN of a STREAM frame whose bytes the reader has already consumed, so a FIN that only
    // ever arrives on such a retransmission still ends the stream. Idempotent, fails loudly on drift OR
    // on an upstream fix. See the KDoc.
    patchQuicheDuplicateDataFinIsKept(sourceDir)
    // Collect a stream whose receive side the application shut down once the peer's final size arrives, so its
    // stream credit comes back. Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheDrainedStreamIsCollected(sourceDir)
    // Arm the Application Data PTO only once the handshake is CONFIRMED (RFC 9002 §6.2.1), not once it is
    // complete, so a client whose Finished is lost re-sends it at every PTO instead of every other one.
    // Idempotent, fails loudly on drift OR on an upstream fix. See the KDoc.
    patchQuichePtoWaitsForConfirmation(sourceDir)
    // Read a peer's key update once the handshake is complete rather than only once it is confirmed, so a
    // client whose HANDSHAKE_DONE was lost can still read the server's later packets. Idempotent, fails
    // loudly on drift OR on an upstream fix. See the KDoc.
    patchQuichePeerKeyUpdateReadBeforeConfirmation(sourceDir)
    // Make every PTO probe in the Initial and Handshake spaces carry the oldest unacknowledged CRYPTO
    // bytes instead of a bare PING, so a lost ClientHello or Finished is not stranded behind one lucky
    // datagram. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheHandshakeProbesCarryCrypto(sourceDir)
    // A server re-sends a lost handshake flight, both spaces at once, when the client's repeated
    // ClientHello shows it was lost and on every PTO before confirmation, instead of one space per PTO.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheLostFlightIsResentWhole(sourceDir)
    // An Initial PTO probe's datagram carries the Handshake packets behind it even when a second probe is due.
    // Applied after patchQuicheLostFlightIsResentWhole. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheProbeDatagramCarriesHandshake(sourceDir)
    // A server's PTO probe carries HANDSHAKE_DONE while the client has not acknowledged it, rather than a
    // bare PING. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheHandshakeDoneRidesEveryProbe(sourceDir)
    // A server buffers 1-RTT packets that arrive before its handshake completes and processes them once it
    // does, as it already did 0-RTT ones. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheEarlyOneRttIsBuffered(sourceDir)
    // A client keeps the first few Handshake packets that arrive before it has Handshake keys and reads them once
    // it does (RFC 9001 §4.1.4), so a lost ServerHello does not cost the server its whole flight. Applied after
    // patchQuicheEarlyOneRttIsBuffered, whose edits it extends. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheClientKeepsEarlyHandshakePackets(sourceDir)
    // Export whether the handshake is CONFIRMED (RFC 9001 §4.1.2), which the C API lacks: a client must not
    // migrate before it (RFC 9000 §9), and is complete one round trip earlier. Idempotent, fails loudly on
    // drift OR on an upstream export. See the KDoc.
    patchQuicheHandshakeConfirmedFfi(sourceDir)
    // Read a datagram on past a coalesced long-header packet quiche cannot process (RFC 9000 §12.2), so a
    // 1-RTT CONNECTION_CLOSE behind a Handshake packet whose keys are gone is not dropped with it.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheCoalescedPacketsAfterAnUndecryptableOne(sourceDir)
    // Reset the PTO backoff when Initial or Handshake keys are discarded (RFC 9002 §6.2.1, A.10), in both
    // recovery implementations. Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePtoBackoffResetsOnKeyDiscard(sourceDir)
    // A client's Handshake PTO probe also re-sends its oldest unacknowledged 1-RTT data, which a server
    // that has confirmed can read (RFC 9002 §6.2.4). Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheHandshakeProbeCarriesAppData(sourceDir)
    // The 1-RTT data a client's Handshake probe re-sends leaves in a datagram of its own, so a confirmed peer
    // that drops a datagram's undecryptable Handshake packet still reads it. Idempotent, fails loudly on drift.
    patchQuicheProbeAppDataInItsOwnDatagram(sourceDir)
    // Export quiche_conn_probe_now: a network that came back has the PTO's probes sent at once, past a congestion
    // window the outage's own probes filled (RFC 9002 §6.2.4). Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheProbeNowFfi(sourceDir)
    // Export quiche_config_set_initial_rtt and a ceiling on the PTO interval held until the first application-space
    // RTT sample after confirmation, so retransmit gaps follow the caller's prior and growth rule until the
    // connection has a sample of its own. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheHandshakePtoCeiling(sourceDir)
    // A client confirms its handshake when the peer acknowledges a 1-RTT packet (RFC 9001 §4.1.2), no send arms the
    // Application Data PTO before confirmation, and a PTO with no space to probe counts nothing. Applied after
    // patchQuicheHandshakePtoCeiling, whose PTO edits share the recovery functions. Idempotent, fails loudly on drift.
    patchQuicheOneRttAckConfirms(sourceDir)
    // A client keeps its PTO backoff on an acknowledgement until it knows the server validated its address (RFC 9002
    // §6.2.1), so a peer that acknowledges its Initials without ever answering does not hold it to a probe every few
    // milliseconds. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheClientPtoBackoffKeptUntilAddressValidated(sourceDir)
    // A path already validated is never failed by PATH_CHALLENGEs counted lost, and a connection left with no path
    // closes with NO_VIABLE_PATH instead of no error. Applied after patchQuicheRetireDcidNoRelink, whose edit of
    // the same branch it guards. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheValidatedPathSurvivesProbeLoss(sourceDir)
    // Export quiche_conn_requeue_path: a client that migrated away from a path whose socket is gone resends what that
    // path had in flight now, from the active path. Applied after patchQuicheEvictedPathFramesRequeued, whose recovery
    // methods it uses. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheRequeuePathFfi(sourceDir)
    // Export quiche_conn_retire_path_dcid: a client retires the destination id the path it left uses now, which a peer's
    // Retire Prior To may have changed since the path was made. Applied after patchQuicheRetireDcidNoRelink, whose
    // retire_dcid it calls. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheRetirePathDcidFfi(sourceDir)
    // Export quiche_conn_probe_path_with: a probe that seeds a new path's RTT from the caller's prior for its link and
    // sends its PATH_CHALLENGE past the congestion window. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheProbePathWithFfi(sourceDir)
    // A client probe of a 4-tuple quiche holds a path the client left at forgets that path and probes a new one, so a
    // socket the OS hands a port the connection had before can be migrated to. Applied after
    // patchQuicheProbePathWithFfi, whose function it edits. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheProbeReplacesLeftPath(sourceDir)
    // A server's transport parameters are encoded into a buffer that holds every parameter a server can send, so a server
    // that sends the retry and datagram parameters beside long ones still accepts a connection. Idempotent, fails loudly on
    // drift OR on an upstream fix. See the KDoc.
    patchQuicheTransportParamsFitTheirBuffer(sourceDir)
    // A connection that is closing writes its CONNECTION_CLOSE whatever the congestion window holds (RFC 9002 section 7).
    // Applied after patchQuicheCloseBeforeConfirmationAlsoInOneRtt, whose 1-RTT copy it lets out. Idempotent, fails loudly
    // on drift OR on an upstream fix. See the KDoc.
    patchQuicheCloseIgnoresCongestionWindow(sourceDir)
    // NEW_TOKEN on both sides (RFC 9000 §8.1.3): a client keeps and sends tokens, a server sends them and lifts the
    // anti-amplification limit for a client that presented a valid one. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheNewTokenFfi(sourceDir)
    // A resumed client takes the peer's stream limits from the handshake, not the larger of them and the ticket's, unless
    // its early data was accepted (RFC 9000 §7.4.1). Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheResumedStreamLimitsFromTheHandshake(sourceDir)
    // A client whose 0-RTT was rejected keeps none of its streams, when the connection asks (RFC 9001 §4.6.2): the core
    // replays what it wrote. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheRejectedEarlyDataIsDropped(sourceDir)
    // A resumed client forgets the ticket's stateless reset token (RFC 9000 §7.4.1), so a reset for the ticket's
    // connection does not end the new one. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheResumedSessionForgetsResetToken(sourceDir)
    // A new_scid refused at capacity raises no Retire Prior To. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheNewScidChecksCapacityFirst(sourceDir)
    // What a client's push-out of its own ids is decided on, read from quiche. Idempotent, fails loudly on drift.
    patchQuicheOwnIdsFfi(sourceDir)
    // A path sends its first PMTU probe once it has sent twenty probes' worth of bytes, and until then recovery counts
    // the 1200-byte datagrams it sends. Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePmtudWaitsForBulk(sourceDir)
    // A path's PMTU discovery probes up to what the endpoint advertises it receives, its interface's ceiling, and never
    // past what the peer advertises. Applied after patchQuichePmtudWaitsForBulk, whose pmtud.rs edits it sits beside.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePmtudProbesToReceiveCeiling(sourceDir)
    // Export the frame type a peer's transport CONNECTION_CLOSE blamed, which quiche parses and drops. Idempotent,
    // fails loudly on drift OR on an upstream export. See the KDoc.
    patchQuichePeerCloseFrameTypeFfi(sourceDir)
    // A stateless reset is read against the token of every peer id in use, not only the handshake's. Idempotent, fails
    // loudly on drift OR on an upstream fix. See the KDoc.
    patchQuicheStatelessResetOnEveryUsedId(sourceDir)
    // A PTO re-sends stream data ahead of a session ticket, the longest waiting first, in two probes. Applied after every
    // patch of the recovery's probes. Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePtoProbes(sourceDir)
    // A path with no RTT sample takes its PTO from the time the handshake took. Applied after patchQuichePtoProbes.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheFirstPtoFromHandshake(sourceDir)

    // A client whose handshake is unanswered sends two probes from its first PTO, and two datagrams a PTO at most. Applied
    // after patchQuichePtoProbes. Idempotent, fails loudly on drift. See the KDoc.
    patchQuicheClientHandshakeProbes(sourceDir)

    // RFC 9000 conformance the h3spec rows pin (§7.4 malformed or invalid transport parameters closed with
    // TRANSPORT_PARAMETER_ERROR and told to the peer, §12.4 a cut-short frame is FRAME_ENCODING_ERROR, §17.2/§17.3.1
    // reserved bits). Applied last: they edit lib.rs and transport_params.rs text the patches above leave alone. Each is
    // idempotent and fails loudly on drift. See the KDocs.
    patchQuicheMalformedTransportParamIsInvalid(sourceDir)
    patchQuicheTransportParamErrorIsClosed(sourceDir)
    patchQuicheFirstCloseIsInitial(sourceDir)
    patchQuicheTruncatedFrameIsFrameEncodingError(sourceDir)
    patchQuicheReservedBitsMustBeZero(sourceDir)
    patchQuicheAckBeforeAnySendIsAnError(sourceDir)

    // RFC 9001 section 6: this endpoint starts key updates and keeps to the AEAD's confidentiality and integrity limits.
    // Applied last: it edits the send and receive paths the patches above leave alone. Idempotent, fails loudly on
    // drift. See the KDoc.
    patchQuicheKeyUpdate(sourceDir)
    if (flavour is QuicheFlavour.Sim) patchQuicheKeyUpdateSimHooks(sourceDir)

    // Which path a server sends on, and when a path its peer left ends its validation. Applied after the path patches.
    // Idempotent, fails loudly on drift. See the KDoc.
    patchQuichePathChoice(sourceDir)
    // Export quiche_conn_path_state: a server keeps an address for each path quiche follows. See the KDoc.
    patchQuichePathStateFfi(sourceDir)

    // The Rust crates of every build come from ONE committed lock, `cargo/Cargo.lock`: quiche ships none, so cargo would resolve
    // the newest compatible crate versions of the day, and a new (or hijacked) crate release would reach our binaries unseen.
    // The lock covers the whole workspace, so it covers every target (macOS, iOS, Android, Linux, Windows) and every feature
    // set (production, qlog, the simulation and diagnostic flavours). Every cargo call below passes `--locked`, so a patch
    // that changes a dependency, or a lock that has drifted, fails the build. Updating it: see docs/docs/quic/cargo-lock.md.
    val cargoLock = projectDir.resolve("cargo/Cargo.lock")
    if (!cargoLock.isFile) {
        throw GradleException("${cargoLock.absolutePath} is missing: the quiche crates are locked, see docs/docs/quic/cargo-lock.md")
    }
    cargoLock.copyTo(sourceDir.resolve("Cargo.lock"), overwrite = true)

    // Name the patch set this tree now carries. The tree outlives the run (CI caches it with a
    // prefix fallback), so a reader that compiles it outside these tasks checks this stamp rather
    // than trusting whatever a restore left behind.
    sourceDir.resolve(quicheSourceDigestStamp).writeText(quichePatchDigest + flavour.markerTag())

    return sourceDir
}

/** Untracked file in the prepared quiche tree naming the [quichePatchDigest] it was patched for. */
val quicheSourceDigestStamp = ".socket-patch-digest"

/**
 * Make `quiche_send_info.at` carry a time on Apple targets. Upstream's `std_time_to_c` reads Rust's `Instant` as a
 * `timespec` only off Apple and Windows; on macOS and iOS it writes zero, so a caller sees every datagram as due
 * decades ago and nothing is paced.
 *
 * Here `at` is written as the host's `CLOCK_UPTIME_RAW` reading (nanoseconds; `mach_absolute_time` converted, the
 * clock `System.nanoTime` reads on macOS) plus how far `at` is from quiche's own now, so a caller compares it with
 * its own monotonic clock directly. No assumption is made about `Instant`'s layout. Windows keeps upstream's zero.
 *
 * quiche's now is read first and the host clock after it, so a thread descheduled between the two reads moves `at`
 * later by that pause, never earlier: `at` stays between the caller's clock readings around the write, which is how
 * the core judges the first datagram to be on its clock. Read the other way round, the pause moved `at` before the
 * write began, and the core judged that connection to be on another clock. The Windows conversion reads in this order too.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream that
 * converts the Apple instant itself throws, telling you to delete this patch.
 */
fun patchQuichePacingTimeOnApple(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    val marker = "socket-apple-pacing-time"
    if (text.contains(marker)) return
    val anchor =
        """
        |#[cfg(any(target_os = "macos", target_os = "ios", target_os = "windows"))]
        |fn std_time_to_c(_time: &Instant, out: &mut timespec) {
        |    // TODO: implement Instant conversion for systems that don't use timespec.
        |    out.tv_sec = 0;
        |    out.tv_nsec = 0;
        |}
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: upstream's Apple/Windows `std_time_to_c` stub not found exactly once in quiche/src/ffi.rs — " +
                "a quiche bump changed it. If upstream now converts the Apple instant, DELETE " +
                "patchQuichePacingTimeOnApple and its call site; otherwise re-fit it.",
        )
    }
    val replacement =
        """
        |// $marker: the instant as CLOCK_UPTIME_RAW nanoseconds, the clock a host's monotonic reads on Apple.
        |#[cfg(any(target_os = "macos", target_os = "ios"))]
        |fn std_time_to_c(time: &Instant, out: &mut timespec) {
        |    // quiche's now before the host's: a pause between them makes `at` later, never earlier than the write.
        |    let now = crate::now();
        |    let mut base: timespec = unsafe { std::mem::zeroed() };
        |    unsafe { libc::clock_gettime(libc::CLOCK_UPTIME_RAW, &mut base) };
        |    let base_nanos = base.tv_sec as i128 * 1_000_000_000 + base.tv_nsec as i128;
        |    let ahead = match time.checked_duration_since(now) {
        |        Some(d) => d.as_nanos() as i128,
        |        None => -(now.saturating_duration_since(*time).as_nanos() as i128),
        |    };
        |    let at = base_nanos + ahead;
        |    out.tv_sec = at.div_euclid(1_000_000_000) as libc::time_t;
        |    out.tv_nsec = at.rem_euclid(1_000_000_000) as libc::c_long;
        |}
        |
        |#[cfg(target_os = "windows")]
        |fn std_time_to_c(_time: &Instant, out: &mut timespec) {
        |    // TODO: implement Instant conversion for systems that don't use timespec.
        |    out.tv_sec = 0;
        |    out.tv_nsec = 0;
        |}
        """.trimMargin()
    ffiRs.writeText(text.replace(anchor, replacement))
    logger.lifecycle("Patched quiche source: send_info.at on Apple")
}

/**
 * Make `quiche_send_info.at` carry a time on Windows too. After [patchQuichePacingTimeOnApple] only Windows kept
 * upstream's zero, so every datagram read as due at zero on a clock then reading 1,069 s (CorePacingClockTests on
 * every Windows lane) and nothing was paced there.
 *
 * Here `at` is written as `QueryPerformanceCounter` scaled to nanoseconds, the reading `System.nanoTime` takes on
 * Windows, plus how far `at` is from quiche's own now, read in the order the Apple conversion reads them.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream that converts
 * the Windows instant itself throws, telling you to delete this patch.
 */
fun patchQuichePacingTimeOnWindows(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    val marker = "socket-windows-pacing-time"
    if (text.contains(marker)) return
    val anchor =
        """
        |#[cfg(target_os = "windows")]
        |fn std_time_to_c(_time: &Instant, out: &mut timespec) {
        |    // TODO: implement Instant conversion for systems that don't use timespec.
        |    out.tv_sec = 0;
        |    out.tv_nsec = 0;
        |}
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the Windows `std_time_to_c` stub left by patchQuichePacingTimeOnApple was not found exactly once " +
                "in quiche/src/ffi.rs. If upstream now converts the Windows instant, DELETE patchQuichePacingTimeOnWindows " +
                "and its call site; otherwise re-fit it.",
        )
    }
    val replacement =
        """
        |// $marker: the instant as QueryPerformanceCounter nanoseconds, the clock System.nanoTime reads on Windows.
        |#[cfg(target_os = "windows")]
        |fn std_time_to_c(time: &Instant, out: &mut timespec) {
        |    #[link(name = "kernel32")]
        |    extern "system" {
        |        fn QueryPerformanceCounter(count: *mut i64) -> i32;
        |        fn QueryPerformanceFrequency(frequency: *mut i64) -> i32;
        |    }
        |    let mut count: i64 = 0;
        |    let mut frequency: i64 = 0;
        |    unsafe { QueryPerformanceFrequency(&mut frequency) };
        |    // quiche's now before the host's: a pause between them makes `at` later, never earlier than the write.
        |    let now = crate::now();
        |    unsafe { QueryPerformanceCounter(&mut count) };
        |    let base_nanos = if frequency > 0 { count as i128 * 1_000_000_000 / frequency as i128 } else { 0 };
        |    let ahead = match time.checked_duration_since(now) {
        |        Some(d) => d.as_nanos() as i128,
        |        None => -(now.saturating_duration_since(*time).as_nanos() as i128),
        |    };
        |    let at = base_nanos + ahead;
        |    out.tv_sec = at.div_euclid(1_000_000_000) as libc::time_t;
        |    out.tv_nsec = at.rem_euclid(1_000_000_000) as libc::c_long;
        |}
        """.trimMargin()
    ffiRs.writeText(text.replace(anchor, replacement))
    logger.lifecycle("Patched quiche source: send_info.at on Windows")
}

/**
 * Gives the simulation library a seedable `rand_bytes`, the one function every draw quiche makes itself goes
 * through: packet-number skips, PATH_CHALLENGE data, a connection id and a first byte. A skipped packet number
 * changes the peer's ACK ranges and so the size of every ACK after it, so a simulation whose draws differ is not a
 * function of its seed.
 *
 * With `--cfg socket_sim`, `rand_bytes` reads a thread-local splitmix64 state when the calling thread has pinned
 * one and BoringSSL's `RAND_bytes` otherwise, and `ffi.rs` exports the pin, its release and the marker
 * `socket_quiche_sim_build`. Without the cfg every added item is compiled out and `rand_bytes` is upstream's.
 * TLS randomness is BoringSSL's own in both.
 *
 * Applied to a [QuicheFlavour.Sim] tree only, where it also renames the Linux soname to the simulation
 * library's file name. Marker-guarded; the anchor is upstream's whole `rand_bytes`, so a quiche bump that
 * changes it throws.
 */
fun patchQuicheForSimEntropy(sourceDir: File) {
    val marker = "socket-sim-entropy"
    val randRs = sourceDir.resolve("quiche/src/rand.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    val buildRs = sourceDir.resolve("quiche/src/build.rs")
    if (!randRs.exists() || !ffiRs.exists() || !buildRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    val anchor =
        """
        |pub fn rand_bytes(buf: &mut [u8]) {
        |    unsafe {
        |        RAND_bytes(buf.as_mut_ptr(), buf.len());
        |    }
        |}
        """.trimMargin()
    val randText = randRs.readText()
    if (randText.split(anchor).size != 2) {
        throw GradleException(
            "$marker: upstream `rand_bytes` not found exactly once in quiche/src/rand.rs — a quiche bump " +
                "changed how quiche draws randomness. Re-fit patchQuicheForSimEntropy.",
        )
    }
    val replacement =
        """
        |// $marker: a seeded splitmix64 stream when the calling thread has pinned one, else BoringSSL.
        |#[cfg(socket_sim)]
        |thread_local! {
        |    static SOCKET_RANDOM_STATE: std::cell::Cell<Option<u64>> = std::cell::Cell::new(None);
        |}
        |
        |#[cfg(socket_sim)]
        |pub(crate) fn set_thread_random_state(state: u64) {
        |    SOCKET_RANDOM_STATE.with(|c| c.set(Some(state)));
        |}
        |
        |#[cfg(socket_sim)]
        |pub(crate) fn clear_thread_random_state() {
        |    SOCKET_RANDOM_STATE.with(|c| c.set(None));
        |}
        |
        |#[cfg(socket_sim)]
        |fn socket_splitmix64(state: &mut u64) -> u64 {
        |    *state = state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        |    let mut z = *state;
        |    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        |    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        |    z ^ (z >> 31)
        |}
        |
        |#[cfg(socket_sim)]
        |pub fn rand_bytes(buf: &mut [u8]) {
        |    let seeded = SOCKET_RANDOM_STATE.with(|c| match c.get() {
        |        Some(mut state) => {
        |            for chunk in buf.chunks_mut(8) {
        |                let word = socket_splitmix64(&mut state).to_le_bytes();
        |                chunk.copy_from_slice(&word[..chunk.len()]);
        |            }
        |            c.set(Some(state));
        |            true
        |        },
        |        None => false,
        |    });
        |    if !seeded {
        |        unsafe {
        |            RAND_bytes(buf.as_mut_ptr(), buf.len());
        |        }
        |    }
        |}
        |
        |#[cfg(not(socket_sim))]
        |$anchor
        """.trimMargin()
    randRs.writeText(randText.replace(anchor, replacement))
    val export =
        """
        |
        |// $marker: pin and release this thread's seeded random stream (see rand.rs), and the symbol that
        |// marks a simulation library.
        |#[cfg(socket_sim)]
        |#[no_mangle]
        |pub extern "C" fn quiche_set_thread_random_state(state: u64) {
        |    crate::rand::set_thread_random_state(state);
        |}
        |
        |#[cfg(socket_sim)]
        |#[no_mangle]
        |pub extern "C" fn quiche_clear_thread_random_state() {
        |    crate::rand::clear_thread_random_state();
        |}
        |
        |#[cfg(socket_sim)]
        |#[no_mangle]
        |pub extern "C" fn socket_quiche_sim_build() -> u32 {
        |    1
        |}
        """.trimMargin()
    ffiRs.appendText("\n" + export + "\n")
    val productionSoname = "-Wl,-soname,libquiche.so"
    val buildText = buildRs.readText()
    if (buildText.split(productionSoname).size != 2) {
        throw GradleException(
            "$marker: `$productionSoname` not found exactly once in quiche/src/build.rs; " +
                "patchQuicheBuildRsForUnversionedSoname no longer sets it. Re-fit patchQuicheForSimEntropy.",
        )
    }
    buildRs.writeText(buildText.replace(productionSoname, "-Wl,-soname,libquiche_sim.so"))
    logger.lifecycle("Patched quiche source: simulation entropy pin behind cfg(socket_sim)")
}

/**
 * Makes quiche write each qlog record to the file as it is logged. `quiche_conn_set_qlog_path` wraps the file in a `BufWriter`
 * (8 KiB), which empties only when full or when the connection is freed; a connection still open when its process ends (the
 * interop runner stops the server with live connections) left a qlog cut off mid-record, and the gate could not tell what we
 * did ("our qlog is truncated"). A `LineWriter` writes through every complete line, and a JSON-SEQ record ends in a newline, so
 * the file always holds whole records. Only builds with the qlog feature have the function; the one that ships has none.
 * Idempotent, fails loudly on drift.
 */
fun patchQuicheQlogWholeRecords(sourceDir: File) {
    val marker = "socket-qlog-whole-records"
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |        .create_new(true)
        |        .open(filename);
        |
        |    let writer = match file {
        |        Ok(f) => std::io::BufWriter::new(f),
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the `BufWriter` of `quiche_conn_set_qlog_path` not found exactly once in quiche/src/ffi.rs. " +
                "Re-fit patchQuicheQlogWholeRecords (a bump that flushes each record makes this patch unnecessary).",
        )
    }
    val replacement =
        """
        |        .create_new(true)
        |        .open(filename);
        |
        |    // $marker: a LineWriter, so every whole record is on disk when it is logged.
        |    let writer = match file {
        |        Ok(f) => std::io::LineWriter::new(f),
        """.trimMargin()
    ffiRs.writeText(text.replace(anchor, replacement))
    logger.lifecycle("Patched quiche source: qlog records are written whole")
}

/**
 * Keeps `quiche_conn_set_qlog_path` exported when quiche is built without its `qlog` feature, as a stub that answers false.
 *
 * **Why.** The shipped library is built without qlog (a diagnostic: the qlog crate, serde_json and the event plumbing cost
 * size and speed in every shipped binary), but the JNI shim, the FFM downcall and the Kotlin/Native cinterop all bind
 * `quiche_conn_set_qlog_path` by name. Upstream gates the function behind the feature, so without a stub every binding
 * would fail to link or to resolve. With it, a connection that asks for qlog gets `false` (the answer for a path quiche
 * could not open) and runs on; the core then says the build has no qlog (`QuicheApi.qlogBuiltOut`, `TraceEvent.QlogUnavailable`).
 *
 * **The probe.** A real quiche answers false for the empty path (`create_new("")` cannot succeed, and it fails before
 * quiche touches the connection); the stub answers TRUE for it, and false for every other path. So an empty path asks the
 * library which kind it is, through the one function every backend already binds. The stub also exports
 * `socket_quiche_no_qlog_build`, which [requireFlavour] looks for.
 *
 * Applied to every flavour; the stub is `cfg(not(feature = "qlog"))`, so a qlog build compiles it out and is upstream's.
 * Idempotent, fails loudly on drift OR when upstream stops gating the function.
 */
fun patchQuicheQlogStub(sourceDir: File) {
    val marker = "socket-qlog-stub"
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |#[no_mangle]
        |#[cfg(feature = "qlog")]
        |pub extern "C" fn quiche_conn_set_qlog_path(
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: upstream `quiche_conn_set_qlog_path` behind `#[cfg(feature = \"qlog\")]` not found exactly once in " +
                "quiche/src/ffi.rs. Re-fit patchQuicheQlogStub (a bump that ungates it makes this patch unnecessary).",
        )
    }
    val stub =
        """
        |// $marker: without the qlog feature the function stays exported, failing, so the bindings need no change. The empty
        |// path is the probe a qlog-less build answers true to (a qlog build answers false: create_new("") cannot succeed).
        |#[no_mangle]
        |#[cfg(not(feature = "qlog"))]
        |pub extern "C" fn quiche_conn_set_qlog_path(
        |    _conn: &mut Connection, path: *const c_char, _log_title: *const c_char,
        |    _log_desc: *const c_char,
        |) -> bool {
        |    !path.is_null() && unsafe { *path } == 0
        |}
        |
        |#[no_mangle]
        |#[cfg(not(feature = "qlog"))]
        |pub static socket_quiche_no_qlog_build: u32 = 1;
        |
        """.trimMargin()
    ffiRs.writeText(text.replace(anchor, stub + "\n" + anchor))
    logger.lifecycle("Patched quiche source: quiche_conn_set_qlog_path stub when built without qlog")
}

/**
 * An IP address as the server name sends no SNI and is verified against the certificate's IP SANs.
 *
 * Upstream `set_host_name` sets the SNI extension and `X509_VERIFY_PARAM_set1_host` with whatever name it is given.
 * RFC 6066 section 3 allows a DNS host name only, so a literal address on the wire is a protocol violation (JSSE
 * refuses it, a strict server may reject the ClientHello), and `set1_host` matches only DNS SANs, so a certificate
 * issued for the address could never verify. When the name parses as IPv4, IPv6 or bracketed IPv6, the patched
 * function skips the SNI and calls `X509_VERIFY_PARAM_set1_ip` with the 4 or 16 address bytes; any other name takes
 * the upstream path untouched. The check is inside the handshake, so nothing, early data included, is sent to a peer
 * whose certificate fails it. No exported symbol changes, so the JNI, FFM and cinterop bindings stay as they are.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline): the marker returns early, and the anchors
 * (the whole upstream `set_host_name`, and the `X509_VERIFY_PARAM_set1_host` declaration) must each occur once.
 */
fun patchQuicheHostNameForIpLiteral(sourceDir: File) {
    val marker = "socket-ip-literal-host-name"
    val modRs = sourceDir.resolve("quiche/src/tls/mod.rs")
    if (!modRs.exists()) return
    val text = modRs.readText()
    if (text.contains(marker)) return
    val bodyAnchor =
        """
        |    pub fn set_host_name(&mut self, name: &str) -> Result<()> {
        |        let cstr = ffi::CString::new(name).map_err(|_| Error::TlsFail)?;
        |        let rc =
        """.trimMargin()
    val declAnchor =
        """
        |    // X509_VERIFY_PARAM
        |    fn X509_VERIFY_PARAM_set1_host(
        """.trimMargin()
    if (text.split(bodyAnchor).size != 2 || text.split(declAnchor).size != 2) {
        throw GradleException(
            "$marker: upstream `set_host_name` and the `X509_VERIFY_PARAM_set1_host` declaration were not each found exactly " +
                "once in quiche/src/tls/mod.rs. Re-fit patchQuicheHostNameForIpLiteral (a bump that handles IP names " +
                "upstream makes it unnecessary).",
        )
    }
    val body =
        """
        |    pub fn set_host_name(&mut self, name: &str) -> Result<()> {
        |        // $marker: an IP address is no SNI (RFC 6066 section 3) and is matched against IP SANs.
        |        let literal = name.strip_prefix('[').and_then(|n| n.strip_suffix(']')).unwrap_or(name);
        |        if let Ok(address) = literal.parse::<std::net::IpAddr>() {
        |            let param = unsafe { SSL_get0_param(self.as_mut_ptr()) };
        |            let rc = match address {
        |                std::net::IpAddr::V4(v4) => {
        |                    let octets = v4.octets();
        |                    unsafe { X509_VERIFY_PARAM_set1_ip(param, octets.as_ptr(), octets.len()) }
        |                },
        |                std::net::IpAddr::V6(v6) => {
        |                    let octets = v6.octets();
        |                    unsafe { X509_VERIFY_PARAM_set1_ip(param, octets.as_ptr(), octets.len()) }
        |                },
        |            };
        |            return map_result(rc);
        |        }
        |        let cstr = ffi::CString::new(name).map_err(|_| Error::TlsFail)?;
        |        let rc =
        """.trimMargin()
    val decl =
        """
        |    // X509_VERIFY_PARAM
        |    fn X509_VERIFY_PARAM_set1_ip(
        |        param: *mut X509_VERIFY_PARAM, ip: *const u8, iplen: usize,
        |    ) -> c_int;
        |    fn X509_VERIFY_PARAM_set1_host(
        """.trimMargin()
    modRs.writeText(text.replace(bodyAnchor, body).replace(declAnchor, decl))
    logger.lifecycle("Patched quiche source: an IP-literal server name sends no SNI and is verified against IP SANs")
}

/**
 * Gives the diagnostic library the soname `libquiche_diag.so`, as [patchQuicheForSimEntropy] gives the simulation library
 * its own: two libraries of one soname cannot be loaded by one process, and the diagnostic one is loaded beside nothing
 * published but must never be mistaken for it. Idempotent, fails loudly on drift.
 */
fun patchQuicheDiagSoname(sourceDir: File) {
    val buildRs = sourceDir.resolve("quiche/src/build.rs")
    if (!buildRs.exists()) return
    val productionSoname = "-Wl,-soname,libquiche.so"
    val buildText = buildRs.readText()
    if (buildText.contains("-Wl,-soname,libquiche_diag.so")) return
    if (buildText.split(productionSoname).size != 2) {
        throw GradleException(
            "socket-diag-soname: `$productionSoname` not found exactly once in quiche/src/build.rs; " +
                "patchQuicheBuildRsForUnversionedSoname no longer sets it. Re-fit patchQuicheDiagSoname.",
        )
    }
    buildRs.writeText(buildText.replace(productionSoname, "-Wl,-soname,libquiche_diag.so"))
    logger.lifecycle("Patched quiche source: diagnostic library soname")
}

/**
 * Patch quiche's `RecvBuf::write` so a STREAM frame whose bytes have all been read already, but which
 * carries the FIN, still delivers that FIN.
 *
 * **Why.** `write` records the final size from the frame first, then discards any non-empty frame
 * ending at or below the read offset as a duplicate. When that frame is the first to carry the FIN,
 * nothing is stored: `ready()` needs a buffer at the read offset, so the stream is never reported
 * readable and `stream_recv` is never asked for the end it knows about. Every later FIN-only copy is
 * then dropped by the "final size already known, empty buffer" early return. The stream has ended
 * and its reader waits on it until the idle timeout.
 *
 * It takes two losses: the receiver's ACK of the data and the sender's FIN-only packet. The sender
 * then declares both lost and retransmits them as one frame (offset 0, all the data, FIN set), every
 * byte of which the reader already has. Reproduced deterministically by
 * `QuichePatchStreamTests.aFinRetransmittedWithBytesTheReaderAlreadyConsumedEndsTheStream`, and seen as
 * a request that never ended on an 800 ms / 30 % loss sim path.
 *
 * The edit: such a frame is reduced to its empty FIN-carrying tail at the read offset — exactly the
 * buffer a FIN-only frame would have produced, which the same branch already admits and stores.
 *
 * **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline): the marker
 * returns early, and a moved or upstream-fixed anchor throws rather than silently no-opping.
 */
fun patchQuicheDuplicateDataFinIsKept(sourceDir: File) {
    val recvBuf = sourceDir.resolve("quiche/src/stream/recv_buf.rs")
    if (!recvBuf.exists()) return

    val text = recvBuf.readText()
    if (text.contains("socket-duplicate-data-fin-is-kept")) return // already patched

    val anchor =
        """
        |        if self.off >= buf.max_off() {
        |            // An exception is applied to empty range buffers, because an empty
        |            // buffer's max offset matches the max offset of the recv buffer.
        |            //
        |            // By this point all spurious empty buffers should have already been
        |            // discarded, so allowing empty buffers here should be safe.
        |            if !buf.is_empty() {
        |                return Ok(());
        |            }
        |        }
        """.trimMargin()

    if (!text.contains(anchor)) {
        throw GradleException(
            "socket-duplicate-data-fin-is-kept: RecvBuf::write's fully-duplicate branch was not found. A " +
                "quiche bump moved or reshaped it — possibly fixing this upstream, which is the outcome we " +
                "want. If a fully-duplicate frame carrying the FIN now leaves the stream readable at its end: " +
                "DELETE this patch and its call site, and KEEP the regression guard " +
                "QuichePatchStreamTests.aFinRetransmittedWithBytesTheReaderAlreadyConsumedEndsTheStream. " +
                "Otherwise re-fit the anchor and re-verify with that guard before shipping.",
        )
    }

    val replacement =
        """
        |        // socket-duplicate-data-fin-is-kept: a fully-duplicate frame that carries the FIN is
        |        // reduced to its empty FIN tail at the read offset — the buffer a FIN-only frame makes,
        |        // which this branch admits. Discarding it whole records the final size where nothing
        |        // reports it: the stream is never readable again and later FIN-only copies are dropped
        |        // because the final size is already known.
        |        let buf = if self.off >= buf.max_off() && !buf.is_empty() {
        |            if !buf.fin() {
        |                return Ok(());
        |            }
        |
        |            let mut buf = buf;
        |            let len = buf.len();
        |            buf.split_off(len)
        |        } else {
        |            buf
        |        };
        """.trimMargin()

    recvBuf.writeText(text.replaceFirst(anchor, replacement))
}

/**
 * Collect a stream the application stopped reading (`stream_shutdown(Read)`) when the peer's final size arrives
 * afterwards, so the stream's credit goes back to the peer.
 *
 * After the shutdown the receive buffer only counts bytes ("draining"): nothing is ever readable again, so the
 * application's next `stream_recv` answers `Done` before it reaches the collection point, and the peer's FIN or
 * RESET_STREAM (its answer to the STOP_SENDING) is applied without one. The receive side is then complete, the
 * stream is not collected, MAX_STREAMS is never sent for it, and a long connection runs out of streams.
 *
 * The edit: the STREAM and RESET_STREAM receive arms collect the stream when the buffer was draining and the stream
 * is now complete and unreadable, as the ACK arms already do for the send side. A bidirectional stream whose send
 * side is still open stays until its acknowledgement collects it. Pinned by
 * `CoreStreamCreditVirtualTests`.
 *
 * **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheDrainedStreamIsCollected(sourceDir: File) {
    val lib = sourceDir.resolve("quiche/src/lib.rs")
    if (!lib.exists()) return

    val text = lib.readText()
    if (text.contains("socket-drained-stream-is-collected")) return // already patched

    val resetCall =
        """
        |                } = stream.recv.reset(error_code, final_size)?;
        """.trimMargin()
    val resetEnd =
        """
        |                self.reset_stream_remote_count =
        |                    self.reset_stream_remote_count.saturating_add(1);
        |            },
        """.trimMargin()
    val writeCall =
        """
        |                let was_draining = stream.recv.is_draining();
        |
        |                stream.recv.write(data)?;
        """.trimMargin()
    val writeEnd =
        """
        |                    self.flow_control.add_consumed(max_off_delta);
        |                }
        """.trimMargin()

    for (anchor in listOf(resetCall, resetEnd, writeCall, writeEnd)) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "socket-drained-stream-is-collected: the STREAM or RESET_STREAM receive arm of " +
                    "Connection::process_frame was not found exactly once. A quiche bump moved or reshaped it " +
                    "- possibly fixing this upstream, which is the outcome we want. If a stream the " +
                    "application shut down for reading now leaves quiche when the peer's FIN or RESET_STREAM " +
                    "arrives: DELETE this patch and its call site, and KEEP the regression guard " +
                    "CoreStreamCreditVirtualTests. Otherwise re-fit the anchors and re-verify with that guard.",
            )
        }
    }

    val patched =
        text
            .replaceFirst(
                resetCall,
                """
                |                } = stream.recv.reset(error_code, final_size)?;
                |
                |                // socket-drained-stream-is-collected: a reset that completes a stream the application
                |                // stopped reading leaves nothing to read, so nothing else would collect it.
                |                let drained_complete = stream.recv.is_draining() &&
                |                    stream.is_complete() &&
                |                    !stream.is_readable();
                |                let drained_local = stream.local;
                """.trimMargin(),
            ).replaceFirst(
                resetEnd,
                """
                |                self.reset_stream_remote_count =
                |                    self.reset_stream_remote_count.saturating_add(1);
                |
                |                if drained_complete {
                |                    self.streams.collect(stream_id, drained_local);
                |                }
                |            },
                """.trimMargin(),
            ).replaceFirst(
                writeCall,
                """
                |                let was_draining = stream.recv.is_draining();
                |
                |                stream.recv.write(data)?;
                |
                |                // socket-drained-stream-is-collected: a FIN that completes a stream the application
                |                // stopped reading leaves nothing to read, so nothing else would collect it.
                |                let drained_complete = was_draining &&
                |                    stream.is_complete() &&
                |                    !stream.is_readable();
                |                let drained_local = stream.local;
                """.trimMargin(),
            ).replaceFirst(
                writeEnd,
                """
                |                    self.flow_control.add_consumed(max_off_delta);
                |                }
                |
                |                if drained_complete {
                |                    self.streams.collect(stream_id, drained_local);
                |                }
                """.trimMargin(),
            )
    lib.writeText(patched)
}

/**
 * Append `quiche_conn_early_data_reason` to quiche's `ffi.rs`: BoringSSL's `ssl_early_data_reason_t`
 * for the connection, which quiche's Rust API returns from `Connection::early_data_reason` and its C
 * API never exports. Without it a client cannot tell a resumption whose 0-RTT the server accepted from
 * one whose 0-RTT it declined — `quiche_conn_is_resumed` is true for both.
 *
 * The declaration lives in the committed vendored `libs/quiche/include/quiche.h`, which is the header
 * the cinterop and the JNI shim compile against.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports the symbol itself throws, telling you to delete this patch.
 */
fun patchQuicheEarlyDataReasonFfi(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    val marker = "socket-early-data-reason"
    if (text.contains(marker)) return
    if (text.contains("fn quiche_conn_early_data_reason")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_early_data_reason — upstream added it. " +
                "DELETE patchQuicheEarlyDataReasonFfi and its call site, and check the upstream signature " +
                "against the declaration in libs/quiche/include/quiche.h.",
        )
    }
    val anchor = "pub extern \"C\" fn quiche_conn_is_in_early_data(conn: &Connection) -> bool {"
    if (!text.contains(anchor)) {
        throw GradleException(
            "$marker: `$anchor` not found in quiche/src/ffi.rs — a quiche bump moved the early-data FFI. " +
                "Re-fit patchQuicheEarlyDataReasonFfi next to it.",
        )
    }
    val export =
        """
        |
        |// $marker: why 0-RTT was or was not accepted (BoringSSL ssl_early_data_reason_t).
        |#[no_mangle]
        |pub extern "C" fn quiche_conn_early_data_reason(conn: &Connection) -> u32 {
        |    conn.early_data_reason()
        |}
        """.trimMargin()
    ffiRs.appendText("\n" + export + "\n")
    logger.lifecycle("Patched quiche source: quiche_conn_early_data_reason FFI export")
}

/**
 * Export `quiche_conn_peer_cert_chain_at`: the peer's certificate chain, one DER certificate per index,
 * leaf first, as the peer sent it. quiche's Rust API has `Connection::peer_cert_chain`; its C API exports
 * only the leaf. Index-addressed, so a binding reads until the length comes back 0 and cannot disagree
 * with itself about the chain's length. The bytes are conn-owned, like the leaf's.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports the chain itself throws, telling you to delete this patch.
 */
fun patchQuichePeerCertChainFfi(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    val marker = "socket-peer-cert-chain"
    if (text.contains(marker)) return
    if (text.contains("fn quiche_conn_peer_cert_chain")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports a peer certificate chain — upstream added it. DELETE " +
                "patchQuichePeerCertChainFfi and its call site, and check the upstream signature against " +
                "libs/quiche/include/quiche.h.",
        )
    }
    val anchor = "pub extern \"C\" fn quiche_conn_peer_cert("
    if (!text.contains(anchor)) {
        throw GradleException(
            "$marker: `$anchor` not found in quiche/src/ffi.rs — a quiche bump moved the peer-certificate FFI. " +
                "Re-fit patchQuichePeerCertChainFfi next to it.",
        )
    }
    val export =
        """
        |
        |// $marker: the peer's certificate at `index` of its chain (0 = leaf), or out_len = 0 past the end.
        |#[no_mangle]
        |pub extern "C" fn quiche_conn_peer_cert_chain_at(
        |    conn: &Connection, index: size_t, out: &mut *const u8, out_len: &mut size_t,
        |) {
        |    match conn.peer_cert_chain().and_then(|chain| chain.get(index).copied()) {
        |        Some(cert) => {
        |            *out = cert.as_ptr();
        |            *out_len = cert.len();
        |        },
        |
        |        None => *out_len = 0,
        |    }
        |}
        """.trimMargin()
    ffiRs.appendText("\n" + export + "\n")
    logger.lifecycle("Patched quiche source: quiche_conn_peer_cert_chain_at FFI export")
}

/**
 * Export `quiche_conn_is_handshake_confirmed`: whether the handshake is confirmed (RFC 9001 §4.1.2). A
 * server confirms when it completes; a client only when HANDSHAKE_DONE arrives, one round trip after it
 * completes. `quiche_conn_is_established` answers completion, and RFC 9000 §9 forbids initiating a
 * migration until confirmation, so the driver needs this fact and quiche's C API has no way to read it.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports the fact itself throws, telling you to delete this patch.
 */
fun patchQuicheHandshakeConfirmedFfi(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    val marker = "socket-handshake-confirmed"
    if (text.contains(marker)) return
    if (text.contains("handshake_confirmed")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already reads handshake_confirmed — upstream exported it. DELETE " +
                "patchQuicheHandshakeConfirmedFfi and its call site, and check the upstream signature against " +
                "libs/quiche/include/quiche.h.",
        )
    }
    val anchor = "pub extern \"C\" fn quiche_conn_is_established(conn: &Connection) -> bool {"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `$anchor` not found exactly once in quiche/src/ffi.rs — a quiche bump moved the " +
                "handshake-state FFI. Re-fit patchQuicheHandshakeConfirmedFfi next to it.",
        )
    }
    val export =
        """
        |
        |// $marker: whether the handshake is confirmed (RFC 9001 §4.1.2), not merely complete.
        |#[no_mangle]
        |pub extern "C" fn quiche_conn_is_handshake_confirmed(conn: &Connection) -> bool {
        |    conn.handshake_confirmed
        |}
        """.trimMargin()
    ffiRs.appendText("\n" + export + "\n")
    logger.lifecycle("Patched quiche source: quiche_conn_is_handshake_confirmed FFI export")
}

/**
 * Export `quiche_conn_peer_close_frame_type`: the frame type a peer's transport CONNECTION_CLOSE (0x1c) blamed
 * (RFC 9000 §19.19). quiche parses it and drops it, so a server that refuses a transport parameter in the handshake
 * (frame 0x06, CRYPTO) reads, through the C API, the same as any other protocol violation. Answers false for an
 * application close (0x1d), which names no frame, and while the peer has not closed.
 *
 * Three edits: a field on `Connection`, set where the frame is read, and the export. Marker-guarded and loud in both
 * directions: a re-run returns, a moved anchor throws, and an upstream that exports the frame type throws, telling
 * you to delete this patch.
 */
fun patchQuichePeerCloseFrameTypeFfi(sourceDir: File) {
    val marker = "socket-peer-close-frame-type"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!libRs.exists() || !ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("fn quiche_conn_peer_close_frame_type")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_peer_close_frame_type — DELETE " +
                "patchQuichePeerCloseFrameTypeFfi and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `$anchor` not found exactly once in ${file.name} — a quiche bump moved it. Re-fit " +
                    "patchQuichePeerCloseFrameTypeFfi, or delete it if quiche now keeps the frame type.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val field = "    peer_error: Option<ConnectionError>,\n"
    replaceOnce(
        libRs,
        field,
        field + "\n    /// $marker: the frame type the peer's transport CONNECTION_CLOSE blamed.\n" +
            "    pub(crate) socket_peer_close_frame_type: Option<u64>,\n",
    )
    val init = "            peer_error: None,\n"
    replaceOnce(libRs, init, init + "\n            socket_peer_close_frame_type: None,\n")
    val read =
        "            frame::Frame::ConnectionClose {\n" +
            "                error_code, reason, ..\n" +
            "            } => {\n"
    replaceOnce(
        libRs,
        read,
        "            frame::Frame::ConnectionClose {\n" +
            "                error_code, frame_type, reason,\n" +
            "            } => {\n" +
            "                self.socket_peer_close_frame_type = Some(frame_type);\n",
    )
    val export =
        """
        |
        |// $marker: the frame type the peer's transport CONNECTION_CLOSE blamed; false for an application close or none.
        |#[no_mangle]
        |pub extern "C" fn quiche_conn_peer_close_frame_type(conn: &Connection, out: *mut u64) -> bool {
        |    match (&conn.peer_error, conn.socket_peer_close_frame_type) {
        |        (Some(err), Some(frame_type)) if !err.is_app => {
        |            unsafe { *out = frame_type };
        |            true
        |        },
        |
        |        _ => false,
        |    }
        |}
        """.trimMargin()
    ffiRs.appendText("\n" + export + "\n")
    logger.lifecycle("Patched quiche source: quiche_conn_peer_close_frame_type FFI export")
}

/**
 * Export `quiche_conn_stream_data_unacknowledged`: whether any stream on the connection still has data,
 * or a FIN, that this endpoint wrote and the peer has not acknowledged. A send side the peer stopped, or
 * this endpoint shut down, owes nothing.
 *
 * It is the fact a graceful close waits for. RFC 9000 §10.2 lets an endpoint that has sent
 * CONNECTION_CLOSE send nothing else, so bytes still unacknowledged when it closes are never
 * retransmitted; a server that closes a fixed time after its handler returns truncates its own reply on
 * any path slower or lossier than that time allows. quiche tracks the answer per stream (`SendBuf`'s
 * `acked` ranges) and its C API exposes nothing that reaches it: `stream_capacity`/`stream_writable`
 * are about flow control, `stream_finished` is the receive side, and connection `acked_bytes` never
 * converges on `sent_bytes` because ACK-only packets are never acknowledged themselves.
 *
 * Three edits: `SendBuf::socket_unacknowledged`, `StreamMap::socket_any_unacknowledged`, and the export.
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports an equivalent throws, telling you to delete this patch.
 */
fun patchQuicheStreamDataUnacknowledgedFfi(sourceDir: File) {
    val marker = "socket-stream-data-unacknowledged"
    val sendBufRs = sourceDir.resolve("quiche/src/stream/send_buf.rs")
    val streamRs = sourceDir.resolve("quiche/src/stream/mod.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!sendBufRs.exists() || !streamRs.exists() || !ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("fn quiche_conn_stream_data_unacknowledged")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_stream_data_unacknowledged — DELETE " +
                "patchQuicheStreamDataUnacknowledgedFfi and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun insertAfter(
        file: File,
        anchor: String,
        addition: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `$anchor` not found exactly once in ${file.name} — a quiche bump moved it. Re-fit " +
                    "patchQuicheStreamDataUnacknowledgedFfi, or delete it if quiche now exports the send-side ack state.",
            )
        }
        file.writeText(text.replace(anchor, anchor + addition))
    }

    insertAfter(
        sendBufRs,
        "impl<F: BufFactory> SendBuf<F> {\n",
        """
        |    // $marker: whether the peer still owes an acknowledgement for data, or the FIN, this endpoint
        |    // wrote. A send side the peer stopped, or this endpoint shut down, owes nothing.
        |    pub fn socket_unacknowledged(&self) -> bool {
        |        if self.error.is_some() || self.shutdown {
        |            return false;
        |        }
        |        match self.fin_off {
        |            Some(_) => !self.is_complete(),
        |            None => self.ack_off() < self.off,
        |        }
        |    }
        |
        |
        """.trimMargin(),
    )
    insertAfter(
        streamRs,
        "impl<F: BufFactory> StreamMap<F> {\n",
        """
        |    // $marker: whether any stream still has written data the peer has not acknowledged.
        |    pub fn socket_any_unacknowledged(&self) -> bool {
        |        self.streams.values().any(|s| s.send.socket_unacknowledged())
        |    }
        |
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: whether any stream still has data, or a FIN, this endpoint wrote and the peer has not
            |// acknowledged — what a graceful close waits for.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_stream_data_unacknowledged(conn: &Connection) -> bool {
            |    conn.streams.socket_any_unacknowledged()
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_stream_data_unacknowledged FFI export")
}

/**
 * Export `quiche_conn_stream_send_count(conn, stream_id, which)`: how many bytes a stream's send side holds at a mark,
 * `which` 0 = written (the highest offset the application wrote), 1 = sent (the highest offset put in a packet,
 * retransmissions not counted again), 2 = acknowledged (the contiguous prefix the peer acknowledged). `UINT64_MAX` for
 * a stream quiche no longer holds (collected: everything it carried is acknowledged) or an unknown `which`.
 *
 * Upstream's `SendBuf::reset()` (a RESET_STREAM of ours, a peer's STOP_SENDING, a `shutdown`) marks everything up to the
 * reset offset acknowledged, so after a reset no count says what the peer really had. The patch keeps the three counts
 * as they stood at the first reset (`socket_reset_counts`), and the export answers those once the send side is reset.
 * This is what lets a library report, per stream, what a reset left unacknowledged, and reset a stream only after what
 * it wrote was acknowledged.
 *
 * Three edits: the field and `SendBuf::socket_count`, `StreamMap::socket_send_count`, and the export. Marker-guarded and
 * loud in both directions: a re-run returns, a moved anchor throws, and an upstream that exports an equivalent throws.
 */
fun patchQuicheStreamSendCountsFfi(sourceDir: File) {
    val marker = "socket-stream-send-counts"
    val sendBufRs = sourceDir.resolve("quiche/src/stream/send_buf.rs")
    val streamRs = sourceDir.resolve("quiche/src/stream/mod.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!sendBufRs.exists() || !streamRs.exists() || !ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("fn quiche_conn_stream_send_count")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_stream_send_count — DELETE patchQuicheStreamSendCountsFfi " +
                "and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun replaceOnceIn(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim()}` not found exactly once in ${file.name} — a quiche bump moved it. Re-fit " +
                    "patchQuicheStreamSendCountsFfi, or delete it if quiche now keeps send counts across a reset.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val fieldAnchor = "    socket_fin_acked: bool,\n}\n"
    replaceOnceIn(
        sendBufRs,
        fieldAnchor,
        "    socket_fin_acked: bool,\n\n" +
            "    // $marker: (written, sent, acknowledged) as they stood at the first reset of the send side.\n" +
            "    socket_reset_counts: Option<(u64, u64, u64)>,\n}\n",
    )
    val implAnchor = "impl<F: BufFactory> SendBuf<F> {\n"
    replaceOnceIn(
        sendBufRs,
        implAnchor,
        implAnchor +
            """
            |    // $marker: written, sent or acknowledged bytes, as they stood at the first reset when the send side was reset.
            |    pub fn socket_count(&self, which: u32) -> u64 {
            |        let (written, sent, acked) = match self.socket_reset_counts {
            |            Some(kept) => kept,
            |            None => (self.off, self.emit_off, self.ack_off()),
            |        };
            |        match which {
            |            0 => written,
            |            1 => sent,
            |            2 => acked,
            |            _ => u64::MAX,
            |        }
            |    }
            |
            |
            """.trimMargin(),
    )
    replaceOnceIn(
        sendBufRs,
        "        let unsent_len = self.off_back().saturating_sub(unsent_off);\n",
        "        let unsent_len = self.off_back().saturating_sub(unsent_off);\n\n" +
            "        // $marker: what the peer had acknowledged before everything below is marked acknowledged.\n" +
            "        if self.socket_reset_counts.is_none() {\n" +
            "            self.socket_reset_counts = Some((self.off, self.emit_off, self.ack_off()));\n" +
            "        }\n",
    )
    val mapAnchor = "impl<F: BufFactory> StreamMap<F> {\n"
    replaceOnceIn(
        streamRs,
        mapAnchor,
        mapAnchor +
            """
            |    // $marker: a stream's send-side count (see SendBuf::socket_count); u64::MAX for a stream no longer held.
            |    pub fn socket_send_count(&self, id: u64, which: u32) -> u64 {
            |        match self.streams.get(&id) {
            |            Some(s) => s.send.socket_count(which),
            |            None => u64::MAX,
            |        }
            |    }
            |
            |
            """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: a stream's send-side count: which 0 = written, 1 = sent, 2 = acknowledged, kept across a reset;
            |// UINT64_MAX for a stream no longer held or another `which`.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_stream_send_count(conn: &Connection, stream_id: u64, which: u32) -> u64 {
            |    conn.streams.socket_send_count(stream_id, which)
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_stream_send_count FFI export")
}

/**
 * Count, and export as `quiche_conn_recv_gaps`, the ack-eliciting packets that arrived with at least two
 * packet numbers missing before them in their space: a packet after a gap, which is a loss or a reorder. The
 * first packet of a space has nothing before it to be missing from, so it never counts.
 *
 * RFC 9000 §13.2.1 makes exactly this the moment to ACK at once ("an endpoint SHOULD send an ACK frame
 * immediately ... when the packet is out of order"). quiche knows it (`recv_pkt_need_ack` is a range set
 * and a gap is a second range) but exposes nothing, and has no ACK timer, so the embedding's flush cadence
 * is the whole ACK policy and cannot tell a receiver that is losing packets from one that is not. The
 * only loss evidence the C API gives is about packets this endpoint sent (`lost`, `retrans`), which a pure
 * receiver has none of after its handshake.
 *
 * One field (`Connection::socket_recv_gaps`, a monotonic `u64` over all packet-number spaces), one
 * increment at the point where a received packet number is recorded, and the export. A late packet that
 * fills a hole is not counted again: only the packet that jumped ahead is. A gap of one missing number is
 * deliberately not counted: quiche's own optimistic-ACK defence skips one packet number every few tens of
 * packets (`PktNumManager`, 2 x the initial window plus a random part of the congestion window), so every
 * quiche peer produces gaps of exactly one on a clean path, and counting them kept the ACK hold in its
 * careful mode on 64 % of turns with no loss at all (measured in the sim). A swap of two neighbouring
 * packets is a gap of one too, so mild reordering does not count either: the same threshold the ACK
 * frequency extension defaults to for its Reordering Threshold. Marker-guarded and loud in both directions: a re-run returns, a moved
 * anchor throws, and an upstream that exports an equivalent throws, telling you to delete this patch.
 *
 * Mutation-testing it: delete the `socket_recv_gaps += 1` line (the export stays, so the natives still link)
 * and `QuicheRecvGapCounterTest` goes red; see the quiche-patch mutation recipe (rebuild with the marker
 * for the digest deleted).
 */
fun patchQuicheRecvGapCounter(sourceDir: File) {
    val marker = "socket-recv-gaps"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!libRs.exists() || !ffiRs.exists()) return
    if (libRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("fn quiche_conn_recv_gaps")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_recv_gaps — DELETE patchQuicheRecvGapCounter " +
                "and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche " +
                    "bump moved it. Re-fit patchQuicheRecvGapCounter, or delete it if quiche now exposes a " +
                    "receive-side gap count.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        libRs,
        "    handshake_confirmed: bool,\n",
        "    handshake_confirmed: bool,\n\n" +
            "    // $marker: ack-eliciting packets received after a gap of two or more packet numbers.\n" +
            "    socket_recv_gaps: u64,\n",
    )
    replaceOnce(
        libRs,
        "            handshake_confirmed: false,\n",
        "            handshake_confirmed: false,\n\n            socket_recv_gaps: 0,\n",
    )
    replaceOnce(
        libRs,
        "        self.pkt_num_spaces[epoch].recv_pkt_num.insert(pn);\n",
        "        // $marker: at least two packet numbers missing before this packet: a loss or a reorder, and\n" +
            "        // never quiche's own single skipped number, and never the first packet of a space.\n" +
            "        if ack_elicited &&\n" +
            "            self.pkt_num_spaces[epoch].largest_rx_pkt_num > 0 &&\n" +
            "            pn > self.pkt_num_spaces[epoch].largest_rx_pkt_num.saturating_add(2)\n" +
            "        {\n" +
            "            self.socket_recv_gaps += 1;\n" +
            "        }\n\n" +
            "        self.pkt_num_spaces[epoch].recv_pkt_num.insert(pn);\n",
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: ack-eliciting packets received after a gap of two or more packet numbers (a loss or a
            |// reorder) — RFC 9000 §13.2.1's immediate-ACK trigger, as a monotonic count.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_recv_gaps(conn: &Connection) -> u64 {
            |    conn.socket_recv_gaps
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_recv_gaps counter and FFI export")
}

/**
 * Keep a stream's FIN owed until the peer acknowledges it: queued for sending until a frame carries it,
 * queued again when that frame is lost, and the send side complete only once it is acknowledged.
 *
 * quiche tracks a send side's data and leaves its FIN implicit, which loses the FIN two ways when it goes
 * out on its own (written after the data was sent):
 *
 *  - **Never sent.** `send` drops a stream from its flushable queue once `Stream::is_flushable` is false,
 *    and that counts only data. A FIN written while the stream is queued for a retransmission of an
 *    earlier range does not queue it again; the retransmission goes out without the FIN (it ends
 *    mid-stream), the stream leaves the queue, and the FIN is never sent.
 *  - **Counted as delivered.** `SendBuf::is_complete` is `acked == 0..fin_off`, and acknowledging a
 *    zero-length FIN frame adds nothing to `acked`, so the send side reads complete as soon as its data
 *    is acknowledged. quiche then collects the stream, and its unsent or lost FIN with it, and
 *    `quiche_conn_stream_data_unacknowledged` ([patchQuicheStreamDataUnacknowledgedFfi]) tells a
 *    graceful close there is nothing left to wait for.
 *
 * Either way the peer reads the whole stream and never its end. Reproduced by
 * `QuichePatchStreamTests.aFinWrittenWhileAnEarlierRangeAwaitsRetransmissionIsStillSent` and
 * `QuichePatchStreamTests.aFinLostBehindAcknowledgedDataIsSentAgain`.
 *
 * The edits: `SendBuf` gains `socket_fin_sent` (set when `emit` puts the FIN on a frame, cleared when the
 * ACK handler's loss arm sees a frame carrying it lost) and `socket_fin_acked` (set when the ACK handler
 * sees a frame carrying it acknowledged); `reset` sets both, since a send side reset, stopped or shut down
 * owes no FIN. `Stream::is_flushable` is also true while the FIN is owed with no data before it, and
 * `is_complete` requires the acknowledgement. Marker-guarded and loud: a re-run returns, a moved anchor
 * throws.
 */
fun patchQuicheFinIsSentUntilAcknowledged(sourceDir: File) {
    val marker = "socket-fin-sent-until-acknowledged"
    val sendBufRs = sourceDir.resolve("quiche/src/stream/send_buf.rs")
    val streamRs = sourceDir.resolve("quiche/src/stream/mod.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!sendBufRs.exists() || !streamRs.exists() || !libRs.exists()) return
    if (sendBufRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche " +
                    "bump moved it. Re-fit patchQuicheFinIsSentUntilAcknowledged, or delete it if quiche now " +
                    "keeps a stream's FIN queued until it is sent and counts the send side complete only once " +
                    "the FIN is acknowledged.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        sendBufRs,
        "    /// The error code received via STOP_SENDING.\n    error: Option<u64>,\n}\n",
        "    /// The error code received via STOP_SENDING.\n    error: Option<u64>,\n\n" +
            "    // $marker: a frame carrying the FIN was sent and not since declared lost.\n" +
            "    socket_fin_sent: bool,\n\n" +
            "    // $marker: the peer acknowledged a frame carrying the FIN.\n" +
            "    socket_fin_acked: bool,\n}\n",
    )
    replaceOnce(
        sendBufRs,
        "impl<F: BufFactory> SendBuf<F> {\n",
        "impl<F: BufFactory> SendBuf<F> {\n" +
            "    // $marker: the peer acknowledged a frame that carried the FIN.\n" +
            "    pub fn socket_ack_fin(&mut self) {\n        self.socket_fin_acked = true;\n    }\n\n" +
            "    // $marker: a frame that carried the FIN was declared lost.\n" +
            "    pub fn socket_fin_lost(&mut self) {\n        self.socket_fin_sent = false;\n    }\n\n" +
            "    // $marker: the FIN is written, no data is waiting to go before it, and no frame carries it.\n" +
            "    pub fn socket_fin_owed(&self) -> bool {\n" +
            "        !self.socket_fin_sent && self.fin_off.is_some() && self.fin_off == Some(self.off_front())\n    }\n\n",
    )
    replaceOnce(
        sendBufRs,
        "        let fin = self.fin_off == Some(next_off);\n",
        "        let fin = self.fin_off == Some(next_off);\n        if fin {\n            self.socket_fin_sent = true;\n        }\n",
    )
    replaceOnce(
        sendBufRs,
        "        self.fin_off = Some(unsent_off);\n",
        "        self.fin_off = Some(unsent_off);\n        self.socket_fin_sent = true;\n        self.socket_fin_acked = true;\n",
    )
    replaceOnce(
        sendBufRs,
        "            if self.acked == (0..fin_off) {\n",
        "            if self.acked == (0..fin_off) && self.socket_fin_acked {\n",
    )
    replaceOnce(
        streamRs,
        "            off_front < self.send.max_off()\n    }\n",
        "            off_front < self.send.max_off() ||\n            // $marker\n            self.send.socket_fin_owed()\n    }\n",
    )
    replaceOnce(
        libRs,
        """
        |                    frame::Frame::StreamHeader {
        |                        stream_id,
        |                        offset,
        |                        length,
        |                        ..
        |                    } => {
        |                        // Emit qlog before checking if the stream still exists.
        """.trimMargin(),
        """
        |                    frame::Frame::StreamHeader {
        |                        stream_id,
        |                        offset,
        |                        length,
        |                        fin,
        |                    } => {
        |                        // Emit qlog before checking if the stream still exists.
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        "                        let dropped = stream.send.ack_and_drop(offset, length);\n",
        "                        let dropped = stream.send.ack_and_drop(offset, length);\n" +
            "                        // $marker\n" +
            "                        if fin {\n                            stream.send.socket_ack_fin();\n                        }\n",
    )
    replaceOnce(
        libRs,
        "                        let retransmitted =\n                            stream.send.retransmit(offset, length);\n",
        "                        let retransmitted =\n                            stream.send.retransmit(offset, length);\n" +
            "                        // $marker\n" +
            "                        if fin {\n                            stream.send.socket_fin_lost();\n                        }\n",
    )
    logger.lifecycle("Patched quiche source: a stream's FIN stays queued until sent and owed until acknowledged")
}

/**
 * Arm the PTO for the Application Data space only once the handshake is **confirmed**, as RFC 9002
 * §6.2.1 requires ("An endpoint MUST NOT set its PTO timer for the Application Data packet number space
 * until the handshake is confirmed"), not once it is complete.
 *
 * **Why.** quiche's recovery reads `HandshakeStatus::completed` for that gate (and for when to clamp a
 * peer's ack delay, where `RttStats::update_rtt` even names the parameter `handshake_confirmed`), but
 * `Connection::handshake_status` fills it from `is_established()`. A client is established the moment it
 * sends its Finished and confirmed only when HANDSHAKE_DONE arrives, so in between — exactly when its
 * Finished may be lost — a client with a request in flight split its PTOs between the Finished and 1-RTT
 * data the server cannot read yet: Finished, request, Finished, request, each interval double the last.
 * The quic-interop-runner's `handshakeloss` against quic-go: the lost Finished went out again 1, 5 and
 * 21 s later, quic-go dropped the handshake at 10 s, and the client idled out at 30 s. Reproduced by
 * `QuichePatchHandshakeTests.aPingInFlightDoesNotTakeAPtoFromTheLostFinished`: with a request in flight, a
 * Handshake PTO probe re-sends the request too ([patchQuicheHandshakeProbeCarriesAppData]) and hides the
 * split, so the test puts an ack-eliciting PING, which no probe re-sends, in flight instead.
 * `aLostFinishedIsSentAgainAtEveryPtoUntilTheHandshakeIsConfirmed` stays green without this patch.
 *
 * A server confirms when it completes, so only a client's timing changes. Nothing is stranded meanwhile:
 * with no Handshake data in flight the server's own PTO re-sends HANDSHAKE_DONE, and its arrival
 * re-arms the timer (dropping the Handshake space recomputes it).
 *
 * **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuichePtoWaitsForConfirmation(sourceDir: File) {
    val marker = "socket-pto-waits-for-confirmation"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor = "            completed: self.is_established(),\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `completed: self.is_established(),` not found exactly once in quiche's lib.rs — a quiche " +
                "bump moved it, or upstream now gates the Application Data PTO on confirmation. If so, DELETE " +
                "patchQuichePtoWaitsForConfirmation and KEEP " +
                "QuichePatchHandshakeTests.aLostFinishedIsSentAgainAtEveryPtoUntilTheHandshakeIsConfirmed; otherwise " +
                "re-fit the anchor.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            "            // $marker: RFC 9002 §6.2.1 gates the Application Data PTO on confirmation.\n" +
                "            completed: self.handshake_confirmed,\n",
        ),
    )
    logger.lifecycle("Patched quiche source: the Application Data PTO waits for handshake confirmation")
}

/**
 * Read a peer's key update as soon as the handshake is **complete**, not only once it is confirmed.
 *
 * **Why.** quiche derives the next 1-RTT keys for a packet whose key phase differs from its own only when
 * `handshake_confirmed` is set, and a client sets that only when HANDSHAKE_DONE arrives. RFC 9001 §6.1 lets a
 * server update its keys as soon as it has completed the handshake and holds an acknowledgement in the
 * current phase. Lose the HANDSHAKE_DONE packet and a server that updates (quinn does) re-sends it, and the
 * response with it, in the new phase: every such packet fails to decrypt and is dropped silently, the client
 * never confirms, and it idles out. The quic-interop-runner's `handshakeloss` against quinn: the client's
 * trace holds nine datagrams from quinn after its last decrypted one, all in the flipped key phase.
 *
 * A packet that decrypts under the derived keys proves the peer holds them, so reading it before
 * confirmation weakens nothing.
 *
 * The read after confirmation is `KeyUpdateTestSuite`'s; the read before it, the one this patch changes, is guarded only by
 * the interop gate's non-gating cells of our client against quinn, `handshakeloss` and
 * `handshakecorruption` (test-harness/quic-interop/expectations.json).
 *
 * **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuichePeerKeyUpdateReadBeforeConfirmation(sourceDir: File) {
    val marker = "socket-peer-key-update-before-confirmation"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        "        if self.handshake_confirmed &&\n            hdr.ty != Type::ZeroRTT &&\n" +
            "            hdr.key_phase != self.key_phase\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the peer key-update check was not found exactly once in quiche's lib.rs — a quiche " +
                "bump moved it, or upstream now reads a key update before confirmation. If so, DELETE " +
                "patchQuichePeerKeyUpdateReadBeforeConfirmation; otherwise re-fit the anchor.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            "        // $marker: a peer may update its keys once its handshake is complete (RFC 9001 §6.1).\n" +
                "        if (self.handshake_confirmed || self.is_established()) &&\n" +
                "            hdr.ty != Type::ZeroRTT &&\n" +
                "            hdr.key_phase != self.key_phase\n",
        ),
    )
    logger.lifecycle("Patched quiche source: a peer's key update is read once the handshake is complete")
}

/**
 * RFC 9001 section 6: start key updates, and keep to the AEAD's confidentiality and integrity limits.
 *
 * **Why.** quiche answers a peer's key update and never starts one, and it never counts what a key has
 * protected, so a connection that sends more than 2^23 packets with AES-GCM exceeds the limit RFC 9001 section
 * 6.6 sets (confidentiality: 2^23 packets sealed per key; integrity: 2^52 forged packets read, 2^36 for
 * ChaCha20-Poly1305). With this patch:
 *  - a 1-RTT key that has sealed 2^22 packets (half of AES-GCM's limit) is replaced by the next generation when
 *    section 6.1 allows it: the handshake is confirmed, no update is being answered and a packet of the current
 *    key was acknowledged. The previous key reads the peer's old-phase packets until the peer answers, then for
 *    three PTOs, as for an update the peer starts;
 *  - a key at its confidentiality limit that cannot be replaced closes the connection with AEAD_LIMIT_REACHED
 *    (0xf), as do forged packets (every packet that fails authentication, under any key) reaching the integrity
 *    limit;
 *  - `quiche_conn_initiate_key_update` starts an update on request (false while one may not start) and
 *    `quiche_conn_key_updates` counts the updates of either side.
 * A peer's update stays quiche's own code (a second one before the first is acknowledged is KEY_UPDATE_ERROR).
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws.
 */
fun patchQuicheKeyUpdate(sourceDir: File) {
    val marker = "socket-key-update"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!libRs.exists() || !ffiRs.exists()) return
    var text = libRs.readText()
    if (text.contains(marker)) return

    fun edit(
        what: String,
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: the $what anchor was not found exactly once in quiche's lib.rs; a quiche bump moved it. " +
                    "Re-fit patchQuicheKeyUpdate.",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        "connection fields",
        listOf(
            "    /// Key phase bit used for outgoing protected packets.",
            "    key_phase: bool,",
            "",
        ).joinToString("\n"),
        listOf(
            "    /// Key phase bit used for outgoing protected packets.",
            "    key_phase: bool,",
            "",
            "    // socket-key-update: 1-RTT packets sealed with the current key (RFC 9001 section 6.6).",
            "    socket_key_sealed: u64,",
            "",
            "    // socket-key-update: the first packet number sealed with the current key.",
            "    socket_key_first_pn: u64,",
            "",
            "    // socket-key-update: packets received that failed authentication, across every key (RFC 9001 section 6.6).",
            "    socket_aead_failures: u64,",
            "",
            "    // socket-key-update: this endpoint updated its keys and the peer has not yet sent in the new phase.",
            "    socket_key_self_update_pending: bool,",
            "",
            "    // socket-key-update: key updates this connection went through, started by either side.",
            "    socket_key_updates: u64,",
            "",
        ).joinToString("\n"),
    )
    edit(
        "connection initialiser",
        listOf(
            "            key_phase: false,",
            "",
            "            ack_eliciting_sent: false,",
            "",
        ).joinToString("\n"),
        listOf(
            "            key_phase: false,",
            "",
            "            socket_key_sealed: 0,",
            "",
            "            socket_key_first_pn: 0,",
            "",
            "            socket_aead_failures: 0,",
            "",
            "            socket_key_self_update_pending: false,",
            "",
            "            socket_key_updates: 0,",
            "",
            "            ack_eliciting_sent: false,",
            "",
        ).joinToString("\n"),
    )
    edit(
        "before sealing",
        listOf(
            "        let pkt_type = self.write_pkt_type(send_pid)?;",
            "",
            "        let max_dgram_len",
        ).joinToString("\n"),
        listOf(
            "        let pkt_type = self.write_pkt_type(send_pid)?;",
            "",
            "        // socket-key-update: before a 1-RTT packet is sealed, keep to the AEAD's confidentiality limit.",
            "        if pkt_type == Type::Short && !is_closing {",
            "            self.socket_key_update_before_seal(send_pid, now);",
            "        }",
            "",
            "        let max_dgram_len",
        ).joinToString("\n"),
    )
    edit(
        "after sealing",
        listOf(
            "            None,",
            "            aead,",
            "        )?;",
            "",
            "        let sent_pkt_has_data",
        ).joinToString("\n"),
        listOf(
            "            None,",
            "            aead,",
            "        )?;",
            "",
            "        if hdr_ty == Type::Short {",
            "            self.socket_key_sealed += 1;",
            "        }",
            "",
            "        let sent_pkt_has_data",
        ).joinToString("\n"),
    )
    edit(
        "decrypt",
        listOf(
            "        let mut payload = packet::decrypt_pkt(",
            "            &mut b,",
            "            pn,",
            "            pn_len,",
            "            payload_len,",
            "            aead,",
            "        )",
            "        .map_err(|e| {",
            "            drop_pkt_on_err(e, self.recv_count, self.is_server, &self.trace_id)",
            "        })?;",
            "",
        ).joinToString("\n"),
        listOf(
            "        let aead_alg = aead.alg();",
            "",
            "        let decrypted =",
            "            packet::decrypt_pkt(&mut b, pn, pn_len, payload_len, aead);",
            "",
            "        // socket-key-update: a packet that fails authentication counts against the AEAD's integrity limit. Zero",
            "        // padding after a datagram's last packet has no fixed bit (RFC 9000 section 17.2) and is no attempt at a packet.",
            "        if matches!(decrypted, Err(Error::CryptoFail)) && first_byte & 0x40 != 0 {",
            "            self.socket_note_forged_packet(aead_alg);",
            "        }",
            "",
            "        let mut payload = decrypted.map_err(|e| {",
            "            drop_pkt_on_err(e, self.recv_count, self.is_server, &self.trace_id)",
            "        })?;",
            "",
        ).joinToString("\n"),
    )
    edit(
        "peer update flips the phase",
        listOf(
            "            self.key_phase = !self.key_phase;",
            "",
        ).joinToString("\n"),
        listOf(
            "            self.key_phase = !self.key_phase;",
            "",
            "            // socket-key-update: the new key starts its own packet count.",
            "            self.socket_key_sealed = 0;",
            "            self.socket_key_first_pn = self.next_pkt_num;",
            "            self.socket_key_updates += 1;",
            "",
        ).joinToString("\n"),
    )
    edit(
        "peer answers our update",
        listOf(
            "        if !self.is_server && !self.got_peer_conn_id {",
            "            if self.odcid.is_none() {",
        ).joinToString("\n"),
        listOf(
            "        // socket-key-update: the peer's first packet in the phase this endpoint started shows it has the new keys.",
            "        if self.socket_key_self_update_pending &&",
            "            hdr.ty == Type::Short &&",
            "            hdr.key_phase == self.key_phase",
            "        {",
            "            let retain = self.paths.get(recv_pid)?.recovery.pto() * 3;",
            "",
            "            if let Some(key_update) =",
            "                self.crypto_ctx[epoch].key_update.as_mut()",
            "            {",
            "                key_update.pn_on_update = pn;",
            "                key_update.update_acked = true;",
            "                key_update.timer = now + retain;",
            "            }",
            "",
            "            self.socket_key_self_update_pending = false;",
            "        }",
            "",
            "        if !self.is_server && !self.got_peer_conn_id {",
            "            if self.odcid.is_none() {",
        ).joinToString("\n"),
    )
    edit(
        "previous key retention",
        listOf(
            "            if timer <= now {",
            "                // Discard previous key once key update timer expired.",
            "                let _ = self.crypto_ctx[packet::Epoch::Application]",
            "                    .key_update",
            "                    .take();",
            "            }",
            "",
        ).joinToString("\n"),
        listOf(
            "            if timer <= now {",
            "                if self.socket_key_self_update_pending {",
            "                    // socket-key-update: the peer has not answered this endpoint's update, so its packets",
            "                    // still arrive in the old phase and the previous key stays.",
            "                    if let Some(retain) = self",
            "                        .paths",
            "                        .iter()",
            "                        .map(|(_, p)| p.recovery.pto() * 3)",
            "                        .max()",
            "                    {",
            "                        if let Some(key_update) = self.crypto_ctx",
            "                            [packet::Epoch::Application]",
            "                            .key_update",
            "                            .as_mut()",
            "                        {",
            "                            key_update.timer = now + retain;",
            "                        }",
            "                    }",
            "                } else {",
            "                    // Discard previous key once key update timer expired.",
            "                    let _ = self.crypto_ctx[packet::Epoch::Application]",
            "                        .key_update",
            "                        .take();",
            "                }",
            "            }",
            "",
        ).joinToString("\n"),
    )

    text +=
        listOf(
            "",
            "",
            "// socket-key-update: RFC 9001 section 6. quiche answers a peer's key update and never starts one, and it",
            "// never counts what an AEAD key has protected. This endpoint starts an update before the key reaches half",
            "// of its confidentiality limit, and closes with AEAD_LIMIT_REACHED at the limit or when forged packets",
            "// reach the integrity limit.",
            "const SOCKET_AEAD_LIMIT_REACHED: u64 = 0xf;",
            "",
            "/// The most 1-RTT packets one key seals before an update is started, whatever the AEAD allows.",
            "const SOCKET_KEY_UPDATE_AFTER: u64 = 1 << 22;",
            "",
            "/// (confidentiality limit in packets, integrity limit in packets), RFC 9001 section 6.6 and appendix B.",
            "fn socket_aead_limits(alg: crypto::Algorithm) -> (u64, u64) {",
            "    match alg {",
            "        crypto::Algorithm::AES128_GCM | crypto::Algorithm::AES256_GCM =>",
            "            (1 << 23, 1 << 52),",
            "        crypto::Algorithm::ChaCha20_Poly1305 => (1 << 62, 1 << 36),",
            "    }",
            "}",
            "",
            "impl<F: BufFactory> Connection<F> {",
            "    /// Whether this endpoint may start a key update now (RFC 9001 section 6.1): its handshake is confirmed,",
            "    /// no update of either side is still being answered, and a packet sealed with the current key has been",
            "    /// acknowledged.",
            "    fn socket_key_update_allowed(&self) -> bool {",
            "        let epoch = packet::Epoch::Application;",
            "",
            "        if !self.handshake_confirmed ||",
            "            self.crypto_ctx[epoch].crypto_seal.is_none() ||",
            "            self.crypto_ctx[epoch].crypto_open.is_none() ||",
            "            self.socket_key_self_update_pending",
            "        {",
            "            return false;",
            "        }",
            "",
            "        if self.crypto_ctx[epoch]",
            "            .key_update",
            "            .as_ref()",
            "            .is_some_and(|key_update| !key_update.update_acked)",
            "        {",
            "            return false;",
            "        }",
            "",
            "        self.paths",
            "            .iter()",
            "            .filter_map(|(_, p)| p.recovery.get_largest_acked_on_epoch(epoch))",
            "            .max()",
            "            .is_some_and(|acked| acked >= self.socket_key_first_pn)",
            "    }",
            "",
            "    /// Switches this endpoint's 1-RTT keys to the next generation and flips the key phase. The previous",
            "    /// key reads the peer's packets until the peer answers in the new phase.",
            "    fn socket_start_key_update(&mut self, now: Instant) -> Result<()> {",
            "        let epoch = packet::Epoch::Application;",
            "",
            "        let open_next = self.crypto_ctx[epoch]",
            "            .crypto_open",
            "            .as_ref()",
            "            .ok_or(Error::InvalidState)?",
            "            .derive_next_packet_key()?;",
            "",
            "        let seal_next = self.crypto_ctx[epoch]",
            "            .crypto_seal",
            "            .as_ref()",
            "            .ok_or(Error::InvalidState)?",
            "            .derive_next_packet_key()?;",
            "",
            "        let retain = self",
            "            .paths",
            "            .iter()",
            "            .map(|(_, p)| p.recovery.pto() * 3)",
            "            .max()",
            "            .ok_or(Error::InvalidState)?;",
            "",
            "        let open_prev = self.crypto_ctx[epoch]",
            "            .crypto_open",
            "            .replace(open_next)",
            "            .ok_or(Error::InvalidState)?;",
            "",
            "        let _ = self.crypto_ctx[epoch].crypto_seal.replace(seal_next);",
            "",
            "        // Every packet number the peer sends before it answers is in the old phase.",
            "        self.crypto_ctx[epoch].key_update = Some(packet::KeyUpdate {",
            "            crypto_open: open_prev,",
            "            pn_on_update: u64::MAX,",
            "            update_acked: false,",
            "            timer: now + retain,",
            "        });",
            "",
            "        self.key_phase = !self.key_phase;",
            "        self.socket_key_sealed = 0;",
            "        self.socket_key_first_pn = self.next_pkt_num;",
            "        self.socket_key_self_update_pending = true;",
            "        self.socket_key_updates += 1;",
            "",
            "        trace!(\"{} key update started\", self.trace_id);",
            "",
            "        Ok(())",
            "    }",
            "",
            "    /// Before each 1-RTT packet is sealed: start an update once the key has sealed its share, and close",
            "    /// with AEAD_LIMIT_REACHED when the key reaches its confidentiality limit with no update possible.",
            "    fn socket_key_update_before_seal(&mut self, send_pid: usize, now: Instant) {",
            "        let alg = match self.crypto_ctx[packet::Epoch::Application]",
            "            .crypto_seal",
            "            .as_ref()",
            "        {",
            "            Some(seal) => seal.alg(),",
            "            None => return,",
            "        };",
            "",
            "        let (confidentiality, _) = socket_aead_limits(alg);",
            "        let update_after = cmp::min(confidentiality / 2, SOCKET_KEY_UPDATE_AFTER);",
            "",
            "        if self.socket_key_sealed >= update_after &&",
            "            self.socket_key_update_allowed()",
            "        {",
            "            if let Err(e) = self.socket_start_key_update(now) {",
            "                trace!(\"{} key update failed: {:?}\", self.trace_id, e);",
            "            }",
            "        }",
            "",
            "        if self.socket_key_sealed >= confidentiality {",
            "            trace!(",
            "                \"{} AEAD confidentiality limit reached on path {}\",",
            "                self.trace_id,",
            "                send_pid",
            "            );",
            "",
            "            let _ = self.close(",
            "                false,",
            "                SOCKET_AEAD_LIMIT_REACHED,",
            "                b\"AEAD confidentiality limit\",",
            "            );",
            "        }",
            "    }",
            "",
            "    /// A packet failed authentication: count it, and close when the count reaches the AEAD's integrity limit.",
            "    fn socket_note_forged_packet(&mut self, alg: crypto::Algorithm) {",
            "        let (_, integrity) = socket_aead_limits(alg);",
            "",
            "        self.socket_aead_failures += 1;",
            "",
            "        if self.socket_aead_failures >= integrity {",
            "            let _ = self.close(",
            "                false,",
            "                SOCKET_AEAD_LIMIT_REACHED,",
            "                b\"AEAD integrity limit\",",
            "            );",
            "        }",
            "    }",
            "}",
            "",
        ).joinToString("\n")
    libRs.writeText(text)
    ffiRs.appendText(
        listOf(
            "",
            "// socket-key-update: start a key update now (RFC 9001 section 6.1). False while one may not be started.",
            "#[no_mangle]",
            "pub extern \"C\" fn quiche_conn_initiate_key_update(conn: &mut Connection) -> bool {",
            "    conn.socket_key_update_allowed() &&",
            "        conn.socket_start_key_update(crate::now()).is_ok()",
            "}",
            "",
            "// socket-key-update: how many key updates this connection went through, started by either side.",
            "#[no_mangle]",
            "pub extern \"C\" fn quiche_conn_key_updates(conn: &Connection) -> u64 {",
            "    conn.socket_key_updates",
            "}",
            "",
        ).joinToString("\n"),
    )
    logger.lifecycle("Patched quiche source: key updates started, AEAD limits enforced")
}

/**
 * The simulation library's key-update hooks (see [patchQuicheKeyUpdate]): the AEAD limits a test sets for the
 * process, so the limit paths run in a few packets, and a key update started whether or not section 6.1 allows
 * one yet, so a test can play a peer that updates twice. Applied to a [QuicheFlavour.Sim] tree only, after
 * [patchQuicheKeyUpdate]; compiled only under `--cfg socket_sim`.
 */
fun patchQuicheKeyUpdateSimHooks(sourceDir: File) {
    val marker = "socket-key-update-sim"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!libRs.exists() || !ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    val anchor =
        listOf(
            "fn socket_aead_limits(alg: crypto::Algorithm) -> (u64, u64) {",
            "    match alg {",
        ).joinToString("\n")
    val text = libRs.readText()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: socket_aead_limits was not found exactly once in quiche's lib.rs; patchQuicheKeyUpdate moved. " +
                "Re-fit patchQuicheKeyUpdateSimHooks.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            listOf(
                "#[cfg(socket_sim)]",
                "static SOCKET_SIM_CONFIDENTIALITY: std::sync::atomic::AtomicU64 =",
                "    std::sync::atomic::AtomicU64::new(0);",
                "",
                "#[cfg(socket_sim)]",
                "static SOCKET_SIM_INTEGRITY: std::sync::atomic::AtomicU64 =",
                "    std::sync::atomic::AtomicU64::new(0);",
                "",
                "#[cfg(socket_sim)]",
                "pub(crate) fn set_sim_aead_limits(limits: Option<(u64, u64)>) {",
                "    let (confidentiality, integrity) = limits.unwrap_or((0, 0));",
                "",
                "    SOCKET_SIM_CONFIDENTIALITY",
                "        .store(confidentiality, std::sync::atomic::Ordering::Relaxed);",
                "    SOCKET_SIM_INTEGRITY.store(integrity, std::sync::atomic::Ordering::Relaxed);",
                "}",
                "",
                "fn socket_aead_limits(alg: crypto::Algorithm) -> (u64, u64) {",
                "    #[cfg(socket_sim)]",
                "    {",
                "        let confidentiality =",
                "            SOCKET_SIM_CONFIDENTIALITY.load(std::sync::atomic::Ordering::Relaxed);",
                "",
                "        if confidentiality != 0 {",
                "            return (",
                "                confidentiality,",
                "                SOCKET_SIM_INTEGRITY.load(std::sync::atomic::Ordering::Relaxed),",
                "            );",
                "        }",
                "    }",
                "",
                "    match alg {",
            ).joinToString("\n"),
        ),
    )
    ffiRs.appendText(
        listOf(
            "",
            "// socket-key-update-sim: the simulation library's key-update hooks. The limits are the process's.",
            "#[cfg(socket_sim)]",
            "#[no_mangle]",
            "pub extern \"C\" fn quiche_sim_set_aead_limits(confidentiality: u64, integrity: u64) {",
            "    crate::set_sim_aead_limits(Some((confidentiality, integrity)));",
            "}",
            "",
            "#[cfg(socket_sim)]",
            "#[no_mangle]",
            "pub extern \"C\" fn quiche_sim_clear_aead_limits() {",
            "    crate::set_sim_aead_limits(None);",
            "}",
            "",
            "// Starts a key update whether or not RFC 9001 section 6.1 allows one yet, so a test can play a peer that updates twice.",
            "#[cfg(socket_sim)]",
            "#[no_mangle]",
            "pub extern \"C\" fn quiche_sim_force_key_update(conn: &mut Connection) -> bool {",
            "    conn.socket_start_key_update(crate::now()).is_ok()",
            "}",
            "",
        ).joinToString("\n"),
    )
    logger.lifecycle("Patched quiche source: simulation key-update hooks behind cfg(socket_sim)")
}

/**
 * Make every PTO probe sent in the Initial or Handshake space carry the oldest CRYPTO bytes the peer has
 * not acknowledged, rather than a bare PING once the first probe has taken them.
 *
 * **Why.** From its second PTO quiche sends two probes (RFC 9002 §6.2.4), but it re-queues the lost
 * CRYPTO range once: the first probe carries it and the second, finding nothing left to send, is a
 * PING. Lose the first and the PING arrives alone, and a handshake flight is only as resilient as one
 * datagram per PTO. Two interop failures came from exactly that (quic-interop-runner `handshakeloss` /
 * `handshakecorruption`):
 *  - msquic answered a PING-only Initial from one connection id and the ClientHello, when it came, from
 *    another. Our client had switched to the first (RFC 9000 §7.2) and closed with
 *    TRANSPORT_PARAMETER_ERROR on the server's `initial_source_connection_id`; or, its acknowledgement
 *    lost, the runner counted two handshakes for one connection.
 *  - A lost Finished likewise reached quic-go once per PTO, too rarely to beat its 10 s handshake limit.
 * RFC 9002 §6.2.4 has a probe carry unacknowledged data when there is any, and lets both probes carry
 * the same data. Reproduced by `QuichePatchHandshakeTests.bothProbesOfAPtoCarryALostClientHello` and
 * `bothProbesOfAPtoCarryALostFinished`.
 *
 * The edit: just before `send_single` builds its CRYPTO frame, a probe (`loss_probes(epoch) > 0`) in a
 * handshake space whose crypto stream has nothing queued marks the oldest unacknowledged bytes, at most
 * what the packet has room for, for retransmission. With nothing unacknowledged it is a PING as before.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheHandshakeProbesCarryCrypto(sourceDir: File) {
    val marker = "socket-handshake-probes-carry-crypto"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor = "        // Create CRYPTO frame.\n        if crypto_ctx.crypto_stream.is_flushable() &&\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the CRYPTO frame block of send_single was not found exactly once in quiche's lib.rs — a " +
                "quiche bump moved it. Re-fit patchQuicheHandshakeProbesCarryCrypto (or delete it if quiche's " +
                "PTO probes now all carry unacknowledged CRYPTO data) and re-verify with " +
                "QuichePatchHandshakeTests.bothProbesOfAPtoCarryALostClientHello.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |        // $marker: a PTO probe in a handshake space re-sends the oldest
            |        // unacknowledged CRYPTO bytes instead of a bare PING (RFC 9002 §6.2.4).
            |        if epoch != packet::Epoch::Application &&
            |            path.recovery.loss_probes(epoch) > 0 &&
            |            !crypto_ctx.crypto_stream.is_flushable() &&
            |            left > frame::MAX_CRYPTO_OVERHEAD &&
            |            !is_closing
            |        {
            |            let send = &mut crypto_ctx.crypto_stream.send;
            |            let unacked = send.off_back().saturating_sub(send.ack_off());
            |            if unacked > 0 {
            |                let room = (left - frame::MAX_CRYPTO_OVERHEAD) as u64;
            |                let ack_off = send.ack_off();
            |                send.retransmit(ack_off, cmp::min(unacked, room) as usize);
            |            }
            |        }
            |
            |
            """.trimMargin() + anchor,
        ),
    )
    logger.lifecycle("Patched quiche source: every handshake PTO probe carries unacknowledged CRYPTO data")
}

/**
 * Re-send a lost handshake flight whole — the oldest unacknowledged CRYPTO bytes of the Initial **and**
 * the Handshake space, coalesced — at the two moments it is known or suspected lost:
 *  1. **A server receives an Initial packet that brings no new CRYPTO data** (a repeated ClientHello, or
 *     a client's PING probe) while its own Initial CRYPTO data is unacknowledged. RFC 9002 §6.2.3: the
 *     client evidently did not get the server's Initial packets, and the server MAY re-send its
 *     unacknowledged CRYPTO data before the PTO, a limited number of times per connection. quiche
 *     answered with a bare ACK. Capped at `SOCKET_MAX_FLIGHT_RESENDS` per connection, so a peer that
 *     answers every undecryptable packet with an Initial cannot drive an endless exchange (the
 *     anti-amplification limit bounds each answer as well).
 *  2. **A server's PTO before the handshake is confirmed.** RFC 9002 §6.2.4: besides the space whose
 *     timer expired, a sender SHOULD send ack-eliciting packets in the other spaces with data in flight,
 *     coalescing them. quiche probed one space per PTO, so a server whose ServerHello and Handshake
 *     packets were lost re-sent the ServerHello on one PTO and the Handshake packets on the next — each
 *     useless to the client without the other. Server only: a client never holds unacknowledged CRYPTO
 *     data in both spaces (it discards its Initial keys when it first sends a Handshake packet), and the
 *     crypto streams are connection-wide, so marking them on a client PTO would make a long-header
 *     packet due on whatever path sends next — a migration probe path has no source connection id for
 *     one, and quiche refuses the send (`InvalidState`).
 *
 * **Why.** The quic-interop-runner `handshakeloss` / `handshakecorruption` with our server against
 * quic-go (runs 42324644154, 42326957428, 42329439382, 42331807229): the ServerHello was lost, quic-go
 * re-sent its ClientHello at 106 ms and PING probes at 0.3, 0.7, 1.3, 2 and 4 s, each answered by an ACK
 * alone; the server's first PTO (1 s) re-sent only the ServerHello, lost again, and its second (2 s) only
 * the Handshake packets, which arrived and could not be decrypted. quic-go abandons a handshake at 10 s.
 * Reproduced by `QuichePatchHandshakeTests.aRepeatedClientHelloBringsTheServersLostFlightAgainAtOnce` and
 * `QuichePatchHandshakeTests.aServerPtoResendsTheWholeLostFlightNotOneSpaceOfIt`.
 *
 * Each space re-sends at most `SOCKET_FLIGHT_RESEND_CHUNK` bytes from its oldest unacknowledged offset —
 * one packet's worth, the bytes the peer is missing first — so a large certificate chain does not turn a
 * hint into a burst; the rest follows as the peer acknowledges. The retransmissions are ordinary data:
 * congestion control and the anti-amplification limit still apply.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheLostFlightIsResentWhole(sourceDir: File) {
    val marker = "socket-lost-flight-resent-whole"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    var text = libRs.readText()
    if (text.contains(marker)) return

    fun edit(
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: an anchor was not found exactly once in quiche's lib.rs — a quiche bump moved it. " +
                    "Re-fit patchQuicheLostFlightIsResentWhole (or delete it if quiche now re-sends its " +
                    "unacknowledged handshake CRYPTO data on a repeated ClientHello and coalesces every handshake " +
                    "space into its PTO probes) and re-verify with " +
                    "QuichePatchHandshakeTests.aRepeatedClientHelloBringsTheServersLostFlightAgainAtOnce and " +
                    "QuichePatchHandshakeTests.aServerPtoResendsTheWholeLostFlightNotOneSpaceOfIt. Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        "\n    handshake_confirmed: bool,\n",
        "\n    handshake_confirmed: bool,\n\n" +
            "    // $marker: early re-sends of the handshake flight on a repeated ClientHello.\n" +
            "    socket_flight_resends: u8,\n",
    )
    edit(
        "\n            handshake_confirmed: false,\n",
        "\n            handshake_confirmed: false,\n\n            socket_flight_resends: 0,\n",
    )
    edit(
        "        // Process packet payload.\n        while payload.cap() > 0 {\n",
        "        // $marker: where the peer's CRYPTO data in this space stood before this packet.\n" +
            "        let socket_crypto_rx_before = self.socket_crypto_rx(epoch);\n\n" +
            "        // Process packet payload.\n        while payload.cap() > 0 {\n",
    )
    edit(
        "                frame_processing_err = Some(e);\n                break;\n            }\n        }\n\n",
        """
        |                frame_processing_err = Some(e);
        |                break;
        |            }
        |        }
        |
        |        // $marker: an ack-eliciting Initial that brings no new CRYPTO data
        |        // while ours is unacknowledged: the client lacks our Initial (RFC 9002 §6.2.3).
        |        if frame_processing_err.is_none() &&
        |            self.is_server &&
        |            epoch == packet::Epoch::Initial &&
        |            ack_elicited &&
        |            self.socket_flight_resends < Self::SOCKET_MAX_FLIGHT_RESENDS &&
        |            self.socket_crypto_rx(epoch) == socket_crypto_rx_before &&
        |            self.socket_crypto_unacked(packet::Epoch::Initial) > 0
        |        {
        |            self.socket_flight_resends += 1;
        |            self.socket_resend_flight();
        |        }
        |
        |
        """.trimMargin(),
    )
    edit(
        "        // Notify timeout events to the application.\n        self.paths.notify_failed_validations();\n",
        """
        |        // $marker: a server's PTO before confirmation re-sends every handshake
        |        // space's unacknowledged CRYPTO data, coalesced, not only its own (RFC 9002 §6.2.4).
        |        if self.is_server &&
        |            !self.handshake_confirmed &&
        |            self.paths.iter().any(|(_, p)| {
        |                p.recovery.loss_probes(packet::Epoch::Initial) > 0 ||
        |                    p.recovery.loss_probes(packet::Epoch::Handshake) > 0
        |            })
        |        {
        |            self.socket_resend_flight();
        |        }
        |
        |        // Notify timeout events to the application.
        |        self.paths.notify_failed_validations();
        |
        """.trimMargin(),
    )
    edit(
        "    /// Selects the packet type for the next outgoing packet.\n",
        """
        |    // $marker: early re-sends per connection; a peer answering every packet it
        |    // cannot decrypt with an Initial must not drive an endless exchange (RFC 9002 §6.2.3).
        |    const SOCKET_MAX_FLIGHT_RESENDS: u8 = 8;
        |
        |    // $marker: at most one packet's worth per space, oldest bytes first.
        |    const SOCKET_FLIGHT_RESEND_CHUNK: u64 = 1200;
        |
        |    // $marker: how far the peer's CRYPTO data in `epoch` has been read, and its end.
        |    fn socket_crypto_rx(&self, epoch: packet::Epoch) -> (u64, u64) {
        |        let recv = &self.crypto_ctx[epoch].crypto_stream.recv;
        |        (recv.off_front(), recv.max_off())
        |    }
        |
        |    // $marker: our CRYPTO bytes in `epoch` the peer has not acknowledged.
        |    fn socket_crypto_unacked(&self, epoch: packet::Epoch) -> u64 {
        |        let ctx = &self.crypto_ctx[epoch];
        |        if !ctx.has_keys() {
        |            return 0;
        |        }
        |        let send = &ctx.crypto_stream.send;
        |        send.off_back().saturating_sub(send.ack_off())
        |    }
        |
        |    // $marker: queue the oldest unacknowledged CRYPTO bytes of the Initial and
        |    // Handshake spaces to be sent again, so the next datagram coalesces both.
        |    fn socket_resend_flight(&mut self) {
        |        for epoch in [packet::Epoch::Initial, packet::Epoch::Handshake] {
        |            let unacked = self.socket_crypto_unacked(epoch);
        |            if unacked == 0 {
        |                continue;
        |            }
        |            let send = &mut self.crypto_ctx[epoch].crypto_stream.send;
        |            let ack_off = send.ack_off();
        |            let len = cmp::min(unacked, Self::SOCKET_FLIGHT_RESEND_CHUNK);
        |            send.retransmit(ack_off, len as usize);
        |        }
        |    }
        |
        |    /// Selects the packet type for the next outgoing packet.
        |
        """.trimMargin(),
    )
    libRs.writeText(text)
    logger.lifecycle("Patched quiche source: a lost handshake flight is re-sent whole, early on a repeated ClientHello")
}

/**
 * Coalesce the Handshake packets behind an Initial PTO probe even when a second probe is due, so the first probe
 * datagram carries the whole lost flight.
 *
 * **Why.** From its second PTO quiche sends two probes and puts each in a datagram of its own, breaking off a
 * datagram after any probe while another is due. The Initial probe then leaves alone, padded to 1200 bytes, and the
 * Handshake packets [patchQuicheLostFlightIsResentWhole] queued wait for the next datagram, which an unvalidated
 * server's anti-amplification budget often cannot pay for. quic-interop-runner `handshakecorruption` against s2n-quic
 * (run 47342285260): the two of our six datagrams that got through were Initial-only probes of second PTOs, each the
 * last the budget allowed, every copy of the Handshake flight was corrupted, and the client never got it. RFC 9002
 * §6.2.4 has a probe coalesce the other spaces' data in flight. Reproduced by
 * `QuichePatchHandshakeTests.aServersSecondPtoCoalescesTheHandshakeFlightIntoItsFirstProbe`.
 *
 * The edits: `socket_datagram_floor`, the lowest packet number space the datagram being built may still take a packet
 * from, is Initial at the start of every `send_on_path` and bounds `write_pkt_type`'s scan. After an Initial probe with
 * another due, the floor rises to Handshake and the datagram goes on when the next packet would be a Handshake one; the
 * second Initial probe still leaves in a datagram of its own. Applied after [patchQuicheLostFlightIsResentWhole], whose
 * field it sits beside.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheProbeDatagramCarriesHandshake(sourceDir: File) {
    val marker = "socket-probe-datagram-carries-handshake"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    var text = libRs.readText()
    if (text.contains(marker)) return

    fun edit(
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: an anchor was not found exactly once in quiche's lib.rs — a quiche bump moved it. Re-fit " +
                    "patchQuicheProbeDatagramCarriesHandshake (or delete it if quiche now coalesces the other spaces " +
                    "into a PTO's first probe) and re-verify with " +
                    "QuichePatchHandshakeTests.aServersSecondPtoCoalescesTheHandshakeFlightIntoItsFirstProbe. Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        "\n    socket_flight_resends: u8,\n",
        "\n    socket_flight_resends: u8,\n\n" +
            "    // $marker: the lowest space the datagram being built may take a packet from.\n" +
            "    socket_datagram_floor: packet::Epoch,\n",
    )
    edit(
        "\n            socket_flight_resends: 0,\n",
        "\n            socket_flight_resends: 0,\n\n            socket_datagram_floor: packet::Epoch::Initial,\n",
    )
    edit(
        "\n        let mut has_initial = false;\n",
        "\n        // $marker: a new datagram may take a packet from any space.\n" +
            "        self.socket_datagram_floor = packet::Epoch::Initial;\n\n" +
            "        let mut has_initial = false;\n",
    )
    edit(
        """
        |                if self.paths.get_mut(send_pid)?.recovery.loss_probes(epoch) > 0 {
        |                    break;
        |                }
        """.trimMargin(),
        """
        |                if self.paths.get_mut(send_pid)?.recovery.loss_probes(epoch) > 0 {
        |                    // $marker: an Initial probe's datagram still carries the
        |                    // Handshake packets (RFC 9002 §6.2.4); the next Initial probe waits.
        |                    if epoch != packet::Epoch::Initial {
        |                        break;
        |                    }
        |                    self.socket_datagram_floor = packet::Epoch::Handshake;
        |                    if !matches!(self.write_pkt_type(send_pid), Ok(Type::Handshake)) {
        |                        break;
        |                    }
        |                }
        """.trimMargin(),
    )
    edit(
        """
        |        for &epoch in packet::Epoch::epochs(
        |            packet::Epoch::Initial..=packet::Epoch::Application,
        |        ) {
        |            let crypto_ctx = &self.crypto_ctx[epoch];
        |            let pkt_space = &self.pkt_num_spaces[epoch];
        """.trimMargin(),
        """
        |        for &epoch in packet::Epoch::epochs(
        |            // $marker: no space below the datagram's floor.
        |            self.socket_datagram_floor..=packet::Epoch::Application,
        |        ) {
        |            let crypto_ctx = &self.crypto_ctx[epoch];
        |            let pkt_space = &self.pkt_num_spaces[epoch];
        """.trimMargin(),
    )
    libRs.writeText(text)
    logger.lifecycle("Patched quiche source: an Initial PTO probe's datagram carries the Handshake packets behind it")
}

/**
 * Make every PTO probe a server sends in the Application Data space carry HANDSHAKE_DONE until the client
 * has acknowledged it, instead of a bare PING.
 *
 * **Why.** quiche re-sends HANDSHAKE_DONE only once the packet carrying it is declared lost, which takes
 * an acknowledgement of a later packet. Its PTO probes re-queue the frames of unacknowledged packets
 * that carried CRYPTO or STREAM data only, so a probe after a lost HANDSHAKE_DONE was a PING. A client
 * that never gets HANDSHAKE_DONE never confirms the handshake, so it never arms its Application Data PTO
 * (RFC 9002 §6.2.1) and never re-sends a lost request. quic-interop-runner `handshakeloss` with our server
 * against quic-go (run 42345499750): HANDSHAKE_DONE and the server's next packet were lost, quic-go's
 * request had arrived before the handshake completed and been dropped, the server probed with PINGs at
 * 1, 3, 7 and 15 s, and quic-go's three acknowledgements of them were lost as well. quic-go re-sent only
 * its Finished, which the confirmed server could no longer read, and the connection idled out at 30 s.
 * RFC 9002 §6.2.4 has a probe carry new or previously sent data when there is any. Reproduced by
 * `QuichePatchHandshakeTests.everyServerPtoProbeCarriesAnUnacknowledgedHandshakeDone`.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheHandshakeDoneRidesEveryProbe(sourceDir: File) {
    val marker = "socket-handshake-done-rides-every-probe"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |            if self.handshake_completed &&
        |                !self.handshake_done_sent &&
        |                self.is_server
        |            {
        |                let frame = frame::Frame::HandshakeDone;
        |
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the HANDSHAKE_DONE block of send_single was not found exactly once in quiche's lib.rs — a " +
                "quiche bump moved it. Re-fit patchQuicheHandshakeDoneRidesEveryProbe (or delete it if quiche's " +
                "PTO probes now carry an unacknowledged HANDSHAKE_DONE) and re-verify with " +
                "QuichePatchHandshakeTests.everyServerPtoProbeCarriesAnUnacknowledgedHandshakeDone.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |            // $marker: a PTO probe re-sends HANDSHAKE_DONE until it is acknowledged.
            |            if self.handshake_completed &&
            |                (!self.handshake_done_sent ||
            |                    (!self.handshake_done_acked &&
            |                        path.recovery.loss_probes(epoch) > 0)) &&
            |                self.is_server
            |            {
            |                let frame = frame::Frame::HandshakeDone;
            |
            """.trimMargin(),
        ),
    )
    logger.lifecycle("Patched quiche source: a server's PTO probe carries an unacknowledged HANDSHAKE_DONE")
}

/**
 * Reset the PTO backoff when a packet number space's keys are discarded, as RFC 9002 §6.2.1 requires
 * ("When Initial or Handshake keys are discarded, the PTO and loss detection timers MUST be reset") and
 * its Appendix A.10 spells out (`pto_count = 0` in `OnPacketNumberSpaceDiscarded`).
 *
 * **Why.** quiche's `on_pkt_num_space_discarded` cleared the space but kept `pto_count`, so the backoff a
 * lossy handshake had built up carried into the next space: a client whose Finished took two PTOs to
 * arrive waited four PTOs to re-send a lost request, and one whose ClientHello took three waited eight to
 * re-send its Finished. quic-interop-runner `handshakeloss` / `handshakecorruption` with our client: against
 * quic-go (run 43559668153) the Finished went out again 8 s after it was lost, after quic-go's 5 s
 * handshake limit; against s2n-quic (run 43604040594) a request waited 25 s after HANDSHAKE_DONE, and the
 * read deadline fired first. Reproduced by
 * `QuichePatchHandshakeTests.theClientsPtoBackoffStartsAgainWhenItDiscardsItsHandshakeKeys`.
 *
 * The edit adds `self.pto_count = 0` before the timer is re-armed, in both recovery implementations.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuichePtoBackoffResetsOnKeyDiscard(sourceDir: File) {
    val marker = "socket-pto-backoff-resets-on-key-discard"
    val legacyRs = sourceDir.resolve("quiche/src/recovery/congestion/recovery.rs")
    val gcongestionRs = sourceDir.resolve("quiche/src/recovery/gcongestion/recovery.rs")
    if (listOf(legacyRs, gcongestionRs).any { !it.exists() }) return
    if (legacyRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: the end of on_pkt_num_space_discarded was not found exactly once in ${file.name} — a " +
                    "quiche bump moved it, or upstream now resets the PTO backoff there. If so, DELETE " +
                    "patchQuichePtoBackoffResetsOnKeyDiscard and KEEP " +
                    "QuichePatchHandshakeTests.theClientsPtoBackoffStartsAgainWhenItDiscardsItsHandshakeKeys; otherwise " +
                    "re-fit the anchor.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val rearm = "        self.set_loss_detection_timer(handshake_status, now);\n    }\n"
    val reset = "        // $marker: RFC 9002 §6.2.1 and A.10.\n        self.pto_count = 0;\n\n"
    val legacyEnd = "        epoch.loss_probes = 0;\n        epoch.in_flight_count = 0;\n\n"
    replaceOnce(legacyRs, legacyEnd + rearm, legacyEnd + reset + rearm)
    val gcongestionEnd = "            .saturating_subtract(epoch.discard(&mut self.pacer), now);\n"
    replaceOnce(gcongestionRs, gcongestionEnd + rearm, gcongestionEnd + reset + rearm)
    logger.lifecycle("Patched quiche source: the PTO backoff resets when a packet number space's keys are discarded")
}

/**
 * Reset the PTO backoff on an acknowledgement only when the peer has validated our address, as RFC 9002 §6.2.1
 * requires: "the PTO backoff is not reset at a client that is not yet certain that the server has finished validating
 * the client's address. That is, a client does not reset the PTO backoff factor on receiving acknowledgments in Initial
 * packets."
 *
 * **Why.** quiche's `on_ack_received` set `pto_count = 0` on every acknowledgement. A server that acknowledges a
 * client's Initials and never answers (kwik in quic-interop-runner `handshakecorruption`, run 48104379075) kept the
 * backoff at zero for the whole handshake: 1404 packets in 60 s, a gap of 35 to 140 ms throughout, where the backoff
 * would have spread them out.
 *
 * `HandshakeStatus::peer_verified_address` is `peer_verified_initial_address`: true at a server from the start, and at a
 * client once it processes an acknowledgement in a Handshake packet or in an established connection's 1-RTT packet, or
 * HANDSHAKE_DONE (lib.rs sets it before it reads the status). None of this repository's patches sets it otherwise, so
 * it means what the RFC says. The edit guards `self.pto_count = 0` in both recovery implementations; the reset on a
 * discarded packet number space ([patchQuichePtoBackoffResetsOnKeyDiscard]) stays unconditional. Under
 * [patchQuicheHandshakePtoCeiling] the interval a client waits in the handshake stays capped by the ceiling, which
 * grows by its rule's factor at each expiry whether or not the backoff was reset.
 *
 * Reproduced by `QuichePatchHandshakeTests.aClientAcknowledgedOnlyInInitialsKeepsBackingOffItsProbes`.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheClientPtoBackoffKeptUntilAddressValidated(sourceDir: File) {
    val marker = "socket-client-pto-backoff-kept-until-address-validated"
    val legacyRs = sourceDir.resolve("quiche/src/recovery/congestion/recovery.rs")
    val gcongestionRs = sourceDir.resolve("quiche/src/recovery/gcongestion/recovery.rs")
    if (listOf(legacyRs, gcongestionRs).any { !it.exists() }) return
    if (legacyRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: the PTO reset in on_ack_received was not found exactly once in ${file.name} — a quiche bump " +
                    "moved it, or upstream now keeps the backoff until the address is validated. If so, DELETE " +
                    "patchQuicheClientPtoBackoffKeptUntilAddressValidated and KEEP " +
                    "QuichePatchHandshakeTests.aClientAcknowledgedOnlyInInitialsKeepsBackingOffItsProbes; otherwise " +
                    "re-fit the anchor.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val guarded =
        "        // $marker: RFC 9002 §6.2.1.\n" +
            "        if handshake_status.peer_verified_address {\n            self.pto_count = 0;\n        }\n"
    replaceOnce(
        legacyRs,
        "        self.bytes_in_flight.saturating_subtract(acked_bytes, now);\n\n        self.pto_count = 0;\n",
        "        self.bytes_in_flight.saturating_subtract(acked_bytes, now);\n\n$guarded",
    )
    replaceOnce(
        gcongestionRs,
        "            &mut self.recovery_stats,\n        );\n\n        self.pto_count = 0;\n        self.lost_count += lost_packets;\n",
        "            &mut self.recovery_stats,\n        );\n\n$guarded        self.lost_count += lost_packets;\n",
    )
    logger.lifecycle("Patched quiche source: a client keeps its PTO backoff on an acknowledgement until the server validated its address")
}

/**
 * Make a client's Handshake PTO probe also re-send its oldest unacknowledged 1-RTT data while the
 * handshake is unconfirmed, coalesced behind the Handshake packet.
 *
 * **Why.** A server discards its Handshake keys once its handshake completes, so a client whose Finished
 * arrived but whose 1-RTT request and the server's HANDSHAKE_DONE were lost probes in a space the server
 * can no longer read, and an unconfirmed client arms no Application Data PTO (RFC 9002 §6.2.1,
 * [patchQuichePtoWaitsForConfirmation]): the request waited for the server's own PTO to bring
 * HANDSHAKE_DONE. RFC 9002 §6.2.4 names this case: a sender SHOULD also send ack-eliciting packets from
 * the other spaces with data in flight, "when the client has both Handshake and Application Data in
 * flight because the peer might only have receive keys for one of the two." quic-interop-runner
 * `handshakeloss` with our client against s2n-quic, quinn and rama (runs 43559668153, 43556869462,
 * 43569919260): the server confirmed, HANDSHAKE_DONE was lost, the client sent eight Handshake-only probes
 * over 19 s, and the read deadline or idle timeout fired. Reproduced by
 * `QuichePatchHandshakeTests.aHandshakeProbeCarriesTheRequestTheConfirmedServerNeverGot`.
 *
 * The edits: `RecoveryOps` gains `socket_requeue_oldest_unacked_data`, which queues the frames of the
 * space's oldest packet carrying data that is neither acknowledged nor lost, unless frames are already
 * queued there; `on_timeout` calls it for the Application space of every path probing the Handshake space
 * of an unconfirmed client holding 1-RTT keys. The frames go out as ordinary data, under congestion control.
 *
 * Chosen over RFC 9001 §4.1.2 (confirming on an acknowledged 1-RTT packet): that needs a 1-RTT
 * acknowledgement to arrive, and in these captures nothing 1-RTT reached the server to be acknowledged.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheHandshakeProbeCarriesAppData(sourceDir: File) {
    val marker = "socket-handshake-probe-carries-app-data"
    val recoveryRs = sourceDir.resolve("quiche/src/recovery/mod.rs")
    val legacyRs = sourceDir.resolve("quiche/src/recovery/congestion/recovery.rs")
    val gcongestionRs = sourceDir.resolve("quiche/src/recovery/gcongestion/recovery.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (listOf(recoveryRs, legacyRs, gcongestionRs, libRs).any { !it.exists() }) return
    if (libRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche " +
                    "bump moved it. Re-fit patchQuicheHandshakeProbeCarriesAppData, or delete it if quiche's " +
                    "Handshake PTO probes now carry the client's unacknowledged 1-RTT data. Either way keep " +
                    "QuichePatchHandshakeTests.aHandshakeProbeCarriesTheRequestTheConfirmedServerNeverGot.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val traitAnchor = "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool;\n"
    replaceOnce(
        recoveryRs,
        traitAnchor,
        traitAnchor +
            "\n    // $marker: queue the frames of the oldest packet in [epoch] carrying data that is\n" +
            "    // neither acknowledged nor lost, unless frames are already queued there.\n" +
            "    fn socket_requeue_oldest_unacked_data(&mut self, epoch: packet::Epoch);\n",
    )
    val legacyAnchor = "    fn has_lost_frames(&self, epoch: Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n"
    replaceOnce(
        legacyRs,
        legacyAnchor,
        legacyAnchor +
            """
            |
            |    // $marker
            |    fn socket_requeue_oldest_unacked_data(&mut self, epoch: Epoch) {
            |        let e = &mut self.epochs[epoch];
            |        if e.has_lost_frames() {
            |            return;
            |        }
            |        if let Some(p) = e.sent_packets.iter().find(|p| {
            |            p.has_data && p.time_acked.is_none() && p.time_lost.is_none()
            |        }) {
            |            e.lost_frames_pto.extend_from_slice(&p.frames);
            |        }
            |    }
            |
            """.trimMargin(),
    )
    val gcongestionAnchor =
        "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n"
    replaceOnce(
        gcongestionRs,
        gcongestionAnchor,
        gcongestionAnchor +
            """
            |
            |    // $marker
            |    fn socket_requeue_oldest_unacked_data(&mut self, epoch: packet::Epoch) {
            |        let e = &mut self.epochs[epoch];
            |        if e.has_lost_frames() {
            |            return;
            |        }
            |        let oldest = e.sent_packets.iter().find_map(|p| match &p.status {
            |            SentStatus::Sent { has_data: true, frames, .. } => Some(frames.clone()),
            |            _ => None,
            |        });
            |        if let Some(frames) = oldest {
            |            e.lost_frames_pto.extend(frames);
            |        }
            |    }
            |
            """.trimMargin(),
    )
    val timeoutAnchor = "        // Notify timeout events to the application.\n        self.paths.notify_failed_validations();\n"
    replaceOnce(
        libRs,
        timeoutAnchor,
        """
        |        // $marker: a client's Handshake probe also re-sends its oldest
        |        // unacknowledged 1-RTT data, which a confirmed server can read (RFC 9002 §6.2.4).
        |        if !self.is_server &&
        |            !self.handshake_confirmed &&
        |            self.crypto_ctx[packet::Epoch::Application].has_keys()
        |        {
        |            for (_, p) in self.paths.iter_mut() {
        |                if p.recovery.loss_probes(packet::Epoch::Handshake) > 0 {
        |                    p.recovery
        |                        .socket_requeue_oldest_unacked_data(packet::Epoch::Application);
        |                }
        |            }
        |        }
        |
        |
        """.trimMargin() + timeoutAnchor,
    )
    logger.lifecycle("Patched quiche source: a client's Handshake probe carries its unacknowledged 1-RTT data")
}

/**
 * Send the 1-RTT data that [patchQuicheHandshakeProbeCarriesAppData] queues on a client's Handshake PTO in both
 * layouts: coalesced behind the Handshake probe, then again in a datagram of its own.
 *
 * **Why two.** The peer of an unconfirmed client is in one of two states, and the client cannot tell which:
 *  - It has not received the Finished (an amplification-limited server). The 1-RTT copy is of no use to it; the
 *    Handshake probe is the datagram that matters, and the 1-RTT copy beside it costs nothing. Sent alone, the
 *    probe is one datagram of a network that may drop every datagram of a given shape (quic-interop-runner
 *    `handshakeloss`, our client against rama, run 48706083112: every Handshake-only probe was dropped, the
 *    request's copy alone arrived, the client idled out).
 *  - It has confirmed its handshake and dropped its Handshake keys. It cannot decrypt the Handshake packet, and
 *    RFC 9000 §12.2 lets a receiver drop the rest of a datagram once one packet in it fails to process: stock
 *    quiche logs "dropped invalid packet" and discards the whole datagram, request included (`handshakeloss`,
 *    our client against the quiche server, run 43612995827). Only the copy in a datagram of its own reaches it.
 * RFC 9002 §6.2.4 has the probe coalesce other spaces' in-flight data, Handshake first and 1-RTT last (RFC 9000
 * §12.2), and allows two datagrams per PTO. [patchQuicheCloseBeforeConfirmationAlsoInOneRtt] sends its 1-RTT
 * CONNECTION_CLOSE copy alone for the second state's reason. Reproduced by
 * `QuichePatchHandshakeTests.aHandshakeProbeCarriesTheRequestTheConfirmedServerNeverGot` and
 * `aHandshakeProbeCoalescedWithTheRequestReachesAServerThatNeverGotTheFinished`.
 *
 * The edit: `send_on_path` notes that a datagram's Handshake packet is the unconfirmed client's probe for queued
 * Application Data (the stock loop already ends the datagram after a probe of its own space), lets the 1-RTT
 * packet coalesce behind it, and queues the oldest unacknowledged 1-RTT data again once the datagram is built, so
 * the next `send` call writes it alone. A datagram that is not that probe is built as before.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheProbeAppDataInItsOwnDatagram(sourceDir: File) {
    val marker = "socket-probe-app-data-both-layouts"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val loopAnchor =
        "        // Generate coalesced packets.\n        while left > 0 {\n            let (ty, written) = match self.send_single(\n"
    val noteAnchor = "            if self.socket_close_short_due() {\n                break;\n            }\n\n            match ty {\n"
    val doneAnchor = "        if done == 0 {\n            self.last_tx_data = self.tx_data;\n"
    val anchors =
        listOf(
            "coalescing loop" to loopAnchor,
            "close-before-confirmation break" to noteAnchor,
            "empty-datagram return" to doneAnchor,
        )
    for ((name, anchor) in anchors) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: the $name in send_on_path was not found exactly once in quiche's lib.rs — a quiche bump or " +
                    "a change to patchQuicheCloseBeforeConfirmationAlsoInOneRtt moved it. Re-fit " +
                    "patchQuicheProbeAppDataInItsOwnDatagram and re-verify with " +
                    "QuichePatchHandshakeTests.aHandshakeProbeCarriesTheRequestTheConfirmedServerNeverGot.",
            )
        }
    }
    libRs.writeText(
        text
            .replace(
                loopAnchor,
                "        // $marker: an unconfirmed client's Handshake probe leaves the 1-RTT data queued beside it in\n" +
                    "        // two layouts, coalesced behind the probe and then alone; see the patch's comment.\n" +
                    "        let mut socket_probe_app_data = false;\n\n" +
                    "        // Generate coalesced packets.\n        while left > 0 {\n" +
                    "            let socket_handshake_probe = !self.is_server &&\n" +
                    "                !self.handshake_confirmed &&\n" +
                    "                self.paths\n" +
                    "                    .get(send_pid)?\n" +
                    "                    .recovery\n" +
                    "                    .loss_probes(packet::Epoch::Handshake) >\n" +
                    "                    0 &&\n" +
                    "                self.paths\n" +
                    "                    .get(send_pid)?\n" +
                    "                    .recovery\n" +
                    "                    .has_lost_frames(packet::Epoch::Application);\n\n" +
                    "            let (ty, written) = match self.send_single(\n",
            ).replace(
                noteAnchor,
                "            if self.socket_close_short_due() {\n                break;\n            }\n\n" +
                    "            if ty == Type::Handshake && socket_handshake_probe {\n" +
                    "                socket_probe_app_data = true;\n            }\n\n" +
                    "            match ty {\n",
            ).replace(
                doneAnchor,
                "        if socket_probe_app_data && !self.handshake_confirmed {\n" +
                    "            self.paths\n" +
                    "                .get_mut(send_pid)?\n" +
                    "                .recovery\n" +
                    "                .socket_requeue_oldest_unacked_data(packet::Epoch::Application);\n" +
                    "        }\n\n" +
                    doneAnchor,
            ),
    )
    logger.lifecycle("Patched quiche source: a client's Handshake probe leaves its 1-RTT data coalesced and again alone")
}

/**
 * Export `quiche_conn_probe_now`: the application knows the path is usable again after an outage (a network came
 * back), so quiche sends what a PTO would send, now: up to two probe packets carrying the frames of the oldest
 * unacknowledged packets, or a PING when nothing is in flight. Without it the only lever is
 * `quiche_conn_send_ack_eliciting`, whose PING is held by the congestion window: the PTO probes sent into the outage
 * count as bytes in flight, so after a few seconds' outage the window is full and nothing leaves until the next
 * backed-off PTO, a second or more later (`RehomeConditionTests`). Even when the PING leaves, the data lost in the
 * outage is resent only once its acknowledgement arrives, a round trip late (`WalkConditionReplayTests`).
 *
 * RFC 9002 §6.2.4: probe packets MUST NOT be blocked by the congestion controller, and are at most two; this sends
 * exactly that, early, on the application's evidence instead of the timer's. With no packet number space allowed to
 * probe (an unconfirmed client whose only data in flight is 1-RTT) it sets no probes. It neither counts a PTO nor
 * declares any packet lost, so the congestion controller and the PTO backoff are untouched; the probes'
 * acknowledgements then drive ordinary loss detection for the rest. Both recovery implementations (`congestion` and
 * `gcongestion`).
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream that exports
 * the same throws, telling you to delete this patch.
 */
fun patchQuicheProbeNowFfi(sourceDir: File) {
    val marker = "socket-probe-now"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    if (!ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("quiche_conn_probe_now")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_probe_now — upstream added it. DELETE " +
                "patchQuicheProbeNowFfi and its call site, and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun insertBefore(
        file: File,
        anchor: String,
        insert: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim()}` not found exactly once in ${file.relativeTo(src)} — a quiche bump moved " +
                    "it. Re-fit patchQuicheProbeNowFfi and re-verify with RehomeConditionTests.",
            )
        }
        file.writeText(text.replace(anchor, insert + anchor))
    }

    val timeoutDecl = "    fn on_loss_detection_timeout(\n"
    insertBefore(
        src.resolve("recovery/mod.rs"),
        timeoutDecl,
        """
        |    // $marker: sends up to two probes now, as a PTO would, without counting one.
        |    fn socket_probe_now(&mut self, handshake_status: HandshakeStatus, now: Instant);
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        src.resolve("recovery/congestion/recovery.rs"),
        timeoutDecl,
        """
        |    // $marker: the PTO's probes, sent now: no PTO counted, no packet declared lost.
        |    fn socket_probe_now(&mut self, handshake_status: HandshakeStatus, now: Instant) {
        |        if self.bytes_in_flight.get() == 0 {
        |            return;
        |        }
        |        // No space may probe while the Application Data space waits for confirmation (RFC 9002 §6.2.1).
        |        let e = match self.pto_time_and_space(handshake_status, now) {
        |            (Some(_), e) => e,
        |            (None, _) => return,
        |        };
        |        let epoch = &mut self.epochs[e];
        |        epoch.loss_probes = MAX_PTO_PROBES_COUNT;
        |        if !epoch.lost_frames_pto.is_empty() {
        |            return;
        |        }
        |        let unacked_iter = epoch
        |            .sent_packets
        |            .iter()
        |            .filter(|p| p.has_data && p.time_acked.is_none() && p.time_lost.is_none())
        |            .take(MAX_PTO_PROBES_COUNT);
        |        for unacked in unacked_iter {
        |            epoch.lost_frames_pto.extend_from_slice(&unacked.frames);
        |        }
        |    }
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        src.resolve("recovery/gcongestion/recovery.rs"),
        timeoutDecl,
        """
        |    // $marker: the PTO's probes, sent now: no PTO counted, no packet declared lost.
        |    fn socket_probe_now(&mut self, handshake_status: HandshakeStatus, now: Instant) {
        |        if self.bytes_in_flight.get() == 0 {
        |            return;
        |        }
        |        // No space may probe while the Application Data space waits for confirmation (RFC 9002 §6.2.1).
        |        let e = match self.pto_time_and_space(handshake_status, now) {
        |            (Some(_), e) => e,
        |            (None, _) => return,
        |        };
        |        let epoch = &mut self.epochs[e];
        |        epoch.loss_probes = MAX_PTO_PROBES_COUNT;
        |        if !epoch.lost_frames_pto.is_empty() {
        |            return;
        |        }
        |        let unacked_frames = epoch
        |            .sent_packets
        |            .iter()
        |            .filter_map(|p| {
        |                if let SentStatus::Sent {
        |                    has_data: true,
        |                    frames,
        |                    ..
        |                } = &p.status
        |                {
        |                    Some(frames)
        |                } else {
        |                    None
        |                }
        |            })
        |            .take(MAX_PTO_PROBES_COUNT)
        |            .flatten()
        |            .filter(|f| !matches!(f, frame::Frame::DatagramHeader { .. }));
        |        epoch.lost_frames_pto.extend(unacked_frames.cloned());
        |    }
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        src.resolve("lib.rs"),
        "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n",
        """
        |    /// $marker: the path is usable again after an outage the application knows of. Sends what a PTO
        |    /// would, now: up to two probes with the oldest unacknowledged data, or a PING.
        |    pub fn socket_probe_now(&mut self) -> Result<()> {
        |        if self.is_closed() || self.is_draining() {
        |            return Ok(());
        |        }
        |        let handshake_status = self.handshake_status();
        |        let now = crate::now();
        |        let path = self.paths.get_active_mut()?;
        |        path.recovery.socket_probe_now(handshake_status, now);
        |        path.needs_ack_eliciting = true;
        |        Ok(())
        |    }
        |
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: the path is usable again; send the PTO's probes now.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_probe_now(conn: &mut Connection) -> ssize_t {
            |    match conn.socket_probe_now() {
            |        Ok(()) => 0,
            |        Err(e) => e.to_c(),
            |    }
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_probe_now FFI export")
}

/**
 * Export `quiche_config_set_initial_rtt`, `quiche_conn_set_handshake_pto_ceiling` and
 * `quiche_conn_handshake_pto_ceiling_held`: the RTT quiche assumes before its first sample, a ceiling on the PTO
 * interval that grows with each PTO expiry, and whether the active path still holds it.
 *
 * `Config::set_initial_rtt` exists in Rust and has no C function. The ceiling is new. The caller gives its rule (a first
 * ceiling, a growth factor per PTO expiry, a maximum); each path's recovery holds it (`SocketPtoCeiling`): `Unset`,
 * `Held { rule, ceiling }`, or `Released` once the path takes an RTT sample in the application space with the
 * handshake confirmed (the `completed` flag of `HandshakeStatus`, which [patchQuichePtoWaitsForConfirmation] makes
 * mean confirmed). While held, the recovery takes the smaller of its own backed-off PTO and the ceiling in every
 * packet number space, so an estimate inflated by a handshake-era sample (the peer's handshake computation, or its own
 * PTO delaying its ACK) is not held to multi-second retransmit gaps before a sample of the connection proper replaces
 * it. Each PTO expiry grows the ceiling by the rule's factor, up to its maximum; discarding a packet number space's
 * keys starts it again from the first ceiling, as [patchQuichePtoBackoffResetsOnKeyDiscard] does the backoff (applied
 * before this patch, whose reset it anchors on). A released recovery ignores later rules. Setting a rule re-arms each
 * path's loss-detection timer. A first ceiling of zero across the C seam removes a ceiling not yet released.
 *
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream that exports
 * either function throws, telling you to delete this patch.
 */
fun patchQuicheHandshakePtoCeiling(sourceDir: File) {
    val marker = "socket-handshake-pto-ceiling-v3"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    if (!ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("quiche_config_set_initial_rtt") || ffiRs.readText().contains("pto_ceiling")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_config_set_initial_rtt or a PTO ceiling — upstream added " +
                "it. DELETE patchQuicheHandshakePtoCeiling and its call site, and check the upstream signature against " +
                "libs/quiche/include/quiche.h.",
        )
    }

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.relativeTo(src)} — a " +
                    "quiche bump moved it. Re-fit patchQuicheHandshakePtoCeiling and re-verify with " +
                    "HandshakePtoCeilingQuicheTests.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val traitDecl = "#[enum_dispatch::enum_dispatch]\n/// Api for the Recovery implementation\npub trait RecoveryOps {\n"
    replaceOnce(
        src.resolve("recovery/mod.rs"),
        traitDecl,
        """
        |// $marker: how a path's ceiling on its PTO interval starts, grows per PTO expiry, and stops growing.
        |#[derive(Clone, Copy, Debug, PartialEq, Eq)]
        |pub struct SocketPtoRule {
        |    first: Duration,
        |    growth: u32,
        |    max: Duration,
        |}
        |
        |impl SocketPtoRule {
        |    pub fn new(first: Duration, growth: u32, max: Duration) -> Self {
        |        SocketPtoRule { first, growth: growth.max(1), max: max.max(first) }
        |    }
        |}
        |
        |// $marker: a path's ceiling on its PTO interval, held until its first RTT sample in the application space
        |// with the handshake confirmed.
        |#[derive(Clone, Copy, Debug, PartialEq, Eq)]
        |pub(crate) enum SocketPtoCeiling {
        |    Unset,
        |    Held { rule: SocketPtoRule, ceiling: Duration },
        |    Released,
        |}
        |
        |impl SocketPtoCeiling {
        |    // A released ceiling stays released; otherwise the caller's rule from its first ceiling, or none.
        |    pub(crate) fn set(self, rule: Option<SocketPtoRule>) -> Self {
        |        match (self, rule) {
        |            (SocketPtoCeiling::Released, _) => SocketPtoCeiling::Released,
        |            (_, Some(rule)) => SocketPtoCeiling::Held { rule, ceiling: rule.first },
        |            (_, None) => SocketPtoCeiling::Unset,
        |        }
        |    }
        |
        |    // A PTO expired: the ceiling grows by the rule's factor, up to its maximum.
        |    pub(crate) fn grown(self) -> Self {
        |        match self {
        |            SocketPtoCeiling::Held { rule, ceiling } => SocketPtoCeiling::Held {
        |                rule,
        |                ceiling: ceiling
        |                    .checked_mul(rule.growth)
        |                    .map_or(rule.max, |c| std::cmp::min(c, rule.max)),
        |            },
        |            other => other,
        |        }
        |    }
        |
        |    // A packet number space's keys were discarded: the ceiling starts again from the rule's first.
        |    pub(crate) fn restarted(self) -> Self {
        |        match self {
        |            SocketPtoCeiling::Held { rule, .. } => SocketPtoCeiling::Held { rule, ceiling: rule.first },
        |            other => other,
        |        }
        |    }
        |
        |    pub(crate) fn clamp(self, duration: Duration) -> Duration {
        |        match self {
        |            SocketPtoCeiling::Held { ceiling, .. } => std::cmp::min(duration, ceiling),
        |            SocketPtoCeiling::Unset | SocketPtoCeiling::Released => duration,
        |        }
        |    }
        |}
        |
        |
        """.trimMargin() + traitDecl,
    )
    val timeoutDecl = "    fn on_loss_detection_timeout(\n"
    replaceOnce(
        src.resolve("recovery/mod.rs"),
        timeoutDecl,
        """
        |    // $marker: bounds the PTO interval by the rule's ceiling until released; re-arms the timer.
        |    fn socket_set_pto_ceiling(
        |        &mut self, rule: Option<SocketPtoRule>, handshake_status: HandshakeStatus,
        |        now: Instant,
        |    );
        |
        |    // $marker
        |    fn socket_pto_ceiling_held(&self) -> bool;
        |
        |
        """.trimMargin() + timeoutDecl,
    )
    val backoff = "        let mut duration = self.pto() * 2_u32.saturating_pow(self.pto_count);\n"
    val clamp =
        """
        |        // $marker: never wait longer than a held ceiling.
        |        duration = self.socket_pto_ceiling.clamp(duration);
        |
        """.trimMargin()
    val setter =
        """
        |    // $marker
        |    fn socket_set_pto_ceiling(
        |        &mut self, rule: Option<crate::recovery::SocketPtoRule>,
        |        handshake_status: HandshakeStatus, now: Instant,
        |    ) {
        |        self.socket_pto_ceiling = self.socket_pto_ceiling.set(rule);
        |        self.set_loss_detection_timer(handshake_status, now);
        |    }
        |
        |    // $marker
        |    fn socket_pto_ceiling_held(&self) -> bool {
        |        matches!(self.socket_pto_ceiling, crate::recovery::SocketPtoCeiling::Held { .. })
        |    }
        |
        |
        """.trimMargin()
    val sampled =
        "                Duration::from_micros(ack_delay),\n                now,\n" +
            "                handshake_status.completed,\n            );\n"
    val release =
        """
        |            // $marker: the first sample in the application space after confirmation releases the ceiling.
        |            if epoch == crate::packet::Epoch::Application && handshake_status.completed {
        |                self.socket_pto_ceiling = crate::recovery::SocketPtoCeiling::Released;
        |            }
        |
        """.trimMargin()
    val expiry = "        self.pto_count += 1;\n"
    val growth =
        "\n        // $marker: each PTO expiry grows the ceiling.\n" +
            "        self.socket_pto_ceiling = self.socket_pto_ceiling.grown();\n"
    val discard = "        // socket-pto-backoff-resets-on-key-discard: RFC 9002 §6.2.1 and A.10.\n        self.pto_count = 0;\n"
    val restart =
        "        // $marker: and the ceiling starts again from its first.\n" +
            "        self.socket_pto_ceiling = self.socket_pto_ceiling.restarted();\n"
    for (impl in listOf("recovery/congestion/recovery.rs", "recovery/gcongestion/recovery.rs")) {
        val file = src.resolve(impl)
        replaceOnce(
            file,
            "    pto_count: u32,\n",
            "    pto_count: u32,\n\n    // $marker\n    socket_pto_ceiling: crate::recovery::SocketPtoCeiling,\n",
        )
        replaceOnce(
            file,
            "            pto_count: 0,\n",
            "            pto_count: 0,\n\n            socket_pto_ceiling: crate::recovery::SocketPtoCeiling::Unset,\n",
        )
        replaceOnce(file, backoff, backoff + "\n" + clamp)
        replaceOnce(file, timeoutDecl, setter + timeoutDecl)
        replaceOnce(file, sampled, sampled + release)
        replaceOnce(file, expiry, expiry + growth)
        replaceOnce(file, discard, discard + restart)
    }
    replaceOnce(
        src.resolve("lib.rs"),
        "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n",
        """
        |    /// $marker: the rule of a ceiling on the PTO interval of every path until it is released, or none.
        |    pub fn socket_set_handshake_pto_ceiling(
        |        &mut self, rule: Option<crate::recovery::SocketPtoRule>,
        |    ) {
        |        let handshake_status = self.handshake_status();
        |        let now = crate::now();
        |        for (_, p) in self.paths.iter_mut() {
        |            p.recovery.socket_set_pto_ceiling(rule, handshake_status, now);
        |        }
        |    }
        |
        |    /// $marker: whether the active path's recovery holds a ceiling.
        |    pub fn socket_handshake_pto_ceiling_held(&self) -> bool {
        |        self.paths
        |            .get_active()
        |            .map(|p| p.recovery.socket_pto_ceiling_held())
        |            .unwrap_or(false)
        |    }
        |
        |    pub fn send_ack_eliciting(&mut self) -> Result<()> {
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: the RTT assumed before the first sample, in nanoseconds.
            |#[no_mangle]
            |pub extern "C" fn quiche_config_set_initial_rtt(config: &mut Config, v: u64) {
            |    config.set_initial_rtt(std::time::Duration::from_nanos(v));
            |}
            |
            |// $marker: the longest PTO interval until released, from `first` nanoseconds, times `growth` per PTO
            |// expiry up to `max` nanoseconds; a `first` of 0 removes one not yet released.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_set_handshake_pto_ceiling(
            |    conn: &mut Connection, first: u64, growth: u32, max: u64,
            |) {
            |    let rule = if first == 0 {
            |        None
            |    } else {
            |        Some(crate::recovery::SocketPtoRule::new(
            |            std::time::Duration::from_nanos(first),
            |            growth,
            |            std::time::Duration::from_nanos(max),
            |        ))
            |    };
            |    conn.socket_set_handshake_pto_ceiling(rule);
            |}
            |
            |// $marker: whether the active path still holds a ceiling.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_handshake_pto_ceiling_held(conn: &Connection) -> bool {
            |    conn.socket_handshake_pto_ceiling_held()
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle(
        "Patched quiche source: quiche_config_set_initial_rtt, quiche_conn_set_handshake_pto_ceiling and " +
            "quiche_conn_handshake_pto_ceiling_held FFI exports",
    )
}

/**
 * A client confirms its handshake when the peer acknowledges a packet it sent with 1-RTT keys (RFC 9001 §4.1.2),
 * exactly as HANDSHAKE_DONE confirms it, and a PTO that finds no packet number space allowed to probe counts nothing.
 *
 * **Why.** [patchQuichePtoWaitsForConfirmation] holds a client's Application Data PTO until confirmation, which was
 * HANDSHAKE_DONE alone. A peer that acknowledges the Finished in the Handshake space empties that space, and with its
 * HANDSHAKE_DONE lost no space was left to probe. `send_single` built its own `HandshakeStatus` from
 * `handshake_completed`, so each 1-RTT send still armed an Application PTO; when it fired, the recovery read
 * `handshake_status()`, found no space, and probed Initial, whose keys are gone: a PTO counted, nothing sent, the timer
 * cleared, and the client silent until its idle timeout (quic-interop-runner `handshakeloss`, our client against
 * xquic). Reproduced by `OneRttAckConfirmsTests`.
 *
 * The edits:
 *  - a connection records the first packet number it sends in a short header (`SocketFirstOneRtt`). An
 *    Application-space ACK whose largest acknowledged packet is at or past it acknowledges a 1-RTT packet, not only
 *    0-RTT ones, and confirms an unconfirmed client: `handshake_confirmed`, and the Handshake keys dropped, which
 *    re-arms the timers with the Application Data PTO.
 *  - `send_single` passes `handshake_status()` to recovery, so no send arms the Application Data PTO before
 *    confirmation (RFC 9002 §6.2.1).
 *  - `on_loss_detection_timeout`, in both recovery implementations, re-arms and returns without counting a PTO or
 *    setting probes when `pto_time_and_space` finds no space; [patchQuicheProbeNowFfi]'s `socket_probe_now` returns.
 *
 * A 1-RTT acknowledgement proves the server has the client's Finished: a server does not process 1-RTT packets before
 * its handshake completes (RFC 9001 §5.7), and completing confirms it.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheOneRttAckConfirms(sourceDir: File) {
    val marker = "socket-one-rtt-ack-confirms"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    val legacyRs = src.resolve("recovery/congestion/recovery.rs")
    val gcongestionRs = src.resolve("recovery/gcongestion/recovery.rs")
    if (listOf(libRs, legacyRs, gcongestionRs).any { !it.exists() }) return
    if (libRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.relativeTo(src)} — a " +
                    "quiche bump moved it, or upstream now confirms a client's handshake on a 1-RTT acknowledgement. " +
                    "Re-fit or delete patchQuicheOneRttAckConfirms, and keep OneRttAckConfirmsTests.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    val connectionDecl = "/// A QUIC connection.\npub struct Connection<F = DefaultBufFactory>\n"
    replaceOnce(
        libRs,
        connectionDecl,
        """
        |// $marker: the first packet number a connection sent in a short header.
        |#[derive(Clone, Copy, Debug, PartialEq, Eq)]
        |enum SocketFirstOneRtt {
        |    NotSent,
        |    Sent(u64),
        |}
        |
        |impl SocketFirstOneRtt {
        |    fn on_sent(self, pn: u64) -> Self {
        |        match self {
        |            SocketFirstOneRtt::NotSent => SocketFirstOneRtt::Sent(pn),
        |            sent => sent,
        |        }
        |    }
        |
        |    // Whether an Application-space ACK up to `largest_acked` acknowledges a 1-RTT packet, not only 0-RTT ones.
        |    fn acked_by(self, largest_acked: u64) -> bool {
        |        match self {
        |            SocketFirstOneRtt::NotSent => false,
        |            SocketFirstOneRtt::Sent(first) => largest_acked >= first,
        |        }
        |    }
        |}
        |
        |
        """.trimMargin() + connectionDecl,
    )
    val field = "    /// Whether the connection handshake has been completed.\n    handshake_completed: bool,\n"
    replaceOnce(libRs, field, field + "\n    // $marker\n    socket_first_one_rtt: SocketFirstOneRtt,\n")
    val init = "            handshake_completed: false,\n"
    replaceOnce(libRs, init, init + "\n            socket_first_one_rtt: SocketFirstOneRtt::NotSent,\n")
    replaceOnce(
        libRs,
        """
        |        self.next_pkt_num += 1;
        |
        |        let handshake_status = recovery::HandshakeStatus {
        |            has_handshake_keys: self.crypto_ctx[packet::Epoch::Handshake]
        |                .has_keys(),
        |            peer_verified_address: self.peer_verified_initial_address,
        |            completed: self.handshake_completed,
        |        };
        |
        """.trimMargin(),
        """
        |        self.next_pkt_num += 1;
        |
        |        // $marker
        |        if pkt_type == Type::Short {
        |            self.socket_first_one_rtt = self.socket_first_one_rtt.on_sent(pn);
        |        }
        |
        |        // $marker: the status every other recovery call reads, so no send arms the
        |        // Application Data PTO before confirmation (RFC 9002 §6.2.1).
        |        let handshake_status = self.handshake_status();
        |
        """.trimMargin(),
    )
    val ackEnd =
        """
        |                    self.lost_count += lost_packets;
        |                    self.lost_bytes += lost_bytes as u64;
        |                    self.acked_bytes += acked_bytes as u64;
        |                    self.spurious_lost_count += spurious_losses;
        |                }
        |
        """.trimMargin()
    replaceOnce(
        libRs,
        ackEnd + "            },\n",
        ackEnd +
            """
            |
            |                // $marker: an acknowledged 1-RTT packet confirms a client's handshake
            |                // (RFC 9001 §4.1.2), as HANDSHAKE_DONE does.
            |                if !self.is_server &&
            |                    !self.handshake_confirmed &&
            |                    epoch == packet::Epoch::Application &&
            |                    self.socket_first_one_rtt.acked_by(largest_acked)
            |                {
            |                    self.peer_verified_initial_address = true;
            |                    self.handshake_confirmed = true;
            |                    self.drop_epoch_state(packet::Epoch::Handshake, now);
            |                }
            |            },
            |
            """.trimMargin(),
    )
    val probeSpace = "            let (_, e) = self.pto_time_and_space(handshake_status, now);\n\n            e\n"
    val noSpace =
        """
        |            // $marker: no space may probe (the Application Data space waits for
        |            // confirmation, RFC 9002 §6.2.1): no PTO is counted and no probe is set.
        |            match self.pto_time_and_space(handshake_status, now) {
        |                (Some(_), e) => e,
        |                (None, _) => {
        |                    self.set_loss_detection_timer(handshake_status, now);
        |                    return OnLossDetectionTimeoutOutcome {
        |                        lost_packets: 0,
        |                        lost_bytes: 0,
        |                    };
        |                },
        |            }
        |
        """.trimMargin()
    replaceOnce(legacyRs, probeSpace, noSpace)
    replaceOnce(gcongestionRs, probeSpace, noSpace)
    logger.lifecycle("Patched quiche source: an acknowledged 1-RTT packet confirms a client's handshake")
}

/**
 * Export `quiche_conn_requeue_path`: every frame a path still owes the peer (in packets neither acknowledged nor
 * declared lost, and lost frames not yet resent) is queued for retransmission on the active path, now.
 *
 * A client that migrates because its local address went away has nothing left on the old path: its socket is closed.
 * quiche declares the old path's packets lost only by its own rules, by time against the largest acknowledged packet
 * when the active path changes, and by the first acknowledgement of a later packet afterwards: what the old path sent
 * after its last acknowledgement waits a round trip on the new path before it is resent. This hands it to the new path
 * at once. PING, PATH_CHALLENGE and PATH_RESPONSE stay behind, as in [patchQuicheEvictedPathFramesRequeued], whose
 * recovery methods this uses; the old path's packets stay counted in its own recovery, which no longer sends.
 *
 * Returns the number of frames moved, or a negative quiche error: `InvalidState` for the active path or no path at
 * the 4-tuple. Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports the same throws.
 */
fun patchQuicheRequeuePathFfi(sourceDir: File) {
    val marker = "socket-requeue-path"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    val libRs = src.resolve("lib.rs")
    if (!ffiRs.exists() || !libRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("quiche_conn_requeue_path")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_requeue_path. DELETE patchQuicheRequeuePathFfi and " +
                "its call site, and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }
    val anchor = "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n"
    val text = libRs.readText()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `${anchor.trim()}` not found exactly once in lib.rs: a quiche bump moved it. Re-fit " +
                "patchQuicheRequeuePathFfi and re-verify with MigrationConditionTests.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |    /// $marker: the path at `local`/`peer` will carry nothing more; what it still owes
            |    /// the peer is resent from the active path. Returns how many frames moved.
            |    pub fn socket_requeue_path(
            |        &mut self, local: SocketAddr, peer: SocketAddr,
            |    ) -> Result<usize> {
            |        let pid = self
            |            .paths
            |            .path_id_from_addrs(&(local, peer))
            |            .ok_or(Error::InvalidState)?;
            |        let active = self.paths.get_active_path_id()?;
            |        if pid == active {
            |            return Err(Error::InvalidState);
            |        }
            |        let mut moved = 0;
            |        for &epoch in packet::Epoch::epochs(
            |            packet::Epoch::Initial..=packet::Epoch::Application,
            |        ) {
            |            let frames: Vec<frame::Frame> = self
            |                .paths
            |                .get_mut(pid)?
            |                .recovery
            |                .socket_take_outstanding_frames(epoch)
            |                .into_iter()
            |                .filter(|f| {
            |                    !matches!(
            |                        f,
            |                        frame::Frame::Ping { .. } |
            |                            frame::Frame::PathChallenge { .. } |
            |                            frame::Frame::PathResponse { .. }
            |                    )
            |                })
            |                .collect();
            |            moved += frames.len();
            |            self.paths
            |                .get_mut(active)?
            |                .recovery
            |                .socket_requeue_lost_frames(epoch, frames);
            |        }
            |        Ok(moved)
            |    }
            |
            |
            """.trimMargin() + anchor,
        ),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: the path at local/peer carries nothing more; resend what it owes from the active path.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_requeue_path(
            |    conn: &mut Connection, local: &sockaddr, local_len: socklen_t,
            |    peer: &sockaddr, peer_len: socklen_t,
            |) -> ssize_t {
            |    let local = std_addr_from_c(local, local_len);
            |    let peer = std_addr_from_c(peer, peer_len);
            |    match conn.socket_requeue_path(local, peer) {
            |        Ok(moved) => moved as ssize_t,
            |        Err(e) => e.to_c(),
            |    }
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_requeue_path FFI export")
}

/**
 * Export `quiche_conn_retire_path_dcid`: retire the destination id quiche links to the path at a local/peer address
 * pair now, whichever that is (RFC 9000 §5.1.2: "Endpoints SHOULD retire connection IDs when they are no longer
 * actively using either the local or destination address for which the connection ID was used").
 *
 * **Why.** A peer's Retire Prior To retires ids a path uses, and quiche moves that path onto a spare the application is
 * never told of. msquic does it at the handshake and after every move of its peer (interop run 47571001464), so the id a
 * client knew its carrying path by was always gone by the time it left the path: retiring it was refused, the left path
 * kept the spare quiche had given it, and after three moves no spare was left (`NoSpareConnectionId`). Asking quiche to
 * retire what the path holds leaves nothing to fall out of step. Reproduced by `CoreMovesPeerRetiresVirtualTests`.
 *
 * Returns 0, `QUICHE_ERR_DONE` when the path holds no id, or a negative quiche error (`QUICHE_ERR_INVALID_STATE` for no
 * path at the pair). Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream
 * that exports the same throws.
 */
fun patchQuicheRetirePathDcidFfi(sourceDir: File) {
    val marker = "socket-retire-path-dcid"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    val libRs = src.resolve("lib.rs")
    if (!ffiRs.exists() || !libRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("quiche_conn_retire_path_dcid")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_retire_path_dcid. DELETE patchQuicheRetirePathDcidFfi " +
                "and its call site, and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }
    val anchor = "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n"
    val text = libRs.readText()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `${anchor.trim()}` not found exactly once in lib.rs: a quiche bump moved it. Re-fit " +
                "patchQuicheRetirePathDcidFfi and re-verify with CoreMovesPeerRetiresVirtualTests.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |    /// $marker: retires the destination id the path at `local`/`peer` uses now; a peer's
            |    /// Retire Prior To may have moved the path onto another since it was made.
            |    pub fn socket_retire_path_dcid(
            |        &mut self, local: SocketAddr, peer: SocketAddr,
            |    ) -> Result<()> {
            |        let pid = self
            |            .paths
            |            .path_id_from_addrs(&(local, peer))
            |            .ok_or(Error::InvalidState)?;
            |        let seq = self.paths.get(pid)?.active_dcid_seq.ok_or(Error::Done)?;
            |        self.retire_dcid(seq)
            |    }
            |
            |
            """.trimMargin() + anchor,
        ),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: retire the destination id the path at local/peer uses now.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_retire_path_dcid(
            |    conn: &mut Connection, local: &sockaddr, local_len: socklen_t,
            |    peer: &sockaddr, peer_len: socklen_t,
            |) -> c_int {
            |    let local = std_addr_from_c(local, local_len);
            |    let peer = std_addr_from_c(peer, peer_len);
            |    match conn.socket_retire_path_dcid(local, peer) {
            |        Ok(()) => 0,
            |        Err(e) => e.to_c() as c_int,
            |    }
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_retire_path_dcid FFI export")
}

/**
 * Export `quiche_conn_probe_path_with`: `quiche_conn_probe_path`, and two things about the path probed.
 *
 * Its RTT estimate, while it has no sample, starts from `initial_rtt_ns` (zero keeps the configured one). quiche
 * creates a path with the connection's configured initial RTT, which the client set from the link it connected on: a
 * move from Wi-Fi to cellular probed the cellular path with a Wi-Fi round trip, and quiche forgot each challenge at
 * that path's PTO, before a cellular answer could come.
 *
 * Its next packet is a probe the congestion window does not hold (RFC 9002 §6.2.4), as a PTO's is: the packet
 * carrying the PATH_CHALLENGE. quiche counts a challenge's packet in flight until the path's loss timer declares it
 * lost, and that timer backs off, so on a path that stayed dark the unanswered challenges filled the window and a
 * fresh challenge asked for waited out the backed-off timer, seconds, before it left.
 *
 * Returns 0 and the destination id sequence number as `quiche_conn_probe_path` does, or a negative quiche error.
 * Reproduced by `PathValidationPolicyTests` (the rehome re-probe migrates within a round trip) and
 * `ProbePathWithTests`. Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an
 * upstream that exports the same throws.
 */
fun patchQuicheProbePathWithFfi(sourceDir: File) {
    val marker = "socket-probe-path-with"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    if (!ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("quiche_conn_probe_path_with")) {
        throw GradleException(
            "$marker: quiche's ffi.rs already exports quiche_conn_probe_path_with. DELETE patchQuicheProbePathWithFfi " +
                "and its call site, and check the upstream signature against libs/quiche/include/quiche.h.",
        )
    }

    fun insertBefore(
        file: File,
        anchor: String,
        insert: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim()}` not found exactly once in ${file.relativeTo(src)}: a quiche bump moved " +
                    "it. Re-fit patchQuicheProbePathWithFfi and re-verify with ProbePathWithTests.",
            )
        }
        file.writeText(text.replace(anchor, insert + anchor))
    }

    insertBefore(
        src.resolve("recovery/rtt.rs"),
        "    pub(crate) fn new(initial_rtt: Duration, max_ack_delay: Duration) -> Self {\n",
        """
        |    // $marker: an estimate with no sample starts again from `initial_rtt`.
        |    pub(crate) fn socket_reseed(&mut self, initial_rtt: Duration) {
        |        if !self.has_first_rtt_sample {
        |            *self = RttStats::new(initial_rtt, self.max_ack_delay);
        |        }
        |    }
        |
        |
        """.trimMargin(),
    )
    val timeoutDecl = "    fn on_loss_detection_timeout(\n"
    insertBefore(
        src.resolve("recovery/mod.rs"),
        timeoutDecl,
        """
        |    // $marker: an RTT estimate with no sample starts from `initial_rtt`.
        |    fn socket_reseed_rtt(&mut self, initial_rtt: Duration);
        |
        |    // $marker: the next application packet is a probe the congestion window does not hold.
        |    fn socket_probe_past_cwnd(&mut self);
        |
        |
        """.trimMargin(),
    )
    val impls =
        """
        |    // $marker: an RTT estimate with no sample starts from `initial_rtt`.
        |    fn socket_reseed_rtt(&mut self, initial_rtt: Duration) {
        |        self.rtt_stats.socket_reseed(initial_rtt);
        |    }
        |
        |    // $marker: the next application packet is a probe the congestion window does not hold.
        |    fn socket_probe_past_cwnd(&mut self) {
        |        let epoch = &mut self.epochs[crate::packet::Epoch::Application];
        |        epoch.loss_probes = epoch.loss_probes.max(1);
        |    }
        |
        |
        """.trimMargin()
    insertBefore(src.resolve("recovery/congestion/recovery.rs"), timeoutDecl, impls)
    insertBefore(src.resolve("recovery/gcongestion/recovery.rs"), timeoutDecl, impls)
    insertBefore(
        src.resolve("lib.rs"),
        "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n",
        """
        |    /// $marker: `probe_path`; the path's RTT estimate, while it has no sample, starts from
        |    /// `initial_rtt` (zero keeps the configured one), and its PATH_CHALLENGE leaves past the
        |    /// congestion window.
        |    pub fn socket_probe_path_with(
        |        &mut self, local: SocketAddr, peer: SocketAddr, initial_rtt: Duration,
        |    ) -> Result<u64> {
        |        let seq = self.probe_path(local, peer)?;
        |        let pid = self
        |            .paths
        |            .path_id_from_addrs(&(local, peer))
        |            .ok_or(Error::InvalidState)?;
        |        let path = self.paths.get_mut(pid)?;
        |        if !initial_rtt.is_zero() {
        |            path.recovery.socket_reseed_rtt(initial_rtt);
        |        }
        |        path.recovery.socket_probe_past_cwnd();
        |        Ok(seq)
        |    }
        |
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: probe_path, with the new path's initial RTT and its challenge past the congestion window.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_probe_path_with(
            |    conn: &mut Connection, local: &sockaddr, local_len: socklen_t,
            |    peer: &sockaddr, peer_len: socklen_t, initial_rtt_ns: u64, seq: *mut u64,
            |) -> c_int {
            |    let local = std_addr_from_c(local, local_len);
            |    let peer = std_addr_from_c(peer, peer_len);
            |    match conn.socket_probe_path_with(local, peer, std::time::Duration::from_nanos(initial_rtt_ns)) {
            |        Ok(v) => {
            |            unsafe { *seq = v }
            |            0
            |        },
            |        Err(e) => e.to_c() as c_int,
            |    }
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_probe_path_with FFI export")
}

/**
 * A client probe of a 4-tuple quiche still holds a path for, one nothing uses any more (no destination id, not
 * active) or one validated before that is not the active path, forgets that path first and probes a new one there.
 *
 * Quiche keeps every path a client left, its destination id retired, until it evicts one to make room. A socket the OS
 * hands a port an earlier socket of the connection had names such a path, and `probe_path` answered `InvalidState`
 * for it, as its id is gone, every time: the client could neither probe nor migrate there, and every datagram it wrote
 * was for a path no socket of its own held. Probing it again would not do either: a path validated before reports no
 * new `Validated` event. Forgetting it as `make_room_for_new_path` evicts one, without its `Closed` event, which would
 * name the 4-tuple the new path takes, makes the probe a new path's, validated afresh. What it still owed the peer is
 * resent from the active path first ([patchQuicheRequeuePathFfi]).
 *
 * A left path is not always one nothing uses: a peer that challenges the path a client left (ngtcp2 does, after every
 * move) makes quiche answer on it, and refill it a spare id (`probing_required`). That path is validated and not
 * active, so a probe of it is no new path's: it goes out unpadded and reports no `Validated`, and the move times out
 * (interop run 47872271451, move 5 of 5 on the port move 2 had used). Such a path's id is retired, then it is forgotten.
 *
 * Reproduced by `CoreMoveBackVirtualTests`. Applied after [patchQuicheProbePathWithFfi], whose function it edits.
 * Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheProbeReplacesLeftPath(sourceDir: File) {
    val marker = "socket-probe-replaces-left-path"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    if (!libRs.exists()) return
    if (libRs.readText().contains(marker)) return

    fun insertBefore(
        file: File,
        anchor: String,
        insert: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim()}` not found exactly once in ${file.relativeTo(src)}: a quiche bump or a " +
                    "re-fit of patchQuicheProbePathWithFfi moved it. Re-fit patchQuicheProbeReplacesLeftPath and " +
                    "re-verify with CoreMoveBackVirtualTests.",
            )
        }
        file.writeText(text.replace(anchor, insert + anchor))
    }

    insertBefore(
        src.resolve("path.rs"),
        "    /// Records the provided `Path` and returns its assigned identifier.\n",
        """
        |    // $marker: whether `addrs` names a path the client left: nothing uses it (no destination id, not
        |    // active), or it validated before and is not the active one (a peer's late challenge on a left path
        |    // gave it a spare id again, so it is not unused, yet it can no longer be validated afresh).
        |    pub(crate) fn socket_left_at(&self, addrs: &(SocketAddr, SocketAddr)) -> bool {
        |        self.path_id_from_addrs(addrs).is_some_and(|pid| {
        |            let path = &self.paths[pid];
        |            path.unused() || (path.validated() && !path.socket_designated_active())
        |        })
        |    }
        |
        |    // $marker: forgets the path of `addrs`, as `make_room_for_new_path` evicts one, with no event.
        |    pub(crate) fn socket_forget(&mut self, addrs: &(SocketAddr, SocketAddr)) {
        |        if let Some(pid) = self.addrs_to_paths.remove(addrs) {
        |            self.paths.remove(pid);
        |        }
        |    }
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        libRs,
        "        let seq = self.probe_path(local, peer)?;\n",
        """
        |        // $marker: a path the client left at this 4-tuple is forgotten, and a new one probed.
        |        if self.paths.socket_left_at(&(local, peer)) {
        |            self.socket_requeue_path(local, peer)?;
        |            // The id a peer's late challenge gave the left path goes back to the peer, not into a path nothing holds.
        |            match self.socket_retire_path_dcid(local, peer) {
        |                Ok(()) | Err(Error::Done) => {},
        |                Err(e) => return Err(e),
        |            }
        |            self.paths.socket_forget(&(local, peer));
        |        }
        |
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: a probe replaces a path the client left at the same 4-tuple")
}

/**
 * quiche applies the transport parameters a session ticket remembers when a client offers the ticket, then the server's
 * handshake parameters through `update_peer_max_streams_bidi/uni`, which keep the larger value: a client that resumed
 * with a ticket from a server that granted more streams opened more than the server it reached grants. RFC 9000 §7.4.1:
 * the remembered values serve 0-RTT only, the client uses the new ones when the server rejects 0-RTT, and a server that
 * accepts it must not reduce them, so with 0-RTT accepted the larger value is the new one. The other parameters quiche
 * applies from a ticket are assigned from the handshake's already: `initial_max_data`, the stream data limits (new
 * streams read `peer_transport_params`), `active_connection_id_limit` and `max_datagram_frame_size`.
 */
fun patchQuicheResumedStreamLimitsFromTheHandshake(sourceDir: File) {
    val marker = "socket-resumed-stream-limits-from-the-handshake"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val streamRs = sourceDir.resolve("quiche/src/stream/mod.rs")
    if (!libRs.exists() || !streamRs.exists()) return
    if (libRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().take(80)}` not found exactly once in ${file.name}: a quiche bump moved it. " +
                    "Re-fit patchQuicheResumedStreamLimitsFromTheHandshake, or delete it if quiche applies the handshake's limits.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        streamRs,
        "    pub fn update_peer_max_streams_uni(&mut self, v: u64) {\n",
        """
        |    // $marker: the peer's stream limits as its handshake parameters state them.
        |    pub fn socket_set_peer_max_streams(&mut self, bidi: u64, uni: u64) {
        |        self.peer_max_streams_bidi = bidi;
        |        self.peer_max_streams_uni = uni;
        |    }
        |
        |    pub fn update_peer_max_streams_uni(&mut self, v: u64) {
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        "        self.process_peer_transport_params(peer_params)?;\n\n        self.parsed_peer_transport_params = true;\n",
        """
        |        // $marker: the handshake's stream limits replace a ticket's unless 0-RTT was accepted.
        |        let socket_limits = (peer_params.initial_max_streams_bidi, peer_params.initial_max_streams_uni);
        |        self.process_peer_transport_params(peer_params)?;
        |        if self.handshake.early_data_reason() != SOCKET_EARLY_DATA_ACCEPTED {
        |            self.streams.socket_set_peer_max_streams(socket_limits.0, socket_limits.1);
        |        }
        |
        |        self.parsed_peer_transport_params = true;
        |
        """.trimMargin(),
    )
    // The server's early-data context carries the limits 0-RTT relies on, where quiche set the constant "quiche": a ticket
    // issued under other limits then has its 0-RTT rejected (RFC 9001 §4.6.2), so a server never accepts 0-RTT with
    // limits lower than the ones the client remembers (RFC 9000 §7.4.1).
    replaceOnce(
        libRs,
        "    fn encode_transport_params(&mut self) -> Result<()> {\n        self.handshake.set_quic_transport_params(\n" +
            "            &self.local_transport_params,\n            self.is_server,\n        )\n    }\n",
        """
        |    fn encode_transport_params(&mut self) -> Result<()> {
        |        if self.is_server {
        |            // $marker: the limits a client's 0-RTT relies on, in the early-data context.
        |            let p = &self.local_transport_params;
        |            let mut context = b"quiche".to_vec();
        |            for v in [
        |                p.initial_max_data,
        |                p.initial_max_stream_data_bidi_local,
        |                p.initial_max_stream_data_bidi_remote,
        |                p.initial_max_stream_data_uni,
        |                p.initial_max_streams_bidi,
        |                p.initial_max_streams_uni,
        |                p.active_conn_id_limit,
        |                p.max_datagram_frame_size.map_or(0, |d| d + 1),
        |            ] {
        |                context.extend_from_slice(&v.to_be_bytes());
        |            }
        |            self.handshake.set_quic_early_data_context(&context)?;
        |        }
        |        self.handshake.set_quic_transport_params(
        |            &self.local_transport_params,
        |            self.is_server,
        |        )
        |    }
        |
        """.trimMargin(),
    )
    libRs.appendText(
        """
        |
        |// $marker: BoringSSL's `ssl_early_data_accepted`.
        |const SOCKET_EARLY_DATA_ACCEPTED: u32 = 2;
        |
        """.trimMargin(),
    )
}

/**
 * A resumed client does not take the stateless reset token its ticket remembers. RFC 9000 §7.4.1: a client MUST NOT use
 * a remembered `stateless_reset_token`. quiche's `set_session` applies every parameter the ticket remembers, the token
 * among them, and until the new handshake's parameters replace it each datagram the client cannot open is compared with
 * it (`is_stateless_reset`): a reset its server sends for the first id of the connection the ticket came from, whose
 * late packets drew it, ends the new connection with no error recorded. Here the token is dropped before the
 * remembered parameters are applied. Marker-guarded, loud on drift.
 */
fun patchQuicheResumedSessionForgetsResetToken(sourceDir: File) {
    val marker = "socket-resumed-session-forgets-reset-token"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        "        let peer_params = TransportParams::decode(\n            raw_params_bytes.as_ref(),\n" +
            "            self.is_server,\n            self.peer_transport_params_track_unknown,\n        )?;\n\n" +
            "        self.process_peer_transport_params(peer_params)?;\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `set_session`'s decode of the remembered parameters was not found exactly once in lib.rs: a quiche " +
                "bump moved it. Re-fit patchQuicheResumedSessionForgetsResetToken, or delete it if quiche forgets the token.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |        let mut peer_params = TransportParams::decode(
            |            raw_params_bytes.as_ref(),
            |            self.is_server,
            |            self.peer_transport_params_track_unknown,
            |        )?;
            |
            |        // $marker: RFC 9000 §7.4.1, a remembered token is not used.
            |        peer_params.stateless_reset_token = None;
            |
            |        self.process_peer_transport_params(peer_params)?;
            |
            """.trimMargin(),
        ),
    )
}

/**
 * A datagram is read as a stateless reset when its last 16 bytes are the token of any peer id the connection uses (RFC
 * 9000 §10.3.1: the tokens of NEW_CONNECTION_ID frames and the server's transport parameters, but not of an id unused or
 * retired). quiche compares the transport parameters' token alone (`is_stateless_reset`, a TODO upstream), so a client
 * that moved, and sends on an id from a NEW_CONNECTION_ID frame, reads its server's resets as undecryptable packets and
 * waits out its idle timeout: nginx's in the interop runner (run 47392586949, twenty resets bearing the token of
 * nginx's id 3). Here every path's id is compared too, and the transport parameters' token only while the handshake's
 * id is held. Guarded by `StatelessResetTests.aClientResetOnAnIdItMovedOntoEndsAtOnceAndWithNoErrorRecorded`.
 * Marker-guarded, loud on drift and on an upstream fix.
 */
fun patchQuicheStatelessResetOnEveryUsedId(sourceDir: File) {
    val marker = "socket-stateless-reset-on-every-used-id"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val cidRs = sourceDir.resolve("quiche/src/cid.rs")
    if (!libRs.exists() || !cidRs.exists()) return
    val lib = libRs.readText()
    if (lib.contains(marker)) return
    val anchor =
        """
        |        // TODO: we should iterate over all active destination connection IDs
        |        // and check against their reset token.
        |        match self.peer_transport_params.stateless_reset_token {
        |            Some(token) => {
        |                let token_len = 16;
        |
        |                crypto::verify_slices_are_equal(
        |                    &token.to_be_bytes(),
        |                    &buf[buf_len - token_len..buf_len],
        |                )
        |                .is_ok()
        |            },
        |
        |            None => false,
        |        }
        |
        """.trimMargin()
    val cidAnchor = "    /// Returns whether zero-length destination CIDs are used.\n"
    val cid = cidRs.readText()
    if (lib.split(anchor).size != 2 || cid.split(cidAnchor).size != 2) {
        throw GradleException(
            "$marker: `is_stateless_reset`'s transport-parameter-only comparison (lib.rs) or the zero_length_dcid doc " +
                "(cid.rs) was not found exactly once: a quiche bump moved them, or compares every id's token now. Re-fit " +
                "patchQuicheStatelessResetOnEveryUsedId, or delete it and keep its guard in StatelessResetTests.",
        )
    }
    libRs.writeText(
        lib.replace(
            anchor,
            """
            |        // $marker (RFC 9000 §10.3.1): every token is compared, so the time taken
            |        // says nothing of which matched.
            |        let tail = &buf[buf_len - 16..buf_len];
            |        let handshake = match self.ids.get_dcid(0) {
            |            Ok(_) => self.peer_transport_params.stateless_reset_token,
            |            Err(_) => None,
            |        };
            |        handshake
            |            .into_iter()
            |            .chain(self.ids.used_dcid_reset_tokens())
            |            .fold(false, |found, token| {
            |                crypto::verify_slices_are_equal(&token.to_be_bytes(), tail)
            |                    .is_ok() |
            |                    found
            |            })
            |
            """.trimMargin(),
        ),
    )
    cidRs.writeText(
        cid.replace(
            cidAnchor,
            """
            |    /// $marker: the reset tokens of the peer's ids that a path uses.
            |    pub fn used_dcid_reset_tokens(&self) -> impl Iterator<Item = u128> + '_ {
            |        self.dcids
            |            .iter()
            |            .filter(|e| e.path_id.is_some())
            |            .filter_map(|e| e.reset_token)
            |    }
            |
            |$cidAnchor
            """.trimMargin(),
        ),
    )
}

/**
 * A client whose server rejected its 0-RTT keeps nothing of it (RFC 9001 §4.6.2: the client resets the state of all
 * streams). quiche sends 0-RTT and 1-RTT in one packet number space (`Type::ZeroRTT => Epoch::Application` in packet.rs)
 * and, on BoringSSL's `SSL_ERROR_EARLY_DATA_REJECTED`, only resets the TLS state (tls/mod.rs): the 0-RTT packets stay
 * in flight, are declared lost once 1-RTT packets are acknowledged, and their STREAM frames are retransmitted in 1-RTT
 * (`next_lost_frame` → `stream.send.retransmit` in `send_single`), so the early bytes reach the server under whatever
 * it now negotiated. Here, at the reject, the client discards its application-space packets in flight (all 0-RTT: it has
 * no 1-RTT keys yet), forgets every stream it opened together with its flow-control spend, so a stream it opens again
 * is fresh under the handshake's limits, and takes the negotiated ALPN, so the caller can judge a replay at once.
 *
 * Inert unless the connection asked for it with `quiche_conn_reset_streams_on_early_data_reject`: a caller that
 * does not replay what it wrote keeps quiche's re-send. Applied after [patchQuicheResumedStreamLimitsFromTheHandshake],
 * whose `SOCKET_EARLY_DATA_ACCEPTED` it reads. Marker-guarded, loud on drift and on an upstream export.
 */
fun patchQuicheRejectedEarlyDataIsDropped(sourceDir: File) {
    val marker = "socket-rejected-early-data-is-dropped"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    val streamRs = src.resolve("stream/mod.rs")
    val ffiRs = src.resolve("ffi.rs")
    if (!libRs.exists() || !streamRs.exists() || !ffiRs.exists()) return
    if (libRs.readText().contains(marker)) return
    if (ffiRs.readText().contains("fn quiche_conn_reset_streams_on_early_data_reject")) {
        throw GradleException("$marker: ffi.rs already exports quiche_conn_reset_streams_on_early_data_reject. DELETE this patch.")
    }

    fun insertBefore(
        file: File,
        anchor: String,
        insert: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name}: a quiche bump or an " +
                    "earlier patch moved it. Re-fit patchQuicheRejectedEarlyDataIsDropped and re-run EarlyDataReplayVirtualTests.",
            )
        }
        file.writeText(text.replace(anchor, insert + anchor))
    }

    insertBefore(
        streamRs,
        "    fn tx_buffered_actual(&self) -> usize {\n",
        """
        |    // $marker: every stream this side opened is forgotten, as if never opened.
        |    pub fn socket_drop_local_streams(&mut self, is_server: bool) {
        |        let local: Vec<u64> =
        |            self.streams.keys().copied().filter(|id| is_local(*id, is_server)).collect();
        |        for id in local {
        |            if let Some(stream) = self.streams.remove(&id) {
        |                let key = Arc::clone(&stream.priority_key);
        |                self.remove_readable(&key);
        |                self.remove_writable(&key);
        |                self.remove_flushable(&key);
        |            }
        |            self.almost_full.remove(&id);
        |            self.blocked.remove(&id);
        |            self.reset.remove(&id);
        |            self.stopped.remove(&id);
        |        }
        |        self.local_opened_streams_bidi = 0;
        |        self.local_opened_streams_uni = 0;
        |        self.tx_buffered = self.tx_buffered_actual();
        |    }
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        libRs,
        "    did_retry: bool,\n",
        "    // $marker: whether a rejected 0-RTT resets every stream this client opened.\n    socket_drop_rejected_early_data: bool,\n\n",
    )
    insertBefore(libRs, "            did_retry: false,\n", "            socket_drop_rejected_early_data: false,\n")
    insertBefore(
        libRs,
        "        let mut ex_data = tls::ExData {\n            application_protos: &self.application_protos,\n",
        "        // $marker: whether this call starts in 0-RTT.\n        let socket_was_early = !self.is_server && self.handshake.is_in_early_data();\n\n",
    )
    insertBefore(
        libRs,
        "            return Ok(());\n        }\n\n        self.handshake_completed = self.handshake.is_completed();\n",
        "            self.socket_on_early_data_reject(socket_was_early, now);\n\n",
    )
    insertBefore(
        libRs,
        "    fn drop_epoch_state(&mut self, epoch: packet::Epoch, now: Instant) {\n",
        """
        |    /// $marker: the caller replays what it wrote in 0-RTT, so a reject resets every stream it opened.
        |    pub fn socket_reset_streams_on_early_data_reject(&mut self) {
        |        self.socket_drop_rejected_early_data = true;
        |    }
        |
        |    // $marker: the server rejected the 0-RTT this call began in: none of it is kept.
        |    fn socket_on_early_data_reject(&mut self, was_early: bool, now: Instant) {
        |        if !self.socket_drop_rejected_early_data ||
        |            !was_early ||
        |            self.handshake.is_in_early_data() ||
        |            self.handshake.early_data_reason() == SOCKET_EARLY_DATA_ACCEPTED
        |        {
        |            return;
        |        }
        |        let handshake_status = self.handshake_status();
        |        for (_, p) in self.paths.iter_mut() {
        |            p.recovery.on_pkt_num_space_discarded(
        |                packet::Epoch::Application,
        |                handshake_status,
        |                now,
        |            );
        |        }
        |        self.streams.socket_drop_local_streams(self.is_server);
        |        self.tx_data = 0;
        |        self.last_tx_data = 0;
        |        self.blocked_limit = None;
        |        self.alpn = self.handshake.alpn_protocol().to_vec();
        |        self.update_tx_cap();
        |    }
        |
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: a rejected 0-RTT resets every stream this client opened; the caller replays them.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_reset_streams_on_early_data_reject(conn: &mut Connection) {
            |    conn.socket_reset_streams_on_early_data_reject();
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: a rejected 0-RTT keeps none of its streams")
}

/**
 * NEW_TOKEN (RFC 9000 §8.1.3, §19.7) on both sides, with the token's format and crypto left to the application.
 * quiche 0.30 parses and checks the frame (non-empty, 1-RTT only, never from a client) but a client drops it ("TODO:
 * implement stateless retry"), a server never sends one, and the C API can neither put a token in a client's Initial
 * nor tell a server that a token validated its client's address. Four exports:
 *  - `quiche_conn_set_token`: a client's token for every Initial of the connection, until a Retry replaces it; only
 *    before the first packet is sent.
 *  - `quiche_conn_take_new_token`: a client takes the newest NEW_TOKEN token it received and has not taken. At most
 *    [4] are held, a repeat of a held one (a server repairing a loss) is dropped, so a hostile server cannot grow it.
 *  - `quiche_conn_send_new_token`: a server queues a NEW_TOKEN frame, sent in 1-RTT once its handshake is complete,
 *    and queued again when the packet carrying it is declared lost (RFC 9000 §13.3).
 *  - `quiche_conn_set_peer_address_validated`: a server whose client presented a valid NEW_TOKEN token lifts the
 *    3x anti-amplification limit on the active path, as a Retry does (RFC 9000 §8.1).
 *
 * Inert until called: nothing a peer sends changes behaviour beyond a client holding up to four tokens.
 * Marker-guarded and loud in both directions: a re-run returns, a moved anchor throws, and an upstream that exports
 * any of the four throws, telling you to delete this patch.
 */

fun patchQuicheNewTokenFfi(sourceDir: File) {
    val marker = "socket-new-token"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    val ffiRs = src.resolve("ffi.rs")
    if (!ffiRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    for (name in listOf("quiche_conn_set_token", "quiche_conn_take_new_token", "quiche_conn_send_new_token")) {
        if (ffiRs.readText().contains(name)) {
            throw GradleException(
                "$marker: quiche's ffi.rs already exports $name — upstream added NEW_TOKEN. DELETE patchQuicheNewTokenFfi " +
                    "and its call site, and check the upstream signatures against libs/quiche/include/quiche.h.",
            )
        }
    }

    fun replaceOnce(
        anchor: String,
        replacement: String,
    ) {
        val text = libRs.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in lib.rs — a quiche bump or an " +
                    "earlier patch moved it. Re-fit patchQuicheNewTokenFfi and re-verify with CoreNewTokenTests.",
            )
        }
        libRs.writeText(text.replace(anchor, replacement))
    }

    fun insertBefore(
        anchor: String,
        insert: String,
    ) = replaceOnce(anchor, insert + anchor)

    insertBefore(
        "    did_retry: bool,\n",
        """
        |    // $marker: a client's NEW_TOKEN tokens not yet taken, newest last.
        |    socket_new_tokens: VecDeque<Vec<u8>>,
        |
        |    // $marker: a server's NEW_TOKEN frames waiting for a 1-RTT packet.
        |    socket_tokens_to_send: VecDeque<Vec<u8>>,
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        "            did_retry: false,\n",
        """
        |            socket_new_tokens: VecDeque::new(),
        |            socket_tokens_to_send: VecDeque::new(),
        |
        """.trimMargin(),
    )
    replaceOnce(
        """
        |            // TODO: implement stateless retry
        |            frame::Frame::NewToken { .. } =>
        |                if self.is_server {
        |                    return Err(Error::InvalidPacket);
        |                },
        |
        """.trimMargin(),
        """
        |            // $marker: a client holds the token for the application; a server never receives one.
        |            frame::Frame::NewToken { token } => {
        |                if self.is_server {
        |                    return Err(Error::InvalidPacket);
        |                }
        |                if !self.socket_new_tokens.contains(&token) {
        |                    if self.socket_new_tokens.len() == 4 {
        |                        self.socket_new_tokens.pop_front();
        |                    }
        |                    self.socket_new_tokens.push_back(token);
        |                }
        |            },
        |
        """.trimMargin(),
    )
    replaceOnce(
        """
        |                    // NewToken frames are never sent by quiche; they are not
        |                    // implemented.
        |                    frame::Frame::NewToken { .. } => {
        |                        debug_panic!(
        |                            "Unexpected frame lost: NewToken. quiche used to \
        |                             not implement NewToken frames, retransmission of \
        |                             these frames is not implemented."
        |                        );
        |                    },
        |
        """.trimMargin(),
        """
        |                    // $marker: a lost NEW_TOKEN is sent again (RFC 9000 §13.3).
        |                    frame::Frame::NewToken { token } =>
        |                        self.socket_tokens_to_send.push_back(token),
        |
        """.trimMargin(),
    )
    insertBefore(
        "            // Create MAX_STREAMS_BIDI frame.\n",
        """
        |            // $marker: the queued NEW_TOKEN frames, once the server's handshake is complete.
        |            if self.is_server && self.handshake_completed {
        |                while let Some(token) = self.socket_tokens_to_send.front() {
        |                    let frame = frame::Frame::NewToken {
        |                        token: token.clone(),
        |                    };
        |                    if push_frame_to_pkt!(b, frames, frame, left) {
        |                        self.socket_tokens_to_send.pop_front();
        |                        ack_eliciting = true;
        |                        in_flight = true;
        |                    } else {
        |                        break;
        |                    }
        |                }
        |            }
        |
        |
        """.trimMargin(),
    )
    insertBefore(
        "                self.should_send_max_streams_bidi ||\n",
        "                (self.is_server && !self.socket_tokens_to_send.is_empty()) ||\n",
    )
    insertBefore(
        "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n",
        """
        |    /// $marker: a client's token for every Initial of this connection; only before the first packet is sent.
        |    pub fn socket_set_token(&mut self, token: &[u8]) -> Result<()> {
        |        if self.is_server || self.sent_count > 0 || self.did_retry || token.is_empty() {
        |            return Err(Error::InvalidState);
        |        }
        |        self.token = Some(token.to_vec());
        |        Ok(())
        |    }
        |
        |    /// $marker: moves the newest NEW_TOKEN token not yet taken into `out`; its length.
        |    pub fn socket_take_new_token(&mut self, out: &mut [u8]) -> Result<usize> {
        |        let len = match self.socket_new_tokens.back() {
        |            Some(token) => token.len(),
        |            None => return Err(Error::Done),
        |        };
        |        if len > out.len() {
        |            return Err(Error::BufferTooShort);
        |        }
        |        if let Some(token) = self.socket_new_tokens.pop_back() {
        |            out[..len].copy_from_slice(&token);
        |        }
        |        Ok(len)
        |    }
        |
        |    /// $marker: a server queues a NEW_TOKEN frame carrying `token`.
        |    pub fn socket_send_new_token(&mut self, token: &[u8]) -> Result<()> {
        |        if !self.is_server || token.is_empty() {
        |            return Err(Error::InvalidState);
        |        }
        |        self.socket_tokens_to_send.push_back(token.to_vec());
        |        Ok(())
        |    }
        |
        |    /// $marker: a server's client proved its address with a token: no anti-amplification limit.
        |    pub fn socket_set_peer_address_validated(&mut self) -> Result<()> {
        |        if !self.is_server {
        |            return Err(Error::InvalidState);
        |        }
        |        self.paths.get_active_mut()?.verified_peer_address = true;
        |        Ok(())
        |    }
        |
        |
        """.trimMargin(),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: a client's token for every Initial; before the first packet only.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_set_token(
            |    conn: &mut Connection, token: *const u8, token_len: size_t,
            |) -> c_int {
            |    let token = unsafe { slice::from_raw_parts(token, token_len) };
            |    match conn.socket_set_token(token) {
            |        Ok(()) => 0,
            |        Err(e) => e.to_c() as c_int,
            |    }
            |}
            |
            |// $marker: the newest NEW_TOKEN token the client has not taken, moved into `out`.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_take_new_token(
            |    conn: &mut Connection, out: *mut u8, out_len: size_t,
            |) -> ssize_t {
            |    let out = unsafe { slice::from_raw_parts_mut(out, out_len) };
            |    match conn.socket_take_new_token(out) {
            |        Ok(len) => len as ssize_t,
            |        Err(e) => e.to_c(),
            |    }
            |}
            |
            |// $marker: a server queues a NEW_TOKEN frame.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_send_new_token(
            |    conn: &mut Connection, token: *const u8, token_len: size_t,
            |) -> c_int {
            |    let token = unsafe { slice::from_raw_parts(token, token_len) };
            |    match conn.socket_send_new_token(token) {
            |        Ok(()) => 0,
            |        Err(e) => e.to_c() as c_int,
            |    }
            |}
            |
            |// $marker: a server's client proved its address with a token.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_set_peer_address_validated(conn: &mut Connection) -> c_int {
            |    match conn.socket_set_peer_address_validated() {
            |        Ok(()) => 0,
            |        Err(e) => e.to_c() as c_int,
            |    }
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: NEW_TOKEN on client and server")
}

/**
 * Never fail a path that is already validated because PATH_CHALLENGEs sent on it were counted lost, and close a
 * connection left with no usable path with `NO_VIABLE_PATH` (RFC 9000 §20.1) instead of with no error.
 *
 * `Path::on_loss_detection_timeout` counts a challenge lost when a loss timer passes its send time, and
 * `probing_lost` is reset only by a PATH_RESPONSE. A response validates the path and removes only its own
 * challenge: the others sent before it are counted lost at the next timer, and each count re-requests validation,
 * so a fresh challenge goes out on the validated path. While the path's round trip is longer than its PTO (an uplink
 * that holds datagrams for seconds), every one of those is counted too, and the third fails the path. When it was
 * the active path no candidate is left, `on_timeout` calls `mark_closed()` with no error, and the connection ends
 * unexplained while the path carries traffic.
 *
 * The edits: in `on_loss_detection_timeout`, a validated path forgets the challenges it counted instead of failing
 * or re-probing; a path not yet validated is judged as before. In `on_timeout`, a connection with no path to switch
 * to records the transport error `NO_VIABLE_PATH` (0x10) as its local error before it closes; it sends nothing, as
 * before, since it has no path to send on.
 *
 * Reproduced by `ValidatedPathProbeLossTests`. Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheValidatedPathSurvivesProbeLoss(sourceDir: File) {
    val marker = "socket-validated-path-survives-probe-loss"
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!pathRs.exists() || !libRs.exists()) return
    if (pathRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name}: a quiche bump or " +
                    "a change to patchQuicheRetireDcidNoRelink moved it. Re-fit patchQuicheValidatedPathSurvivesProbeLoss " +
                    "and re-verify with ValidatedPathProbeLossTests.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        pathRs,
        """
        |            if self.probing_lost >= crate::MAX_PROBING_TIMEOUTS ||
        |                (is_server && self.max_send_bytes < crate::MIN_PROBING_SIZE)
        |            {
        |                self.on_failed_validation();
        """.trimMargin(),
        """
        |            if self.validated() {
        |                // $marker: the path's reachability is proven; a challenge
        |                // that went unanswered is not evidence against it.
        |                self.probing_lost = 0;
        |                self.last_probe_lost_time = None;
        |            } else if self.probing_lost >= crate::MAX_PROBING_TIMEOUTS ||
        |                (is_server && self.max_send_bytes < crate::MIN_PROBING_SIZE)
        |            {
        |                self.on_failed_validation();
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |                // The connection cannot continue.
        |                None => {
        |                    self.mark_closed();
        |                },
        """.trimMargin(),
        """
        |                // The connection cannot continue.
        |                None => {
        |                    // $marker: say why.
        |                    if self.local_error.is_none() {
        |                        self.local_error = Some(ConnectionError {
        |                            is_app: false,
        |                            error_code: 0x10,
        |                            reason: vec![],
        |                        });
        |                    }
        |                    self.mark_closed();
        |                },
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: a validated path survives lost probes; no usable path closes with NO_VIABLE_PATH")
}

/**
 * Export `quiche_conn_path_state`: what quiche holds of the path at a local/peer address, for a server that keeps an address for each
 * path quiche follows and no more. `is_path_validated` tells neither a failed validation from one under way, nor a full path table.
 *
 * Tested by `ServerPathsSprayedAddressesTests` and `ChangedAddressVirtualTests`. Marker-guarded and loud.
 */
fun patchQuichePathStateFfi(sourceDir: File) {
    val marker = "socket-path-state"
    val src = sourceDir.resolve("quiche/src")
    val ffiRs = src.resolve("ffi.rs")
    val libRs = src.resolve("lib.rs")
    val pathRs = src.resolve("path.rs")
    if (!ffiRs.exists() || !libRs.exists() || !pathRs.exists()) return
    if (ffiRs.readText().contains(marker)) return
    val anchor = "    pub fn send_ack_eliciting(&mut self) -> Result<()> {\n"
    val pathAnchor = "    fn make_room_for_new_path(&mut self) -> Result<Option<Path>> {\n"
    val lib = libRs.readText()
    val path = pathRs.readText()
    if (lib.split(anchor).size != 2 || path.split(pathAnchor).size != 2) {
        throw GradleException(
            "$marker: an anchor is not found exactly once in lib.rs or path.rs: a quiche bump moved it. Re-fit " +
                "patchQuichePathStateFfi and re-verify with ServerPathsSprayedAddressesTests.",
        )
    }
    libRs.writeText(
        lib.replace(
            anchor,
            """
            |    /// $marker: what is held of the path at `local`/`peer`, as quiche.h numbers it.
            |    pub fn socket_path_state(&self, local: SocketAddr, peer: SocketAddr) -> i32 {
            |        self.paths.socket_path_state(&(local, peer))
            |    }
            |
            |
            """.trimMargin() + anchor,
        ),
    )
    pathRs.writeText(
        path.replace(
            pathAnchor,
            """
            |    // $marker
            |    pub fn socket_path_state(&self, addrs: &(SocketAddr, SocketAddr)) -> i32 {
            |        let Some(pid) = self.path_id_from_addrs(addrs) else {
            |            let room = self.paths.len() < self.max_concurrent_paths ||
            |                self.paths.iter().any(|(_, p)| p.unused());
            |            return if room { 0 } else { 1 };
            |        };
            |        match self.paths[pid].state {
            |            PathState::Failed => 2,
            |            PathState::Validated => 4,
            |            _ => 3,
            |        }
            |    }
            |
            |
            """.trimMargin() + pathAnchor,
        ),
    )
    ffiRs.appendText(
        "\n" +
            """
            |// $marker: what is held of the path at local/peer.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_path_state(
            |    conn: &Connection, local: &sockaddr, local_len: socklen_t,
            |    peer: &sockaddr, peer_len: socklen_t,
            |) -> c_int {
            |    let local = std_addr_from_c(local, local_len);
            |    let peer = std_addr_from_c(peer, peer_len);
            |    conn.socket_path_state(local, peer) as c_int
            |}
            """.trimMargin() + "\n",
    )
    logger.lifecycle("Patched quiche source: quiche_conn_path_state FFI export")
}

/**
 * How a server chooses the path of its next packet, and when a path its peer left ends its validation.
 *
 * The edits:
 * - `get_send_path_id` takes a path that owes a PATH_CHALLENGE or PATH_RESPONSE only when its allowance (RFC 9000 section 8.1)
 *   pays for a packet that carries one; it is taken again once more came from it. The allowance itself is untouched.
 * - `MIN_PROBING_SIZE` counts the short header beside the frame and the AEAD tag: 1 byte, an id of up to 20, a packet number
 *   of up to 4.
 * - A path that is neither active nor validated and cannot send another challenge (no destination id, no allowance, or the peer
 *   retired the id it reached the path with) fails, with the event a failed validation has, three probe timeouts after its last
 *   challenge or the last packet received on it, whichever is later (section 8.2.4). `timeout_instant` counts that moment among its timers, `on_timeout` and `send_on_path` act on it. A
 *   peer that comes back to the path is a new address (`socket-failed-path-revalidates`).
 * - A destination id that is retired is let go by every path that uses it, not only the one it is linked to: `on_peer_migrated`
 *   lets two paths share one when the peer has given no spare.
 *
 * Tested by `ChangedAddressVirtualTests`. Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuichePathChoice(sourceDir: File) {
    val marker = "socket-path-choice"
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!pathRs.exists() || !libRs.exists()) return
    if (pathRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name}: a quiche bump or a " +
                    "change to another path patch moved it. Re-fit patchQuichePathChoice and re-verify with " +
                    "ChangedAddressVirtualTests.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        libRs,
        """
        |// PATH_CHALLENGE (9 bytes) + AEAD tag (16 bytes).
        |const MIN_PROBING_SIZE: usize = 25;
        """.trimMargin(),
        """
        |// $marker: a short header (1 byte, a connection id of up to 20, a packet number of up to 4) +
        |// PATH_CHALLENGE (9 bytes) + AEAD tag (16 bytes).
        |const MIN_PROBING_SIZE: usize = 1 + 20 + 4 + 9 + 16;
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |                .filter(|(_, p)| p.active_dcid_seq.is_some())
        |                .filter(|(_, p)| p.probing_required())
        |                .map(|(pid, _)| pid);
        """.trimMargin(),
        """
        |                .filter(|(_, p)| p.active_dcid_seq.is_some())
        |                .filter(|(_, p)| p.probing_required())
        |                // $marker
        |                .filter(|(_, p)| p.socket_may_probe(self.is_server))
        |                .map(|(pid, _)| pid);
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |                .filter_map(|(_, p)| p.recovery.loss_detection_timer())
        |                .min();
        |
        |            let key_update_timer
        """.trimMargin(),
        """
        |                .filter_map(|(_, p)| p.recovery.loss_detection_timer())
        |                .min();
        |
        |            // $marker
        |            let left_path_timer = if self.is_server {
        |                self.paths.socket_left_path_timer()
        |            } else {
        |                None
        |            };
        |
        |            let key_update_timer
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        "            let timers = [self.idle_timer, path_timer, key_update_timer];",
        "            let timers =\n                [self.idle_timer, path_timer, left_path_timer, key_update_timer];",
    )
    replaceOnce(
        libRs,
        """
        |        // Notify timeout events to the application.
        |        self.paths.notify_failed_validations();
        """.trimMargin(),
        """
        |        // $marker
        |        if self.is_server {
        |            self.paths.socket_fail_left_paths(now);
        |        }
        |
        |        // Notify timeout events to the application.
        |        self.paths.notify_failed_validations();
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |        // socket-probe-datagram-carries-handshake: a new datagram may take a packet from any space.
        |        self.socket_datagram_floor = packet::Epoch::Initial;
        """.trimMargin(),
        """
        |        // $marker
        |        if self.is_server {
        |            self.paths.socket_fail_left_paths(now);
        |        }
        |
        |        // socket-probe-datagram-carries-handshake: a new datagram may take a packet from any space.
        |        self.socket_datagram_floor = packet::Epoch::Initial;
        """.trimMargin(),
    )
    replaceOnce(
        pathRs,
        "    failure_notified: bool,\n",
        "    failure_notified: bool,\n\n    // $marker\n    pub socket_last_recv: Option<Instant>,\n",
    )
    replaceOnce(
        pathRs,
        "            failure_notified: false,\n",
        "            failure_notified: false,\n            socket_last_recv: None,\n",
    )
    replaceOnce(
        libRs,
        "        self.paths.get_mut(recv_pid)?.recv_count += 1;\n",
        "        self.paths.get_mut(recv_pid)?.recv_count += 1;\n        // $marker\n" +
            "        self.paths.get_mut(recv_pid)?.socket_last_recv = Some(now);\n",
    )
    replaceOnce(
        libRs,
        """
        |    // socket-server-releases-abandoned-paths: a server retires the destination ID of every path its peer
        """.trimMargin(),
        """
        |    // $marker: a path that shared its destination id with another
        |    // (on_peer_migrated without a spare one) lets it go once the id is
        |    // retired; the active path takes a spare one in its place. Without one it
        |    // shares another path's again, as on_peer_migrated lets it: RFC 9000
        |    // section 9.5 asks for one id for each address, which links nothing here
        |    // that the peer's lack of a spare had not linked before. It keeps the
        |    // shared one until that is retired in turn.
        |    fn socket_drop_retired_dcids(&mut self) -> Result<()> {
        |        let shared = self
        |            .paths
        |            .iter()
        |            .filter_map(|(_, p)| p.active_dcid_seq)
        |            .find(|seq| self.ids.get_dcid(*seq).is_ok());
        |        for (pid, p) in self.paths.iter_mut() {
        |            let Some(seq) = p.active_dcid_seq else {
        |                continue;
        |            };
        |            if self.ids.get_dcid(seq).is_ok() {
        |                continue;
        |            }
        |            if !p.socket_designated_active() {
        |                p.active_dcid_seq = None;
        |                continue;
        |            }
        |            let spare = self.ids.lowest_available_dcid_seq();
        |            p.active_dcid_seq = spare.or(shared);
        |            if let Some(spare) = spare {
        |                self.ids.link_dcid_to_path_id(spare, pid)?;
        |            }
        |        }
        |
        |        Ok(())
        |    }
        |
        |    // socket-server-releases-abandoned-paths: a server retires the destination ID of every path its peer
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |            } else {
        |                path.active_dcid_seq = None;
        |            }
        |        }
        |
        |        Ok(())
        |    }
        """.trimMargin(),
        """
        |            } else {
        |                path.active_dcid_seq = None;
        |            }
        |        }
        |
        |        // $marker
        |        self.socket_drop_retired_dcids()
        |    }
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |                // Propagate error (if any) now...
        |                new_dcid_res?;
        """.trimMargin(),
        """
        |                // $marker
        |                self.socket_drop_retired_dcids()?;
        |
        |                // Propagate error (if any) now...
        |                new_dcid_res?;
        """.trimMargin(),
    )
    replaceOnce(
        pathRs,
        """
        |    /// Returns whether the path is unused.
        |    #[inline]
        |    fn unused(&self) -> bool {
        """.trimMargin(),
        """
        |    // $marker: whether the allowance pays for a packet that carries a
        |    // PATH_CHALLENGE or a PATH_RESPONSE (RFC 9000 section 8.1).
        |    #[inline]
        |    pub fn socket_may_probe(&self, is_server: bool) -> bool {
        |        !is_server ||
        |            self.verified_peer_address ||
        |            self.max_send_bytes >= crate::MIN_PROBING_SIZE
        |    }
        |
        |    // $marker: whether this path is neither active nor validated and
        |    // cannot send another challenge.
        |    fn socket_left_unvalidated(&self) -> bool {
        |        !self.active &&
        |            !self.validated() &&
        |            !self.validation_failed() &&
        |            (self.active_dcid_seq.is_none() ||
        |                self.active_scid_seq.is_none() ||
        |                !self.socket_may_probe(true))
        |    }
        |
        |    // $marker: three probe timeouts after the last challenge this path sent
        |    // and has no answer to, or after the last packet received on it.
        |    fn socket_answer_due(&self) -> Option<Instant> {
        |        self.in_flight_challenges
        |            .iter()
        |            .map(|(_, _, sent)| *sent)
        |            .chain(self.socket_last_recv)
        |            .max()
        |            .map(|last| last + self.recovery.pto() * 3)
        |    }
        |
        |    /// Returns whether the path is unused.
        |    #[inline]
        |    fn unused(&self) -> bool {
        """.trimMargin(),
    )
    replaceOnce(
        pathRs,
        """
        |    /// Notifies all failed validations to the application.
        |    pub fn notify_failed_validations(&mut self) {
        """.trimMargin(),
        """
        |    // $marker: when the validation of the next path the peer left ends.
        |    pub fn socket_left_path_timer(&self) -> Option<Instant> {
        |        if self.paths.len() == 1 {
        |            return None;
        |        }
        |        self.paths
        |            .iter()
        |            .filter(|(_, p)| p.socket_left_unvalidated())
        |            .filter_map(|(_, p)| p.socket_answer_due())
        |            .min()
        |    }
        |
        |    // $marker: ends the validation of the paths the peer left whose
        |    // answer is overdue.
        |    pub fn socket_fail_left_paths(&mut self, now: Instant) {
        |        if self.paths.len() == 1 {
        |            return;
        |        }
        |        let mut failed = false;
        |        for (_, p) in self.paths.iter_mut() {
        |            if p.socket_left_unvalidated() &&
        |                p.socket_answer_due().is_none_or(|due| due <= now)
        |            {
        |                p.received_challenges.clear();
        |                p.in_flight_challenges.clear();
        |                p.challenge_requested = false;
        |                p.on_failed_validation();
        |                failed = true;
        |            }
        |        }
        |        if failed {
        |            self.notify_failed_validations();
        |        }
        |    }
        |
        |    /// Notifies all failed validations to the application.
        |    pub fn notify_failed_validations(&mut self) {
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: a server's path choice, and the end of a left path's validation")
}

/**
 * Make a server buffer the 1-RTT packets that arrive before its handshake completes, and process them once
 * it does, rather than dropping them.
 *
 * **Why.** A client may send 1-RTT data as soon as it has sent its Finished, often in the same datagram.
 * A server cannot read it before its handshake completes (RFC 9001 §5.7: it MUST NOT process 1-RTT packets
 * before then, and MAY buffer them), and quiche dropped it, buffering only 0-RTT packets. When the Finished
 * was lost, the client's request was lost with it from the client's point of view: it came back only on
 * the client's next PTO after the handshake was confirmed, by then backed off by every PTO the lossy
 * handshake had cost. quic-interop-runner `handshakecorruption` with our server against quinn (runs
 * 42326957428 before this change, 42363016612): the request reached the server at 5 s and was dropped,
 * the handshake completed at 17.6 s, quinn's next PTO fell at 30 s, and its 30 s idle timeout fired
 * first. Against quic-go (run 42345499750) the same dropped request left the client waiting on a PTO it
 * never armed. Reproduced by `QuichePatchHandshakeTests.aRequestThatArrivesBeforeTheFinishedIsServedOnceItDoes`.
 *
 * The edit: the existing 0-RTT buffer (`undecryptable_pkts`, `MAX_UNDECRYPTABLE_PACKETS` entries) also takes
 * a server's short-header packets while it is not established; at completion only the 0-RTT entries are
 * cleared; and the existing replay at the end of `recv` replays each buffered packet once it can be read —
 * a 0-RTT one once the 0-RTT key is in, a 1-RTT one once the handshake is complete — keeping the rest.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheEarlyOneRttIsBuffered(sourceDir: File) {
    val marker = "socket-early-one-rtt-is-buffered"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    var text = libRs.readText()
    if (text.contains(marker)) return

    fun edit(
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: an anchor was not found exactly once in quiche's lib.rs — a quiche bump moved it. " +
                    "Re-fit patchQuicheEarlyOneRttIsBuffered (or delete it if quiche now buffers 1-RTT packets " +
                    "that arrive before its handshake completes) and re-verify with " +
                    "QuichePatchHandshakeTests.aRequestThatArrivesBeforeTheFinishedIsServedOnceItDoes. Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        """
        |                if hdr.ty == Type::ZeroRTT &&
        |                    self.undecryptable_pkts.len() < MAX_UNDECRYPTABLE_PACKETS &&
        |                    !self.is_established()
        |                {
        """.trimMargin(),
        """
        |                // $marker: a server's 1-RTT packets too (RFC 9001 §5.7).
        |                if (hdr.ty == Type::ZeroRTT ||
        |                    (hdr.ty == Type::Short && self.is_server)) &&
        |                    self.undecryptable_pkts.len() < MAX_UNDECRYPTABLE_PACKETS &&
        |                    !self.is_established()
        |                {
        """.trimMargin(),
    )
    edit(
        """
        |            // Once the handshake is completed there's no point in processing
        |            // 0-RTT packets anymore, so clear the buffer now.
        |            self.undecryptable_pkts.clear();
        |
        """.trimMargin(),
        """
        |            // Once the handshake is completed there's no point in processing
        |            // 0-RTT packets anymore, so clear the buffer now.
        |            // $marker: keep the 1-RTT ones (short header) for the replay in recv().
        |            self.undecryptable_pkts
        |                .retain(|(pkt, _)| pkt.first().is_some_and(|b| b & 0x80 == 0));
        |
        """.trimMargin(),
    )
    edit(
        """
        |        if self.crypto_ctx[packet::Epoch::Application]
        |            .crypto_0rtt_open
        |            .is_some()
        |        {
        |            while let Some((mut pkt, info)) = self.undecryptable_pkts.pop_front()
        |            {
        |                if let Err(e) = self.recv(&mut pkt, info) {
        |                    self.undecryptable_pkts.clear();
        |
        |                    return Err(e);
        |                }
        |            }
        |        }
        |        Ok(())
        """.trimMargin(),
        """
        |        // $marker: replay each buffered packet once it can be read — a 0-RTT one
        |        // once the 0-RTT key is in, a 1-RTT one once the handshake is complete —
        |        // and keep the rest. The nested recv() replays nothing it cannot read, so
        |        // this cannot recurse without end.
        |        let pending: Vec<_> = self.undecryptable_pkts.drain(..).collect();
        |        for (mut pkt, info) in pending {
        |            let ready = if pkt.first().is_some_and(|b| b & 0x80 == 0) {
        |                self.handshake_completed
        |            } else {
        |                self.crypto_ctx[packet::Epoch::Application]
        |                    .crypto_0rtt_open
        |                    .is_some()
        |            };
        |            if !ready {
        |                self.undecryptable_pkts.push_back((pkt, info));
        |                continue;
        |            }
        |            if let Err(e) = self.recv(&mut pkt, info) {
        |                self.undecryptable_pkts.clear();
        |
        |                return Err(e);
        |            }
        |        }
        |        Ok(())
        """.trimMargin(),
    )
    libRs.writeText(text)
    logger.lifecycle("Patched quiche source: a server buffers 1-RTT packets that arrive before its handshake completes")
}

/**
 * A client keeps the Handshake packets that arrive before it has Handshake keys, and reads them once the
 * ServerHello installs the keys.
 *
 * **Why.** RFC 9000 §5.2.1 and RFC 9001 §4.1.4 let an endpoint buffer packets it cannot decrypt yet; quiche
 * dropped a client's. When only the datagram carrying the ServerHello was lost, the server had to send its
 * whole Handshake flight again after a PTO. In the quic-interop-runner the server's Handshake data reached
 * our client intact 1.1 s before the ServerHello and was dropped, and the handshake failed. Reproduced by
 * `QuichePatchHandshakeTests.aClientReadsTheHandshakePacketsThatArrivedBeforeTheServerHello`.
 *
 * The edit, on [patchQuicheEarlyOneRttIsBuffered]'s buffer (`undecryptable_pkts`): a client that is not
 * established and has no Handshake key keeps a Handshake packet, first come, while fewer than
 * `SOCKET_MAX_EARLY_HANDSHAKE_PACKETS` are kept; the rest are dropped as before. Six: before it validates
 * the client's address a server may send three times what it received (RFC 9000 §8.1), and a client's
 * first flight is one or two 1200-byte Initials, so the server's first flight is at most six datagrams.
 * The replay at the end of `recv` reads each once the Handshake key is in; one that fails to decrypt is
 * dropped there like any other, so nothing kept changes state before its AEAD check. Kept Handshake
 * packets are also discarded with the Handshake keys and when the connection closes. No new state: the
 * count is taken over the buffer, at most `MAX_UNDECRYPTABLE_PACKETS` + 6 entries.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheClientKeepsEarlyHandshakePackets(sourceDir: File) {
    val marker = "socket-client-keeps-early-handshake"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    var text = libRs.readText()
    if (text.contains(marker)) return

    fun edit(
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: an anchor was not found exactly once in quiche's lib.rs — a quiche bump (or a change to " +
                    "patchQuicheEarlyOneRttIsBuffered) moved it. Re-fit patchQuicheClientKeepsEarlyHandshakePackets " +
                    "(or delete it if quiche now buffers a client's early Handshake packets) and re-verify with " +
                    "QuichePatchHandshakeTests.aClientReadsTheHandshakePacketsThatArrivedBeforeTheServerHello. Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        """
        |const MAX_UNDECRYPTABLE_PACKETS: usize = 10;
        |
        """.trimMargin(),
        """
        |const MAX_UNDECRYPTABLE_PACKETS: usize = 10;
        |
        |// $marker: the Handshake packets a client keeps before it has the keys. A
        |// server's flight before address validation is at most 3x the client's one
        |// or two 1200-byte Initials (RFC 9000 §8.1): six datagrams.
        |const SOCKET_MAX_EARLY_HANDSHAKE_PACKETS: usize = 6;
        |
        |// $marker: a v1 long header of type Handshake; neither bit is header-protected.
        |fn socket_is_handshake_pkt(pkt: &[u8]) -> bool {
        |    pkt.first().is_some_and(|b| b & 0xb0 == 0xa0)
        |}
        |
        """.trimMargin(),
    )
    edit(
        """
        |                if (hdr.ty == Type::ZeroRTT ||
        |                    (hdr.ty == Type::Short && self.is_server)) &&
        |                    self.undecryptable_pkts.len() < MAX_UNDECRYPTABLE_PACKETS &&
        |                    !self.is_established()
        |                {
        """.trimMargin(),
        """
        |                // $marker: and a client's Handshake packets before it has
        |                // the keys (RFC 9001 §4.1.4), first come, up to a cap of their own.
        |                let socket_keep = if hdr.ty == Type::Handshake {
        |                    !self.is_server &&
        |                        self.undecryptable_pkts
        |                            .iter()
        |                            .filter(|(p, _)| socket_is_handshake_pkt(p))
        |                            .count() <
        |                            SOCKET_MAX_EARLY_HANDSHAKE_PACKETS
        |                } else {
        |                    (hdr.ty == Type::ZeroRTT ||
        |                        (hdr.ty == Type::Short && self.is_server)) &&
        |                        self.undecryptable_pkts.len() < MAX_UNDECRYPTABLE_PACKETS
        |                };
        |                if socket_keep && !self.is_established() {
        """.trimMargin(),
    )
    edit(
        """
        |            let ready = if pkt.first().is_some_and(|b| b & 0x80 == 0) {
        |                self.handshake_completed
        |            } else {
        """.trimMargin(),
        """
        |            let ready = if pkt.first().is_some_and(|b| b & 0x80 == 0) {
        |                self.handshake_completed
        |            } else if socket_is_handshake_pkt(&pkt) {
        |                // $marker: once the Handshake key is in.
        |                self.crypto_ctx[packet::Epoch::Handshake].crypto_open.is_some()
        |            } else {
        """.trimMargin(),
    )
    edit(
        """
        |        crypto_ctx.clear();
        |        self.pkt_num_spaces[epoch].clear();
        |
        """.trimMargin(),
        """
        |        crypto_ctx.clear();
        |        self.pkt_num_spaces[epoch].clear();
        |
        |        // $marker: Handshake packets kept for keys now gone.
        |        if epoch == packet::Epoch::Handshake {
        |            self.undecryptable_pkts
        |                .retain(|(p, _)| !socket_is_handshake_pkt(p));
        |        }
        |
        """.trimMargin(),
    )
    edit(
        """
        |    fn mark_closed(&mut self) {
        |
        """.trimMargin(),
        """
        |    fn mark_closed(&mut self) {
        |        // $marker: nothing kept can be read once the connection is closed.
        |        self.undecryptable_pkts.clear();
        |
        """.trimMargin(),
    )
    libRs.writeText(text)
    logger.lifecycle("Patched quiche source: a client keeps Handshake packets that arrive before its Handshake keys")
}

/**
 * Keep reading a datagram past a coalesced long-header packet quiche cannot process, instead of dropping
 * the rest of the datagram with it.
 *
 * **Why.** RFC 9000 §12.2: a receiver that fails to process one coalesced packet (keys unavailable or
 * discarded, AEAD failure, a duplicate) still processes the packets after it, and §17.2's Length field
 * says where the next one starts. quiche's `Connection::recv` answered every `Error::Done` from
 * `recv_single` by consuming everything `left` in the datagram. Observed in the quic-interop-runner with
 * quinn as the client: quinn, not yet sure the handshake was confirmed, sent its CONNECTION_CLOSE
 * coalesced as Handshake + 1-RTT (RFC 9000 §10.2.3). Our server had confirmed and discarded its
 * Handshake keys, so the Handshake packet was undecryptable, the 1-RTT packet behind it was dropped too,
 * and the server never saw the close: it retransmitted until its idle timeout. Reproduced by
 * `QuichePatchHandshakeTests.aOneRttPacketBehindAnUndecryptableHandshakePacketIsStillRead` and
 * `QuichePatchHandshakeTests.aCloseBehindAnUndecryptableHandshakePacketClosesTheConnection`.
 *
 * The edit: in `recv`'s `Err(Error::Done)` arm, re-read the unprotected long header of the packet that
 * failed (header protection covers neither the type bits nor the Length) and, for an Initial, 0-RTT or
 * Handshake packet of the connection's version whose Length ends before the datagram does, consume just
 * that packet and go on to the next. Everything else is upstream's behaviour unchanged: a short header
 * has no Length and runs to the end of the datagram, Retry and Version Negotiation packets have none
 * either, and the last packet of a datagram still gets the stateless-reset check. An error other than
 * `Done` still closes the connection.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline): the anchor is the whole upstream
 * arm, so a quiche bump that changes it throws.
 */
fun patchQuicheCoalescedPacketsAfterAnUndecryptableOne(sourceDir: File) {
    val marker = "socket-coalesced-after-undecryptable"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |                Err(Error::Done) => {
        |                    // If the packet can't be processed or decrypted, check if
        |                    // it's a stateless reset.
        |                    if self.is_stateless_reset(&buf[len - left..len]) {
        |                        trace!("{} packet is a stateless reset", self.trace_id);
        |
        |                        self.mark_closed();
        |                    }
        |
        |                    left
        |                },
        |
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the `Err(Error::Done)` arm of Connection::recv was not found exactly once in quiche's " +
                "lib.rs — a quiche bump changed it. If upstream now skips an unprocessable coalesced packet by " +
                "its Length (RFC 9000 §12.2), DELETE patchQuicheCoalescedPacketsAfterAnUndecryptableOne and KEEP " +
                "QuichePatchHandshakeTests.aOneRttPacketBehindAnUndecryptableHandshakePacketIsStillRead; otherwise " +
                "re-fit the anchor.",
        )
    }
    libRs.writeText(
        text.replace(
            anchor,
            """
            |                Err(Error::Done) => {
            |                    // $marker: RFC 9000 §12.2 has a receiver go on to
            |                    // the packets coalesced after one it cannot process. A
            |                    // long header's Length (not header-protected) says where
            |                    // the next starts; a short header runs to the end.
            |                    let dcid_len = self.source_id().len();
            |                    let version = self.version;
            |                    let skip = {
            |                        let mut b =
            |                            octets::OctetsMut::with_slice(&mut buf[len - left..len]);
            |                        match Header::from_bytes(&mut b, dcid_len) {
            |                            Ok(hdr)
            |                                if hdr.ty != Type::Short &&
            |                                    hdr.ty != Type::Retry &&
            |                                    hdr.ty != Type::VersionNegotiation &&
            |                                    hdr.version == version =>
            |                                b.get_varint()
            |                                    .ok()
            |                                    .and_then(|l| usize::try_from(l).ok())
            |                                    .and_then(|l| b.off().checked_add(l)),
            |                            _ => None,
            |                        }
            |                    };
            |
            |                    match skip.filter(|&n| n > 0 && n < left) {
            |                        Some(n) => {
            |                            trace!(
            |                                "{} skipped unprocessable coalesced packet len={}",
            |                                self.trace_id,
            |                                n
            |                            );
            |
            |                            n
            |                        },
            |
            |                        None => {
            |                            // If the packet can't be processed or decrypted, check if
            |                            // it's a stateless reset.
            |                            if self.is_stateless_reset(&buf[len - left..len]) {
            |                                trace!("{} packet is a stateless reset", self.trace_id);
            |
            |                                self.mark_closed();
            |                            }
            |
            |                            left
            |                        },
            |                    }
            |                },
            |
            """.trimMargin(),
        ),
    )
    logger.lifecycle("Patched quiche source: a datagram is read past a coalesced packet that cannot be processed")
}

/**
 * Discard any patches a previous build left in the quiche clone, so the marker-guarded edits below
 * always run against pristine upstream text.
 *
 * `git reset --hard` on the shallow clone: tracked files go back to the tag, untracked ones (notably
 * `target/`, the cargo build cache this directory is cached for) are left alone. A non-git tree, or a
 * git that fails for any reason, is left as-is — the patches' own `missingAnchor` guards still catch a
 * tree they cannot apply to, which is the behaviour this replaces rather than removes.
 */
fun resetQuicheSourceToPristine(sourceDir: File) {
    if (!sourceDir.resolve(".git").exists()) return
    // A reset must only ever touch this clone. A broken, copied or half-written `.git` makes plain git
    // walk up to the enclosing socket worktree and `reset --hard` THAT, wiping uncommitted work. So git is
    // pinned to this clone's own `.git` and work tree, may not search above it, and the top level it
    // reports must be this directory before anything is reset.
    val canonical = sourceDir.canonicalFile

    fun pinned(vararg args: String): ProcessBuilder =
        ProcessBuilder(listOf("git", *args)).directory(canonical).also {
            it.environment()["GIT_DIR"] = File(canonical, ".git").path
            it.environment()["GIT_WORK_TREE"] = canonical.path
            it.environment()["GIT_CEILING_DIRECTORIES"] = (canonical.parentFile ?: canonical).path
        }
    val top =
        runCatching {
            val p = pinned("rev-parse", "--show-toplevel").redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out =
                p.inputStream
                    .bufferedReader()
                    .readText()
                    .trim()
            if (p.waitFor() == 0) File(out).canonicalFile else null
        }.getOrNull()
    if (top != canonical) {
        logger.warn(
            "quiche: not resetting ${sourceDir.name}: git resolves it to ${top ?: "no repository"}, not itself. Remove the directory to re-clone.",
        )
        return
    }
    val rc =
        pinned("reset", "--hard", "HEAD")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor()
    if (rc != 0) {
        logger.warn(
            "quiche: could not reset ${sourceDir.name} to pristine (git exit $rc). The marker-guarded " +
                "patches will still refuse to apply to a tree they do not fit, so this is not silently " +
                "unsafe — but a stale clone may fail the build until it is removed.",
        )
    }
}

/**
 * Pin the `boring` / `boring-sys` crates quiche's workspace resolves to [version].
 *
 * quiche accepts `boring` 4.19 through 5.x and ships no lockfile, so an unpinned build takes whatever
 * crates.io has newest. The boring crate is the BoringSSL of every self-contained libquiche (Apple,
 * Android, Windows, the Linux fallback), while the Linux external build links the canonical
 * boringssl-kmp bundle, which is boring-sys 4.22.0's BoringSSL. Pinning keeps every platform on that
 * one BoringSSL: the 5.x line changes TLS behaviour (post-quantum key shares by default, so a
 * ClientHello that spans several Initial packets) and would make the self-contained builds diverge
 * from Linux. Moving to 5.x is a move of the canonical bundle and this pin together.
 *
 * Loud on drift: a manifest whose `boring` requirement is not the anchored one throws.
 */
fun patchQuicheBoringCratePin(
    sourceDir: File,
    version: String,
) {
    val cargoToml = sourceDir.resolve("Cargo.toml")
    if (!cargoToml.exists()) return
    val text = cargoToml.readText()
    val marker = "socket-boring-crate-pin"
    if (text.contains(marker)) return
    val anchor =
        """
        |boring = { version = ">=4.19, <6" }
        |boring-sys = { version = ">=4.19, <6" }
        """.trimMargin()
    if (!text.contains(anchor)) {
        throw GradleException(
            "$marker: quiche's workspace Cargo.toml no longer declares `$anchor`. A quiche bump changed the " +
                "boring requirement — re-fit patchQuicheBoringCratePin, and check that the pinned boring " +
                "($version) is still inside the new range and still matches the canonical Linux BoringSSL.",
        )
    }
    val replacement =
        """
        |# $marker: every platform's BoringSSL is boring-sys $version's (the canonical Linux bundle's).
        |boring = { version = "=$version" }
        |boring-sys = { version = "=$version" }
        """.trimMargin()
    cargoToml.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche Cargo.toml: boring / boring-sys pinned to =$version")
}

/**
 * Patch quiche's build.rs so a `boringssl-boring-crate` **staticlib** doesn't double-bundle
 * BoringSSL.
 *
 * quiche's `build.rs` emits `cargo:rustc-link-lib=static=ssl` + `=crypto` under
 * `boringssl-boring-crate`, and `boring-sys` ALSO emits those directives (it built the archives).
 * For a `staticlib` output rustc bundles each named static lib into libquiche.a — so BoringSSL lands
 * TWICE (every symbol has two definitions). A cdylib/bin link dedups the `-l` flags so it's fine, but
 * our JNI shim (`--whole-archive libquiche.a`) and the Apple K/N link (`-force_load`) force every
 * member in → "duplicate symbol" (ChaCha20_ctr32, TLS_server_method, bssl::CERT::~CERT()…).
 *
 * Neutralize quiche's redundant emission (boring-sys' is sufficient) so libquiche.a carries BoringSSL
 * exactly once. The emission sits behind a `cfg!(feature = "boringssl-boring-crate")` evaluated when
 * the build script runs, so the edit is inert on the external `ffi,qlog` path. Idempotent (guarded by
 * a marker comment); a missing anchor throws, because a silent no-op here is a staticlib carrying
 * BoringSSL twice and a duplicate-symbol failure at a link far from the cause.
 */
fun patchQuicheBuildRsForBoringCrate(sourceDir: File) {
    val buildRs = sourceDir.resolve("quiche/src/build.rs")
    if (!buildRs.exists()) return
    val text = buildRs.readText()
    if (text.contains("socket-dedup-boringssl")) return // already patched

    val original =
        """
        |        println!("cargo:rustc-link-lib=static=ssl");
        |        println!("cargo:rustc-link-lib=static=crypto");
        """.trimMargin()
    if (text.split(original).size != 2) {
        throw GradleException(
            "socket-dedup-boringssl: quiche/src/build.rs does not emit the boring-crate `static=ssl` / " +
                "`static=crypto` link directives exactly once. A quiche bump reshaped that block — re-fit " +
                "patchQuicheBuildRsForBoringCrate, or delete it if quiche no longer re-emits what boring-sys does.",
        )
    }

    val replacement =
        """
        |        // socket-dedup-boringssl: boring-sys already emits `static=ssl` / `static=crypto`;
        |        // quiche re-emitting them double-bundles BoringSSL into the staticlib (duplicate symbols
        |        // under --whole-archive / -force_load). Dropped so libquiche.a carries BoringSSL once.
        """.trimMargin()
    buildRs.writeText(text.replace(original, replacement))
    logger.lifecycle("Patched quiche build.rs: de-duplicated boring-crate BoringSSL static link")
}

/**
 * Make a packet carrying a **retired** Destination CID a *discard* rather than a connection-killing
 * error (DitchOoM/socket#437 residue).
 *
 * `get_or_create_recv_path_id()` resolves the packet's DCID against the CID table and maps a miss to
 * `Error::InvalidState`. `recv()` has exactly two dispositions for a `recv_single` failure:
 * `Error::Done` — drop the packet and carry on — and *everything else*, which does
 * `self.close(false, e.to_wire(), b"")`. `InvalidState.to_wire()` is PROTOCOL_VIOLATION (0x0a), so a
 * single unrecognised DCID kills an otherwise healthy connection.
 *
 * That is reachable in normal operation, not just under attack. After a path migration the peer
 * retires the CID it used on the old path (RFC 9000 §9.5), but packets it already sent on that path
 * are still in flight. The RETIRE_CONNECTION_ID travels the NEW path, which is typically the faster
 * one — a Wi-Fi path at 35ms RTT overtaking cellular at ~80ms one-way — so the retirement is
 * processed BEFORE the packets it invalidates arrive. Every one of those then lands here.
 *
 * RFC 9000 §5.2 (Matching Packets to Connections) is explicit about the required behaviour:
 *
 * > Packets that are matched to an existing connection are discarded if the packets are inconsistent
 * > with the state of that connection.
 *
 * Discarded — not answered with a CONNECTION_CLOSE. `Error::Done` is quiche's own spelling of
 * "discard this packet": the same arm already absorbs undecryptable packets, and it still runs the
 * stateless-reset check on the way out.
 *
 * **Measured, both ends, on real hardware.** A 116-minute Wi-Fi↔cellular walk (Samsung SM-F956U1
 * against a public server) killed 2 of 11 migrations this way, and a forced-handoff run reproduced it
 * again after #441: the server's qlog shows `retire_connection_id(seq=3)` received at t=138636.973
 * and `connection_close error_code=10` sent at t=138641.894 — 5ms later, with no `packet_received`
 * between them, because the packet that caused it failed before quiche could log it.
 *
 * #441 (`ServerConnectionRegistry` unrouting retired SCIDs) narrows this window but cannot close it:
 * quiche retires the CID synchronously inside `recv()`, while the routing table learns of it one
 * cross-coroutine hop later. Any packet arriving inside that hop is still routed into quiche. This
 * patch removes the failure mode rather than shrinking the window, and — unlike #441 — it also
 * protects our **client** against third-party quiche servers, which no change to our server can.
 *
 * Only one call site (`recv_single`), so the widened disposition cannot leak into another path.
 *
 * Reproduced by `QuichePatchRetiredIdDropTests.aPacketBearingARetiredIdFromAnAddressTheServerDoesNotHoldIsDroppedAndBothEndsStayOpen`
 * (red with this patch and [patchQuicheRetiredScidStillReceivedOnAHeldPath], which rewrites the same lookup, left out).
 *
 * Idempotent and loud in both directions (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheRetiredCidRecvIsDrop(sourceDir: File) {
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return

    val text = libRs.readText()
    if (text.contains("socket-retired-cid-recv-is-drop")) return // already patched

    val anchor =
        """
        |        let (in_scid_seq, mut in_scid_pid) =
        |            ids.find_scid_seq(dcid).ok_or(Error::InvalidState)?;
        """.trimMargin()

    if (!text.contains(anchor)) {
        throw GradleException(
            "socket-retired-cid-recv-is-drop (DitchOoM/socket#437): the find_scid_seq miss in " +
                "get_or_create_recv_path_id was not found. A quiche bump moved or reshaped it — possibly " +
                "fixing this upstream, which is the outcome we want. If the miss now yields Error::Done (or " +
                "is otherwise non-fatal): DELETE this patch and its call site, and KEEP the regression guard " +
                "that outlives it — a held-back in-flight 1RTT packet delivered after the peer retires its " +
                "CID, asserting the connection survives. Otherwise re-fit the anchor and re-verify with that " +
                "guard before shipping. See https://github.com/DitchOoM/socket/issues/445",
        )
    }

    val replacement =
        """
        |        // socket-retired-cid-recv-is-drop (DitchOoM/socket#437): a DCID this connection no
        |        // longer recognises means the packet is inconsistent with connection state, which
        |        // RFC 9000 §5.2 says to DISCARD. InvalidState instead reaches recv()'s catch-all,
        |        // which closes the connection with PROTOCOL_VIOLATION (InvalidState.to_wire()) —
        |        // so one reordered packet from a path the peer just migrated away from kills a
        |        // healthy connection. Error::Done is quiche's own "drop this packet" disposition.
        |        let (in_scid_seq, mut in_scid_pid) =
        |            ids.find_scid_seq(dcid).ok_or(Error::Done)?;
        """.trimMargin()

    libRs.writeText(text.replaceFirst(anchor, replacement))
}

/**
 * Make sure quiche never has a NEW_CONNECTION_ID queued for a source connection ID the peer has retired.
 *
 * **The defect.** quiche keeps the sequence numbers of the source IDs it still has to advertise in a
 * queue (`ConnectionIdentifiers::advertise_new_scid_seqs`). Two things put a number there and neither
 * asks whether the ID still exists: issuing a new ID, and declaring lost a packet that carried a
 * NEW_CONNECTION_ID (`Frame::NewConnectionId` in the loss handler re-queues it). A RETIRE_CONNECTION_ID
 * from the peer removes the ID (`retire_scid`) but leaves its number in the queue. `send_single` then
 * builds the frame for the head of the queue with `get_new_connection_id_frame_for(seq)?`, which answers
 * `InvalidState` for a missing ID, and the `?` returns that out of `send()`. The head never leaves the
 * queue, so every later `quiche_conn_send` fails the same way: the connection sends nothing at all, not
 * even an ACK, while `recv()` keeps accepting the peer's packets, until the idle timer ends it.
 *
 * **Seen in the quic-interop-runner** (`handshakeloss` and `handshakecorruption`, client against quinn,
 * run 41385368697): a packet carrying our NEW_CONNECTION_ID frames for IDs 1 to 3 was declared lost, and
 * quinn, which had received those IDs (that packet or another copy of its frames), retired them: in the `handshakeloss` trace the ACK that
 * declared the loss and the RETIRE_CONNECTION_ID frames arrived in the same packet, in the
 * `handshakecorruption` trace the retirement arrived 30 ms before the loss. Either way the client's qlog
 * has no `packet_sent` from then until `connection_closed` 30 s later, across a dozen ack-eliciting
 * packets from quinn.
 *
 * quiche moves a lost packet's frames into the queue only when it next builds a packet, so the loss
 * writer is the one both traces hit: it re-queues only an ID that is still live. RFC 9000 §19.15/§19.16: a
 * retired ID is never used again, so advertising it again is pointless as well as fatal here.
 *
 * A second edit, which took a retired ID's number out of the queue in `retire_scid`, is not carried: it
 * matters only when the frames stay queued because the congestion window left after a loss is narrower than
 * a NEW_CONNECTION_ID frame, and with the window cut as quiche cuts it, the narrowest a pair can stage is
 * 532 bytes, so no test could ever go red without it.
 *
 * Regression guards in `QuichePatchCidRetirementTests`: with this patch reverted alone these go red
 * (`quiche_conn_send` answering -6, InvalidState):
 * `theClientKeepsSendingAfterThePeerRetiresIdsItHadQueuedToAdvertiseAgain` (the `handshakeloss` order),
 * `theClientKeepsSendingWhenAPacketAdvertisingIdsThePeerAlreadyRetiredIsSentAgain` (the `handshakecorruption`
 * order) and `theClientKeepsSendingWhenThePeerRetiresIdsQueuedBehindAFullCongestionWindow`.
 * Upstream at the time of writing has the same code. Idempotent and loud in both directions (the
 * [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheRetiredScidIsNotAdvertised(sourceDir: File) {
    val marker = "socket-retired-scid-is-not-advertised"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return

    fun missingAnchor(what: String): Nothing =
        throw GradleException(
            "$marker: $what was not found. A quiche bump moved or reshaped it — possibly fixing this " +
                "upstream (a retired source connection id left queued for NEW_CONNECTION_ID makes every " +
                "send() fail with InvalidState). If upstream fixed it: DELETE this patch and its call site, " +
                "and KEEP the QuichePatchCidRetirementTests.theClientKeepsSending* tests, the regression guards. " +
                "Otherwise re-fit the anchor and re-run those tests before shipping.",
        )

    // A lost NEW_CONNECTION_ID is sent again only for an id that is still live — the peer
    // may have retired it after receiving the very packet we have now declared lost.
    val libText = libRs.readText()
    if (!libText.contains(marker)) {
        val anchor =
            """
            |                    frame::Frame::NewConnectionId { seq_num, .. } => {
            |                        self.ids.mark_advertise_new_scid_seq(seq_num, true);
            |                    },
            """.trimMargin()
        if (libText.split(anchor).size != 2) missingAnchor("the NEW_CONNECTION_ID arm of the loss handler (quiche/src/lib.rs)")
        val replacement =
            """
            |                    frame::Frame::NewConnectionId { seq_num, .. } => {
            |                        // $marker: not for an id the peer has
            |                        // already retired; see cid.rs retire_scid.
            |                        if self.ids.get_scid(seq_num).is_ok() {
            |                            self.ids.mark_advertise_new_scid_seq(seq_num, true);
            |                        }
            |                    },
            """.trimMargin()
        libRs.writeText(libText.replaceFirst(anchor, replacement))
    }
    logger.lifecycle("Patched quiche source: a retired source connection id is never advertised again")
}

/**
 * Make `new_scid` with retire_if_needed refuse at quiche's capacity BEFORE it raises Retire Prior To.
 *
 * **The defect.** cid.rs `new_scid` sets `retire_prior_to = lowest_usable_scid_seq + 1` and only then inserts the id,
 * and the insert fails `IdLimit` once quiche holds `2 * limit - 1` of our ids (the most it tracks while the peer has not
 * yet retired what Retire Prior To asked for). The refused id leaves Retire Prior To raised with no id issued: the next
 * NEW_CONNECTION_ID asks the peer to retire an id we did not mean to give up (the carrying path's), and a second refusal
 * can raise it past every live id, after which the peer's RETIRE_CONNECTION_ID fails `retire_scid`'s
 * `lowest_usable_scid_seq()?` with InvalidState and quiche closes the connection.
 *
 * Regression guards in `QuichePatchNewScidCapacityTests`, red with this patch reverted. Upstream at the time of writing
 * has the same code. Idempotent and loud in both directions.
 */
fun patchQuicheNewScidChecksCapacityFirst(sourceDir: File) {
    val marker = "socket-new-scid-capacity-first"
    val cidRs = sourceDir.resolve("quiche/src/cid.rs")
    if (!cidRs.exists()) return
    val text = cidRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |            // We need to retire the lowest one.
        |            self.retire_prior_to = self.lowest_usable_scid_seq()? + 1;
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the Retire Prior To raise in cid.rs new_scid was not found exactly once. A quiche bump moved it — " +
                "possibly fixing this upstream (a new_scid refused at capacity leaving Retire Prior To raised). If upstream " +
                "checks the capacity first: DELETE this patch and its call site, and KEEP QuichePatchNewScidCapacityTests. " +
                "Otherwise re-fit the anchor and re-run those tests.",
        )
    }
    val replacement =
        """
        |            // $marker: at the capacity of ids quiche tracks, refuse before
        |            // raising Retire Prior To, so a refused id asks the peer for nothing.
        |            if self.scids.len() >= self.scids.capacity {
        |                return Err(Error::IdLimit);
        |            }
        |
        """.trimMargin() + "\n" + anchor
    cidRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: new_scid refuses at capacity before raising Retire Prior To")
}

/**
 * Export `quiche_conn_socket_own_ids`: what a client decides a push-out of its own source ids on, read from quiche rather
 * than mirrored. One `u64`: the sequence of our id the active path receives on (bits 0-19, known when bit 60 is set), the
 * lowest id Retire Prior To would ask for next (bits 20-39, known when bit 61 is set), how many of our ids no path uses
 * and no Retire Prior To covers (bits 40-55), and whether quiche holds as many of our ids as it can (bit 62). A sequence
 * past 20 bits reads as not known.
 *
 * Two edits: `socket_spare_scids` and `socket_scids_full` on cid.rs `ConnectionIdentifiers`, and the export. Idempotent and
 * loud in both directions.
 */
fun patchQuicheOwnIdsFfi(sourceDir: File) {
    val marker = "socket-own-ids"
    val cidRs = sourceDir.resolve("quiche/src/cid.rs")
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!cidRs.exists() || !ffiRs.exists()) return
    val cidText = cidRs.readText()
    if (!cidText.contains(marker)) {
        val anchor = "    pub fn available_scids(&self) -> usize {"
        if (cidText.split(anchor).size != 2) {
            throw GradleException("$marker: `$anchor` not found exactly once in quiche/src/cid.rs — re-fit patchQuicheOwnIdsFfi.")
        }
        val helpers =
            """
            |    /// $marker: our ids no path uses and no Retire Prior To covers.
            |    pub fn socket_spare_scids(&self) -> usize {
            |        self.scids
            |            .iter()
            |            .filter(|e| e.path_id.is_none() && e.seq >= self.retire_prior_to)
            |            .count()
            |    }
            |
            |    /// $marker: whether quiche holds as many of our ids as it can.
            |    pub fn socket_scids_full(&self) -> bool {
            |        self.scids.len() >= self.scids.capacity
            |    }
            |
            """.trimMargin() + "\n" + anchor
        cidRs.writeText(cidText.replaceFirst(anchor, helpers))
    }
    val ffiText = ffiRs.readText()
    if (!ffiText.contains(marker)) {
        if (ffiText.contains("quiche_conn_socket_own_ids")) {
            throw GradleException("$marker: ffi.rs already exports quiche_conn_socket_own_ids. DELETE patchQuicheOwnIdsFfi.")
        }
        val export =
            """
            |
            |// $marker: the facts a client's push-out of its own ids is decided on, packed.
            |#[no_mangle]
            |pub extern "C" fn quiche_conn_socket_own_ids(conn: &Connection) -> u64 {
            |    const SEQ_MASK: u64 = (1 << 20) - 1;
            |    let mut packed: u64 = 0;
            |    if let Some(seq) = conn.paths.get_active().ok().and_then(|p| p.active_scid_seq) {
            |        if seq <= SEQ_MASK {
            |            packed |= seq | (1 << 60);
            |        }
            |    }
            |    if let Ok(seq) = conn.ids.lowest_usable_scid_seq() {
            |        if seq <= SEQ_MASK {
            |            packed |= (seq << 20) | (1 << 61);
            |        }
            |    }
            |    packed |= (std::cmp::min(conn.ids.socket_spare_scids(), 0xFFFF) as u64) << 40;
            |    if conn.ids.socket_scids_full() {
            |        packed |= 1 << 62;
            |    }
            |    packed
            |}
            """.trimMargin()
        ffiRs.appendText("\n" + export + "\n")
    }
    logger.lifecycle("Patched quiche source: quiche_conn_socket_own_ids FFI export")
}

/**
 * A path with PMTU discovery sends its first probe once it has sent twenty times its largest probe size (29040 bytes
 * at 1452), rather than as soon as the handshake is confirmed; until then quiche sizes that path's datagrams, its
 * congestion window and its DATAGRAM-frame room by the 1200 bytes it sends.
 *
 * **Why.** Upstream probes every connection at confirmation: 1452 bytes of padding a short exchange never earns back,
 * and on a server the first 1-RTT datagram, ahead of HANDSHAKE_DONE and the session ticket. The quic-interop-runner's
 * `zerortt` allows a client 5000 bytes of 1-RTT payload over two connections; two probes alone are 2688 of them.
 * Its second connection sends 15.9 kB in all, so the threshold stands well clear of it, and by construction a probe is
 * at most a twentieth of what its path has sent. The count is the path's own `sent_bytes`, so it covers streams,
 * DATAGRAM frames and acknowledgements alike, and a path migrated to earns its probe again.
 *
 * Three edits. pmtud.rs: `Pmtud` holds `released`, which `should_probe` requires and `release_after` sets from the
 * path's sent bytes. lib.rs `send_on_path`: each send offers the path's count, and while probing waits sets recovery's
 * datagram size to the current PMTU. Upstream sets it to the probe size from handshake completion, which only suits a
 * probe about to leave: held there, the window would count datagrams larger than the path sends and
 * `dgram_max_writable_len` would promise room no packet has.
 *
 * What is unchanged: a probe is still padding, the datagram size still grows only when a probe is acknowledged, and a
 * lost probe is still retried and searched below as upstream does.
 *
 * Regression guards: `QuichePatchPmtudTests`. Idempotent and loud on drift.
 */
fun patchQuichePmtudWaitsForBulk(sourceDir: File) {
    val marker = "socket-pmtud-waits-for-bulk"
    val pmtudRs = sourceDir.resolve("quiche/src/pmtud.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!pmtudRs.exists() || !libRs.exists()) return
    val pmtudText = pmtudRs.readText()
    val libText = libRs.readText()
    if (pmtudText.contains(marker) && libText.contains(marker)) return

    fun String.patched(
        file: String,
        anchor: String,
        replacement: String,
    ): String {
        if (split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lineSequence().first()}` not found exactly once in quiche/src/$file — a quiche " +
                    "bump moved it, or upstream now defers its PMTU probes. Re-fit or DELETE patchQuichePmtudWaitsForBulk; " +
                    "KEEP QuichePatchPmtudTests.",
            )
        }
        return replace(anchor, replacement)
    }

    val threshold = "const MIN_PLPMTU: usize = crate::MIN_CLIENT_INITIAL_LEN;\n"
    val field = "    max_probes: u8,\n}\n"
    val gate = "        !self.in_flight &&\n            self.pmtu.is_none() &&\n"
    val methods = "    /// Sets the PMTUD probe size.\n"
    pmtudRs.writeText(
        pmtudText
            .patched(
                "pmtud.rs",
                threshold,
                threshold +
                    """
                    |
                    |/// $marker: a path probes once it has sent this many times its largest
                    |/// probe size, so a probe is at most a twentieth of what the path sent.
                    |const PROBE_AFTER_PROBES: u64 = 20;
                    """.trimMargin() + "\n",
            ).patched(
                "pmtud.rs",
                field,
                """
                |    max_probes: u8,
                |
                |    /// $marker: whether the path has sent enough for probing to start.
                |    released: bool,
                |}
                """.trimMargin() + "\n",
            ).patched(
                "pmtud.rs",
                gate,
                "        self.released &&\n            !self.in_flight &&\n            self.pmtu.is_none() &&\n",
            ).patched(
                "pmtud.rs",
                methods,
                """
                |    /// $marker: probing starts once the path has sent `sent_bytes`.
                |    pub fn release_after(&mut self, sent_bytes: u64) {
                |        if sent_bytes >=
                |            PROBE_AFTER_PROBES * self.maximum_supported_mtu as u64
                |        {
                |            self.released = true;
                |        }
                |    }
                |
                |    /// $marker: whether probing has started.
                |    pub fn is_released(&self) -> bool {
                |        self.released
                |    }
                |
                """.trimMargin() + "\n" + methods,
            ),
    )
    val send =
        "        // Increase the maximum datagram size for a PMTUD probe.\n" +
            "        if let Some(pmtud) = send_path.pmtud.as_mut() {\n"
    libRs.writeText(
        libText.patched(
            "lib.rs",
            send,
            send +
                """
                |            // $marker: probing starts once the path has sent bulk; until
                |            // then recovery counts the datagrams the path sends.
                |            pmtud.release_after(send_path.sent_bytes);
                |            if !pmtud.is_released() &&
                |                send_path.recovery.max_datagram_size() !=
                |                    pmtud.get_current_mtu()
                |            {
                |                send_path
                |                    .recovery
                |                    .pmtud_update_max_datagram_size(pmtud.get_current_mtu());
                |            }
                |
                """.trimMargin() + "\n",
        ),
    )
    logger.lifecycle("Patched quiche source: a path's PMTU probes wait until it has sent bulk")
}

/**
 * A path's PMTU discovery probes up to the larger of the endpoint's advertised receive size (`max_udp_payload_size`) and
 * its send size, capped by what the peer advertises it receives; upstream probes up to the smaller of the two local
 * sizes and ignores the peer's.
 *
 * **Why.** The core advertises its path's interface ceiling (8972 bytes on a 9000-byte MTU) as its receive size and
 * keeps its send size at the options' 1452. quiche sends that send size, unprobed, on every path it opens without
 * discovery (a migrated-to path, a server's view of a client that moved), so it must stay a size every path carries;
 * only the path that discovers may grow, and its first probe asks for the whole ceiling (the optimistic search of
 * pmtud.rs), so a jumbo path is found in one round trip. Capped by the peer's `max_udp_payload_size`: a probe the peer
 * drops by its own advertised limit only costs three lost probes and a longer search.
 *
 * Two edits. path.rs `Path::new`: the probe ceiling is `max(receive, send)`, at most 16383 (quiche's own cap on a
 * datagram, `max_send_udp_payload_size()`). pmtud.rs: `cap_maximum_supported_mtu`, which lib.rs
 * `process_peer_transport_params` calls with the peer's size before it sizes the active path's recovery.
 *
 * What is unchanged: a lost probe is still not congestion (recovery counts it apart), the search after a lost ceiling
 * probe is upstream's, and with equal receive and send sizes (every caller but the core's jumbo paths) the ceiling is
 * upstream's.
 *
 * Regression guards: `QuichePatchPmtudCeilingTests`. Idempotent and loud on drift.
 */
fun patchQuichePmtudProbesToReceiveCeiling(sourceDir: File) {
    val marker = "socket-pmtud-probes-to-receive-ceiling"
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    val pmtudRs = sourceDir.resolve("quiche/src/pmtud.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!pathRs.exists() || !pmtudRs.exists() || !libRs.exists()) return
    val texts = listOf(pathRs, pmtudRs, libRs).map { it.readText() }
    if (texts.all { it.contains(marker) }) return

    fun String.patched(
        file: String,
        anchor: String,
        replacement: String,
    ): String {
        if (split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lineSequence().first()}` not found exactly once in quiche/src/$file — a quiche " +
                    "bump moved it. Re-fit or DELETE patchQuichePmtudProbesToReceiveCeiling; KEEP QuichePatchPmtudCeilingTests.",
            )
        }
        return replace(anchor, replacement)
    }

    val ceiling =
        """                let maximum_supported_mtu: usize = std::cmp::min(
                    // if the max_udp_payload_size doesn't fit into a usize, then
                    // max_send_udp_payload_size must be smaller so use that
                    c.local_transport_params
                        .max_udp_payload_size
                        .try_into()
                        .unwrap_or(c.max_send_udp_payload_size),
                    c.max_send_udp_payload_size,
                );
"""
    pathRs.writeText(
        texts[0].patched(
            "path.rs",
            ceiling,
            """                // $marker: up to what this endpoint receives,
                // which may exceed what it sends unprobed.
                let maximum_supported_mtu: usize = std::cmp::max(
                    c.local_transport_params
                        .max_udp_payload_size
                        .try_into()
                        .unwrap_or(c.max_send_udp_payload_size)
                        .min(16383),
                    c.max_send_udp_payload_size,
                );
""",
        ),
    )
    val methods = "    /// Returns the PMTUD probe size.\n"
    pmtudRs.writeText(
        texts[1].patched(
            "pmtud.rs",
            methods,
            """    /// $marker: the peer receives no datagram larger than `cap`.
    pub fn cap_maximum_supported_mtu(&mut self, cap: usize) {
        let cap = std::cmp::max(cap, MIN_PLPMTU);
        if cap < self.maximum_supported_mtu {
            self.maximum_supported_mtu = cap;
            self.probe_size = std::cmp::min(self.probe_size, cap);
        }
    }

""" + methods,
        ),
    )
    val peer = "        active_path.recovery.update_max_ack_delay(max_ack_delay);\n"
    libRs.writeText(
        texts[2].patched(
            "lib.rs",
            peer,
            peer +
                """
        // $marker: no probe past what the peer receives.
        if let Some(pmtud) = active_path.pmtud.as_mut() {
            pmtud.cap_maximum_supported_mtu(
                peer_params.max_udp_payload_size.try_into().unwrap_or(usize::MAX),
            );
        }
""",
        ),
    )
    logger.lifecycle("Patched quiche source: PMTU discovery probes up to the receive ceiling, capped by the peer's")
}

/**
 * Make removing an id that is not in quiche's connection-id set answer "not there" (`Ok(None)`) before
 * it asks whether the set is down to its last id.
 *
 * **The defect.** `BoundedConnectionIdSeqs::remove(seq)` (cid.rs) refuses with `OutOfIdentifiers` whenever
 * the set holds a single id, without looking at `seq`. `retire_scid` — the RETIRE_CONNECTION_ID handler —
 * already treats an absent id as nothing to do (`if let Some(e) = self.scids.remove(seq)? { … } else
 * { None }`), but never gets that far: once the peer has retired every id but one, a RETIRE_CONNECTION_ID
 * repeating any of them fails, and `recv()` closes the connection with PROTOCOL_VIOLATION
 * (`OutOfIdentifiers.to_wire()`). RFC 9000 §13.3 retransmits RETIRE_CONNECTION_ID like any frame, so a
 * repeat arriving after the first copy took effect is ordinary; the handler's real guards — a sequence
 * number we never issued, and retiring the id the packet itself was sent to — are unchanged.
 *
 * **Seen in the quic-interop-runner** (`handshakeloss` and `handshakecorruption`, client against quinn,
 * run 41433270213): we had issued ids 0–4; one quinn packet carried RETIRE_CONNECTION_ID 1, 2, 3, 0 and 1
 * again, and the client answered with CONNECTION_CLOSE 0x0a.
 *
 * The removal of the last id that IS present still refuses, so `retire_dcid`'s "cannot retire the last
 * destination id" contract stands; an absent destination id now reaches `retire_dcid`'s own
 * `ok_or(InvalidState)` instead of `OutOfIdentifiers`, which the driver treats the same (best-effort).
 *
 * Regression guard, outliving this patch:
 * `QuichePatchCidRetirementTests.aRepeatedRetirementOfAnIdTheClientAlreadyRetiredLeavesItOpen`. Upstream at the
 * time of writing has the same code. Idempotent and loud in both directions.
 */
fun patchQuicheRepeatedRetirementIsIgnored(sourceDir: File) {
    val marker = "socket-repeated-retirement-is-ignored"
    val cidRs = sourceDir.resolve("quiche/src/cid.rs")
    if (!cidRs.exists()) return
    val text = cidRs.readText()
    if (text.contains(marker)) return

    val anchor =
        """
        |    fn remove(&mut self, seq: u64) -> Result<Option<ConnectionIdEntry>> {
        |        if self.inner.len() <= 1 {
        |            return Err(Error::OutOfIdentifiers);
        |        }
        |
        |        Ok(self
        |            .inner
        |            .iter()
        |            .position(|e| e.seq == seq)
        |            .and_then(|index| self.inner.remove(index)))
        |    }
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: BoundedConnectionIdSeqs::remove in quiche/src/cid.rs was not found. A quiche bump moved " +
                "or reshaped it — possibly fixing this upstream (a repeated RETIRE_CONNECTION_ID with one id " +
                "left closes the connection with PROTOCOL_VIOLATION). If upstream fixed it: DELETE this patch " +
                "and its call site, and KEEP QuichePatchCidRetirementTests.aRepeatedRetirementOfAnIdTheClientAlreadyRetiredLeavesItOpen. " +
                "Otherwise re-fit the anchor and re-run that test before shipping.",
        )
    }
    val replacement =
        """
        |    fn remove(&mut self, seq: u64) -> Result<Option<ConnectionIdEntry>> {
        |        // $marker: an id that is not here is "nothing removed"
        |        // whatever is left. Refusing it as OutOfIdentifiers made a repeated RETIRE_CONNECTION_ID —
        |        // legal, frames are retransmitted — close the connection once one id was left.
        |        let index = match self.inner.iter().position(|e| e.seq == seq) {
        |            Some(index) => index,
        |            None => return Ok(None),
        |        };
        |
        |        if self.inner.len() <= 1 {
        |            return Err(Error::OutOfIdentifiers);
        |        }
        |
        |        Ok(self.inner.remove(index))
        |    }
        """.trimMargin()
    cidRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: a repeated retirement of an id already retired is ignored")
}

/**
 * Patch quiche so a transport parameter whose value cannot be read is a TRANSPORT_PARAMETER_ERROR (RFC 9000 §7.4, §18).
 *
 * **The defect.** `TransportParams::decode` reads each value with `?` on `octets`, so a value cut short (a
 * `max_idle_timeout` that is the first two bytes of a four-byte integer, a 15-byte `stateless_reset_token`) surfaces as
 * `BufferTooShort`, which `Error::to_wire` maps to PROTOCOL_VIOLATION (0xa). The peer is told the wrong error.
 *
 * **The fix.** `decode` becomes a wrapper over the original body (renamed `decode_params`) that reports every failure of
 * it as `InvalidTransportParam`. Every failure of the body is a malformed or forbidden parameter, so none is hidden. Runs
 * once a handshake, not a packet.
 *
 * Regression guard, outliving this patch: the h3spec transport row "a parameter value is malformed" in
 * `H3SpecTransportRows` (`:quic-quiche` coreTest). Idempotent and loud in both directions.
 */
fun patchQuicheMalformedTransportParamIsInvalid(sourceDir: File) {
    val marker = "socket-malformed-transport-param-is-invalid"
    val tpRs = sourceDir.resolve("quiche/src/transport_params.rs")
    if (!tpRs.exists()) return
    val text = tpRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |    pub(crate) fn decode(
        |        buf: &[u8], is_server: bool, unknown_size: Option<usize>,
        |    ) -> Result<TransportParams> {
        |        let mut params = octets::Octets::with_slice(buf);
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: TransportParams::decode in quiche/src/transport_params.rs was not found exactly once. A quiche bump " +
                "moved or reshaped it, possibly fixing this upstream (a cut-short parameter value closing with " +
                "PROTOCOL_VIOLATION). If upstream fixed it: DELETE this patch and its call site, and KEEP the h3spec " +
                "transport row. Otherwise re-fit the anchor.",
        )
    }
    val replacement =
        """
        |    pub(crate) fn decode(
        |        buf: &[u8], is_server: bool, unknown_size: Option<usize>,
        |    ) -> Result<TransportParams> {
        |        // $marker: a value that cannot be read is a malformed parameter (RFC 9000 section 7.4),
        |        // not the BufferTooShort the reader raises, which closes with PROTOCOL_VIOLATION.
        |        TransportParams::decode_params(buf, is_server, unknown_size)
        |            .map_err(|_| Error::InvalidTransportParam)
        |    }
        |
        |    fn decode_params(
        |        buf: &[u8], is_server: bool, unknown_size: Option<usize>,
        |    ) -> Result<TransportParams> {
        |        let mut params = octets::Octets::with_slice(buf);
        """.trimMargin()
    tpRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: a transport parameter value that cannot be read is TRANSPORT_PARAMETER_ERROR")
}

/**
 * Patch quiche so a server that rejects the transport parameters in a client's first Initial says so (RFC 9000 §7.4, §10.2).
 *
 * **The defect.** `recv` closes the connection on a packet-processing error with `close(false, e.to_wire(), b"")`, and
 * `close` ends the connection at once, writing nothing, when `recv_count == 0` (no packet processed yet; the rule keeps a
 * server from answering junk). The transport parameters ride in the ClientHello, in the first Initial: the packet is
 * decrypted and its CRYPTO frame read when the parameters are found invalid, but `recv_count` is only raised after the
 * frames are processed, so a client that sent a forbidden or out-of-range parameter is never told why. 11 h3spec cases.
 *
 * **The fix.** When `recv` is about to close on `InvalidTransportParam`, the packet that carried the parameters has
 * decrypted, so it is counted first and the close is written like any other. Only that error is affected: junk that does
 * not decrypt never reaches it, and every other first-packet failure keeps its silence. An error path, never a per-packet cost.
 *
 * Regression guard, outliving this patch: the transport-parameter rows of `H3SpecTransportRows` (`:quic-quiche` coreTest).
 * Idempotent and loud in both directions.
 */
fun patchQuicheTransportParamErrorIsClosed(sourceDir: File) {
    val marker = "socket-transport-param-error-is-closed"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |                Err(e) => {
        |                    // In case of error processing the incoming packet, close
        |                    // the connection.
        |                    self.close(false, e.to_wire(), b"").ok();
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the error arm of Connection::recv in quiche/src/lib.rs was not found exactly once. A quiche bump moved " +
                "or reshaped it, possibly fixing this upstream (a server telling a client its transport parameters are " +
                "invalid). If upstream fixed it: DELETE this patch and its call site, and KEEP the h3spec transport rows. " +
                "Otherwise re-fit the anchor.",
        )
    }
    val replacement =
        """
        |                Err(e) => {
        |                    // $marker: the packet that carried the invalid parameters decrypted, so it
        |                    // counts, and the close is written (RFC 9000 section 7.4) instead of dropped with no packet.
        |                    if matches!(e, Error::InvalidTransportParam) {
        |                        self.recv_count += 1;
        |                    }
        |
        |                    // In case of error processing the incoming packet, close
        |                    // the connection.
        |                    self.close(false, e.to_wire(), b"").ok();
        """.trimMargin()
    libRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: a first Initial with invalid transport parameters is answered with a close")
}

/**
 * Patch quiche so a frame cut short is a FRAME_ENCODING_ERROR (RFC 9000 §12.4, §19, §20.1).
 *
 * **The defect.** `Frame::from_bytes` reads each field with `?`, so a STREAM frame promising more data than the packet
 * holds, a cut varint or a short ACK range surfaces as `BufferTooShort`, which `Error::to_wire` maps to
 * PROTOCOL_VIOLATION (0xa). RFC 9000 §12.4 requires FRAME_ENCODING_ERROR (0x7) for a frame that is malformed.
 *
 * **The fix.** `recv_single` reports a failure of `Frame::from_bytes` that is `BufferTooShort` as `InvalidFrame`; every other
 * error passes. The mapping runs only when a frame fails to parse, never on a parsed one.
 *
 * Regression guard, outliving this patch: the h3spec transport row "a frame is cut short". Idempotent and loud in both
 * directions.
 */
fun patchQuicheTruncatedFrameIsFrameEncodingError(sourceDir: File) {
    val marker = "socket-truncated-frame-is-frame-encoding-error"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor = "            let frame = frame::Frame::from_bytes(&mut payload, hdr.ty)?;\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the `Frame::from_bytes` call in recv_single in quiche/src/lib.rs was not found exactly once. A quiche bump " +
                "moved or reshaped it, possibly fixing this upstream (a truncated frame closing with FRAME_ENCODING_ERROR). " +
                "If upstream fixed it: DELETE this patch and its call site, and KEEP the h3spec transport row. Otherwise re-fit the anchor.",
        )
    }
    val replacement =
        """
        |            // $marker: a frame that runs past the packet is malformed (RFC 9000 section 12.4).
        |            let frame = frame::Frame::from_bytes(&mut payload, hdr.ty)
        |                .map_err(|e| match e {
        |                    Error::BufferTooShort => Error::InvalidFrame,
        |                    e => e,
        |                })?;
        |
        """.trimMargin()
    libRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: a truncated frame closes with FRAME_ENCODING_ERROR")
}

/**
 * Patch quiche so a packet whose reserved bits are not zero closes the connection with PROTOCOL_VIOLATION (RFC 9000 §17.2,
 * §17.3.1: "after removing both packet and header protection").
 *
 * **The defect.** quiche never looks at the reserved bits (0x0c in a long header, 0x18 in a short one) of a packet it has
 * unprotected, so a peer that sets them is answered as if it had not.
 *
 * **The fix.** `recv_single` keeps the first byte `decrypt_hdr` has written back (header protection removed) and, once
 * `decrypt_pkt` has authenticated the packet, closes with `InvalidPacket` (PROTOCOL_VIOLATION on the wire) if a reserved bit
 * is set. The check follows the AEAD, so a forged or corrupted packet is still dropped silently as before, never a way to
 * close a connection. Cost: one byte load, one mask and a never-taken branch a packet (see docs/perf-log.md for the A/B).
 *
 * Regression guard, outliving this patch: the two reserved-bits h3spec transport rows. Idempotent and loud in both directions.
 */
fun patchQuicheReservedBitsMustBeZero(sourceDir: File) {
    val marker = "socket-reserved-bits-must-be-zero"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val hdrAnchor =
        """
        |        packet::decrypt_hdr(&mut b, &mut hdr, aead).map_err(|e| {
        |            drop_pkt_on_err(e, self.recv_count, self.is_server, &self.trace_id)
        |        })?;
        |
        """.trimMargin()
    val pktAnchor =
        """
        |        let mut payload = packet::decrypt_pkt(
        |            &mut b,
        |            pn,
        |            pn_len,
        |            payload_len,
        |            aead,
        |        )
        |        .map_err(|e| {
        |            drop_pkt_on_err(e, self.recv_count, self.is_server, &self.trace_id)
        |        })?;
        |
        """.trimMargin()
    if (text.split(hdrAnchor).size != 2 || text.split(pktAnchor).size != 2) {
        throw GradleException(
            "$marker: the `decrypt_hdr` and `decrypt_pkt` calls in recv_single in quiche/src/lib.rs were not each found " +
                "exactly once. A quiche bump moved or reshaped them, possibly checking reserved bits upstream. If upstream " +
                "fixed it: DELETE this patch and its call site, and KEEP the h3spec transport rows. Otherwise re-fit the anchors.",
        )
    }
    val hdrReplacement =
        hdrAnchor +
            """
            |        // $marker: the first byte with header protection removed.
            |        let first_byte = b.buf()[0];
            |
            """.trimMargin()
    val pktReplacement =
        pktAnchor +
            """
            |        // $marker: reserved bits are zero in an authenticated packet (RFC 9000 sections 17.2, 17.3.1).
            |        let reserved_bits = if hdr.ty == Type::Short { 0x18 } else { 0x0c };
            |
            |        if first_byte & reserved_bits != 0 {
            |            return Err(Error::InvalidPacket);
            |        }
            |
            """.trimMargin()
    libRs.writeText(text.replaceFirst(hdrAnchor, hdrReplacement).replaceFirst(pktAnchor, pktReplacement))
    logger.lifecycle("Patched quiche source: a packet with a reserved bit set closes with PROTOCOL_VIOLATION")
}

/**
 * Patch quiche so an ACK frame is a PROTOCOL_VIOLATION also when this endpoint has sent nothing yet in that packet number
 * space (RFC 9000 §13.1: "An endpoint SHOULD treat receipt of an acknowledgment for a packet it did not send as a
 * connection error of type PROTOCOL_VIOLATION").
 *
 * **The defect.** The check in `recv_single`'s ACK arm reads `largest_tx_pkt_num.is_some_and(|sent| sent < largest_acked)`.
 * A space in which nothing has been sent has `None`, so `is_some_and` is false and any ACK passes: the one acknowledgement
 * that is certainly for a packet never sent. It is reachable by an honest-looking peer on a clean path: a client puts its
 * first 1-RTT packet in the same datagram as its Finished, and a server sends nothing in 1-RTT until `send` runs after that
 * datagram, so the 1-RTT packet is read while the server's Application space is still empty. h3spec's "ACK for a packet never
 * sent" forges an ACK for packet 1000000 into every 1-RTT packet its client builds: when the first one is read before the
 * server's first 1-RTT send, it slips through, and the connection closes only when a later forged packet arrives after
 * the server has sent. `AckForUnsentPacketTests` reproduces the first packet being accepted (and the close one packet
 * later); that this order produced the one CI failure (run 50115681062) is inferred, not seen: the lane kept no server
 * evidence, so `run-h3spec.sh` now keeps one trace per connection.
 *
 * **The fix.** `None` counts as "nothing sent", so the ACK is rejected with `InvalidAckRange`, which closes with
 * PROTOCOL_VIOLATION (the same error the arm returns today). One `Option` combinator changes; no cost per packet.
 *
 * Regression guard, outliving this patch: `AckForUnsentPacketTests` and the "ACK for a packet never sent" h3spec row.
 * Idempotent and loud in both directions.
 */
fun patchQuicheAckBeforeAnySendIsAnError(sourceDir: File) {
    val marker = "socket-ack-before-any-send"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |                    if self.pkt_num_spaces[epoch]
        |                        .largest_tx_pkt_num
        |                        .is_some_and(|largest_sent| largest_sent < largest_acked)
        |                    {
        |
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the `largest_tx_pkt_num.is_some_and(|largest_sent| largest_sent < largest_acked)` check of the ACK arm " +
                "in quiche/src/lib.rs was not found exactly once. A quiche bump moved it, possibly rejecting an ACK in a space " +
                "that has sent nothing. If upstream fixed it: DELETE this patch and its call site, and KEEP AckForUnsentPacketTests. " +
                "Otherwise re-fit the anchor.",
        )
    }
    val replacement =
        """
        |                    // $marker: a space that has sent nothing has no largest packet number, and an ACK for it is for
        |                    // a packet never sent too (RFC 9000 section 13.1).
        |                    if self.pkt_num_spaces[epoch]
        |                        .largest_tx_pkt_num
        |                        .map_or(true, |largest_sent| largest_sent < largest_acked)
        |                    {
        |
        """.trimMargin()
    libRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: an ACK in a space that has sent nothing closes with PROTOCOL_VIOLATION")
}

/**
 * Patch quiche so a close sent before anything else has been sent goes out in an Initial packet.
 *
 * **The defect.** `write_pkt_type` writes a transport CONNECTION_CLOSE in the highest epoch the TLS state has keys for (a
 * Handshake packet, then a 1-RTT copy, while unconfirmed). A server that refuses a ClientHello (invalid transport
 * parameters, RFC 9000 §7.4) has derived those keys but sent nothing: the client holds the Initial keys only, so it cannot
 * read the close (RFC 9000 §10.2.3 asks for the highest level the peer is known to hold). And the seal cannot be made at
 * all: quiche numbers packets across every space, BoringCrypto's `seal` is primed with counter 0 and refuses a repeat, so
 * the first packet a connection sends can only be sealed in the Initial space, whose key is primed the same way but whose
 * packet is pn 0 by construction. A Handshake or 1-RTT first packet fails with `CryptoFail`, never leaving.
 *
 * **The fix.** While no packet has been sent (`next_pkt_num == 0`) and the Initial keys exist, the close is an Initial packet.
 *
 * Regression guard, outliving this patch: `QuicheFirstPacketRefusedTests` and the transport-parameter rows of
 * `H3SpecTransportRows`. Applied after [patchQuicheCloseBeforeConfirmationAlsoInOneRtt], whose edits to `write_pkt_type` it
 * sits above. Idempotent and loud in both directions.
 */
fun patchQuicheFirstCloseIsInitial(sourceDir: File) {
    val marker = "socket-first-close-is-initial"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |        // On error send packet in the latest epoch available, but only send
        |        // 1-RTT ones when the handshake is completed.
        |        if self
        |            .local_error
        |            .as_ref()
        |            .is_some_and(|conn_err| !conn_err.is_app)
        |        {
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the error branch of Connection::write_pkt_type in quiche/src/lib.rs was not found exactly once. A quiche " +
                "bump moved or reshaped it, possibly fixing this upstream (a close before the first packet). If upstream fixed " +
                "it: DELETE this patch and its call site, and KEEP the h3spec transport rows. Otherwise re-fit the anchor.",
        )
    }
    val replacement =
        anchor +
            """
            |            // $marker: nothing has been sent, so the peer holds Initial keys only, and a
            |            // first packet in another space cannot be sealed (pn 0 repeats the key's priming counter).
            |            if self.next_pkt_num == 0 &&
            |                self.crypto_ctx[packet::Epoch::Initial].has_keys()
            |            {
            |                return Ok(Type::Initial);
            |            }
            |
            """.trimMargin()
    libRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: a close before any packet was sent goes out in an Initial packet")
}

/**
 * Patch quiche so a transport CONNECTION_CLOSE sent **before the handshake is confirmed** also goes out
 * in a 1-RTT packet, beside the Handshake packet quiche already sends.
 *
 * **Why.** quiche's `write_pkt_type` downgrades a close to the Handshake level while its own handshake is
 * unconfirmed, and sends exactly one CONNECTION_CLOSE (the frame arms the draining timer, after which
 * `send_single` writes nothing). A client is unconfirmed from the moment its handshake completes until
 * the server's HANDSHAKE_DONE arrives — one round trip later — while the server confirmed when the
 * client's Finished arrived and discarded its Handshake keys then (RFC 9001 §4.9.2). A client that closes
 * inside that round trip therefore sends its only CONNECTION_CLOSE in a packet the server can no longer
 * decrypt: the server never learns the connection ended and keeps it — and every handler on it — until
 * its idle timeout. Measured on JVM loopback under load (`quiche_conn_peer_error` still null 5 s after
 * the client closed, the server retransmitting into the void) and reproduced deterministically by
 * `QuichePatchHandshakeTests.aClientThatClosesBeforeItsHandshakeIsConfirmedStillClosesTheServer`.
 *
 * RFC 9000 §10.2.3 allows exactly this: prior to confirmation "another CONNECTION_CLOSE frame MAY be sent
 * in a packet that uses a lower packet protection level". Sending both covers both peers: one that has
 * confirmed reads the 1-RTT copy, one still waiting on our Finished reads the Handshake copy.
 *
 * The edit: after the Handshake copy is written, `send` ends that datagram, the next `send` lets one
 * more through the draining gates, `write_pkt_type` answers 1-RTT for it, and writing it retires the
 * allowance. The copy must not be coalesced behind the Handshake packet: quiche's `recv` drops the rest of
 * a datagram once a packet in it fails to decrypt, which is exactly what the Handshake one does at a
 * confirmed peer. Only transport closes with 1-RTT keys in hand are affected; an application close
 * already rides 1-RTT.
 *
 * **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline): the marker
 * returns early, and a moved or upstream-fixed anchor throws rather than silently no-opping.
 */
fun patchQuicheCloseBeforeConfirmationAlsoInOneRtt(sourceDir: File) {
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return

    var text = libRs.readText()
    if (text.contains("socket-close-before-confirmation")) return // already patched

    fun edit(
        anchor: String,
        replacement: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "socket-close-before-confirmation: an anchor was not found exactly once in quiche's lib.rs. A " +
                    "quiche bump moved or reshaped the close path — possibly sending a pre-confirmation " +
                    "CONNECTION_CLOSE at 1-RTT upstream, which is the outcome we want. If so, DELETE this patch " +
                    "and KEEP QuichePatchHandshakeTests.aClientThatClosesBeforeItsHandshakeIsConfirmedStillClosesTheServer; " +
                    "otherwise re-fit the anchor and re-verify with that test. Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        "\n    handshake_confirmed: bool,\n",
        "\n    handshake_confirmed: bool,\n\n" +
            "    // socket-close-before-confirmation: the 1-RTT copy of a pre-confirmation close is written.\n" +
            "    socket_close_short_sent: bool,\n",
    )
    edit(
        "\n            handshake_confirmed: false,\n",
        "\n            handshake_confirmed: false,\n\n            socket_close_short_sent: false,\n",
    )
    edit(
        """
        |                    packet::Epoch::Application => return Ok(Type::Handshake),
        """.trimMargin(),
        """
        |                    // socket-close-before-confirmation: the Handshake copy first; once it is
        |                    // written (draining armed), one 1-RTT copy for a peer that has confirmed.
        |                    packet::Epoch::Application =>
        |                        return Ok(if self.socket_close_short_due() {
        |                            Type::Short
        |                        } else {
        |                            Type::Handshake
        |                        }),
        """.trimMargin(),
    )
    edit(
        """
        |    fn write_pkt_type(&self, send_pid: usize) -> Result<Type> {
        """.trimMargin(),
        """
        |    // socket-close-before-confirmation: a transport close sent in a Handshake packet before the
        |    // handshake is confirmed, with 1-RTT keys in hand, still owes its one 1-RTT copy.
        |    fn socket_close_short_due(&self) -> bool {
        |        self.draining_timer.is_some() &&
        |            !self.socket_close_short_sent &&
        |            !self.handshake_confirmed &&
        |            self.local_error.as_ref().is_some_and(|e| !e.is_app) &&
        |            self.handshake.write_level() == crypto::Level::OneRTT
        |    }
        |
        |    fn write_pkt_type(&self, send_pid: usize) -> Result<Type> {
        """.trimMargin(),
    )
    edit(
        """
        |        now: Instant,
        |    ) -> Result<(Type, usize)> {
        |        if out.is_empty() {
        |            return Err(Error::BufferTooShort);
        |        }
        |
        |        if self.is_draining() {
        |            return Err(Error::Done);
        |        }
        """.trimMargin(),
        """
        |        now: Instant,
        |    ) -> Result<(Type, usize)> {
        |        if out.is_empty() {
        |            return Err(Error::BufferTooShort);
        |        }
        |
        |        // socket-close-before-confirmation: the one packet a pre-confirmation close still owes.
        |        if self.is_draining() && !self.socket_close_short_due() {
        |            return Err(Error::Done);
        |        }
        """.trimMargin(),
    )
    edit(
        """
        |                    if push_frame_to_pkt!(b, frames, frame, left) {
        |                        let pto = path.recovery.pto();
        |                        self.draining_timer = Some(now + (pto * 3));
        |
        |                        ack_eliciting = true;
        """.trimMargin(),
        """
        |                    if push_frame_to_pkt!(b, frames, frame, left) {
        |                        let pto = path.recovery.pto();
        |                        self.draining_timer = Some(now + (pto * 3));
        |
        |                        // socket-close-before-confirmation: the 1-RTT copy is the last one.
        |                        if pkt_type == Type::Short {
        |                            self.socket_close_short_sent = true;
        |                        }
        |
        |                        ack_eliciting = true;
        """.trimMargin(),
    )
    edit(
        """
        |        to: Option<SocketAddr>,
        |    ) -> Result<(usize, SendInfo)> {
        |        if out.is_empty() {
        |            return Err(Error::BufferTooShort);
        |        }
        |
        |        if self.is_closed() || self.is_draining() {
        |            return Err(Error::Done);
        |        }
        """.trimMargin(),
        """
        |        to: Option<SocketAddr>,
        |    ) -> Result<(usize, SendInfo)> {
        |        if out.is_empty() {
        |            return Err(Error::BufferTooShort);
        |        }
        |
        |        // socket-close-before-confirmation: the datagram carrying the 1-RTT copy.
        |        if self.is_closed() || (self.is_draining() && !self.socket_close_short_due()) {
        |            return Err(Error::Done);
        |        }
        """.trimMargin(),
    )
    edit(
        """
        |            done += written;
        |            left -= written;
        |
        """.trimMargin(),
        """
        |            done += written;
        |            left -= written;
        |
        |            // socket-close-before-confirmation: the 1-RTT copy leaves in a datagram of its own. A
        |            // receiver drops the rest of a datagram once one packet in it fails to decrypt, so
        |            // coalesced behind a Handshake packet the peer can no longer read it would be lost too.
        |            if self.socket_close_short_due() {
        |                break;
        |            }
        |
        """.trimMargin(),
    )
    libRs.writeText(text)
}

/**
 * Patch quiche so a closing connection chooses a handshake packet number space (Initial or Handshake) only for the
 * ACK it owes there.
 *
 * A closing endpoint sends only its CONNECTION_CLOSE (RFC 9000 §10.2.1): `send_single` writes no CRYPTO frame, no
 * retransmission and no PING while closing, and in a handshake space a closing connection's packet carries at most an
 * ACK. `write_pkt_type` still chose such a space for CRYPTO data waiting, for frames counted lost or for a PTO probe
 * owed. A probe is paid off only by an ack-eliciting packet, which an ACK is not, so a client that closed with an
 * application error while its Handshake probe was owed answered every `send` with another ACK-only Handshake packet,
 * each a datagram of its own, and its 1-RTT close never left: it sent as fast as it was driven until its idle timeout,
 * and the server, which had discarded its Handshake keys, ended on its own idle timer. With nothing owed but CRYPTO
 * data the packet was empty, `send` answered done, and the close never left either.
 *
 * The edit: in `write_pkt_type`'s scan of the spaces, a closing connection takes a handshake space only when an ACK
 * is owed in it, and otherwise moves on to the 1-RTT space its application close rides. A transport close is chosen
 * before the scan and is untouched.
 *
 * Reproduced by `QuichePatchHandshakeTests.aClientThatClosesWhileAHandshakeProbeIsOwedSendsItsCloseAndStops`.
 *
 * **Idempotent and loud on drift** (the [patchQuicheForCallerClock] discipline): the marker returns early, and a
 * moved anchor throws rather than silently no-opping.
 */
fun patchQuicheClosingSendsNoProbes(sourceDir: File) {
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return

    val text = libRs.readText()
    if (text.contains("socket-closing-sends-no-probes")) return // already patched

    val anchor =
        """
        |            // Only send packets in a space when we have the send keys for it.
        |            if crypto_ctx.crypto_seal.is_none() {
        |                continue;
        |            }
        |
        |            // We are ready to send data for this packet number space.
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "socket-closing-sends-no-probes: the anchor was not found exactly once in quiche's lib.rs. A quiche bump " +
                "reshaped write_pkt_type's scan of the packet number spaces. Re-fit the anchor and re-verify with " +
                "QuichePatchHandshakeTests.aClientThatClosesWhileAHandshakeProbeIsOwedSendsItsCloseAndStops. Anchor:\n$anchor",
        )
    }
    val replacement =
        """
        |            // Only send packets in a space when we have the send keys for it.
        |            if crypto_ctx.crypto_seal.is_none() {
        |                continue;
        |            }
        |
        |            // socket-closing-sends-no-probes: a closing connection writes only an ACK in a handshake space, so
        |            // only an ACK owed there chooses it; CRYPTO data, lost frames and probes would take every packet.
        |            if self.local_error.is_some() && epoch != packet::Epoch::Application {
        |                if pkt_space.ready() {
        |                    return Ok(Type::from_epoch(epoch));
        |                }
        |
        |                continue;
        |            }
        |
        |            // We are ready to send data for this packet number space.
        """.trimMargin()
    libRs.writeText(text.replace(anchor, replacement))
    logger.lifecycle("Patched quiche source: a closing connection chooses a handshake space only for the ACK it owes")
}

/**
 * Patch quiche so an unvalidated server pads every datagram that carries an Initial packet to 1200 bytes within its
 * anti-amplification budget, and charges that padding against the budget.
 *
 * Before it validates the client's address a server sends at most three times the bytes it received (RFC 9000 §8.1);
 * quiche keeps what is left of that as the path's `max_send_bytes`. A datagram carrying an ack-eliciting Initial packet
 * is at least 1200 bytes (RFC 9000 §14.1). `send_on_path` caps a datagram at the budget, but only `send_single`
 * subtracts from it, and only the bytes of the packets it writes. The zeros `send_on_path` then appends to reach 1200
 * bytes were sent and never charged: a server whose flight and PTO probes were lost sent 4.5 times what it received in
 * the quic-interop-runner `handshakeloss` test against lsquic. And with less than 1200 bytes of budget left it still
 * wrote an Initial datagram, padded only as far as the budget reached.
 *
 * The edits, in `send_on_path`: an unvalidated server with less than 1200 bytes of budget sends nothing when its next
 * packet is an Initial, and waits for the client's next datagram to raise the budget; the padding it appends is
 * subtracted from `max_send_bytes`, and the budget running out there is counted as `send_single` counts it. A datagram
 * that starts with at least 1200 bytes of budget always pads to 1200.
 *
 * Reproduced by `QuichePatchHandshakeTests.anUnvalidatedServerPadsItsInitialDatagramsWithinThreeTimesWhatItReceived`.
 *
 * **Idempotent and loud on drift** (the [patchQuicheForCallerClock] discipline): the marker returns early, and a
 * moved anchor throws rather than silently no-opping.
 */
fun patchQuicheInitialPaddingWithinAmplificationBudget(sourceDir: File) {
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return

    var text = libRs.readText()
    val marker = "socket-initial-padding-within-amplification"
    if (text.contains(marker)) return // already patched

    fun edit(
        anchor: String,
        replacement: String,
        what: String,
    ) {
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: the anchor was not found exactly once in quiche's lib.rs. A quiche bump reshaped " +
                    "send_on_path's $what. Re-fit the anchor and re-verify with " +
                    "QuichePatchHandshakeTests.anUnvalidatedServerPadsItsInitialDatagramsWithinThreeTimesWhatItReceived. " +
                    "Anchor:\n$anchor",
            )
        }
        text = text.replace(anchor, replacement)
    }

    edit(
        """
        |        if !send_path.verified_peer_address && self.is_server {
        |            left = cmp::min(left, send_path.max_send_bytes);
        |        }
        """.trimMargin(),
        """
        |        if !send_path.verified_peer_address && self.is_server {
        |            left = cmp::min(left, send_path.max_send_bytes);
        |        }
        |
        |        // socket-initial-padding-within-amplification: a datagram carrying an Initial is padded to 1200 bytes, so
        |        // an unvalidated server whose budget cannot pay for that waits for the client's next datagram.
        |        if !send_path.verified_peer_address &&
        |            self.is_server &&
        |            left < MIN_CLIENT_INITIAL_LEN &&
        |            matches!(self.write_pkt_type(send_pid), Ok(Type::Initial))
        |        {
        |            self.last_tx_data = self.tx_data;
        |
        |            return Err(Error::Done);
        |        }
        """.trimMargin(),
        "amplification limit",
    )
    edit(
        """
        |            // Fill padding area with null bytes, to avoid leaking information
        |            // in case the application reuses the packet buffer.
        |            out[done..done + pad_len].fill(0);
        |
        |            done += pad_len;
        |        }
        """.trimMargin(),
        """
        |            // Fill padding area with null bytes, to avoid leaking information
        |            // in case the application reuses the packet buffer.
        |            out[done..done + pad_len].fill(0);
        |
        |            done += pad_len;
        |
        |            // socket-initial-padding-within-amplification: the padding leaves in the datagram, so it is charged
        |            // against the anti-amplification budget as the packets' own bytes are.
        |            let path = self.paths.get_mut(send_pid)?;
        |            let had_send_budget = path.max_send_bytes > 0;
        |            path.max_send_bytes = path.max_send_bytes.saturating_sub(pad_len);
        |            if self.is_server &&
        |                !path.verified_peer_address &&
        |                had_send_budget &&
        |                path.max_send_bytes == 0
        |            {
        |                self.amplification_limited_count =
        |                    self.amplification_limited_count.saturating_add(1);
        |            }
        |        }
        """.trimMargin(),
        "Initial padding",
    )
    libRs.writeText(text)
    logger.lifecycle("Patched quiche source: an unvalidated server pads its Initial datagrams within its amplification budget")
}

/**
 * Receive a packet that bears a source connection id the peer has retired when it arrives on a 4-tuple
 * quiche still holds, instead of dropping it.
 *
 * After a client moves, the peer retires the id its packets on the left path carried, and that
 * RETIRE_CONNECTION_ID travels the new path. When the new path is the faster one it arrives first, quiche
 * removes the id, and the peer's last packets on the left path then miss the id lookup in
 * `get_or_create_recv_path_id` and are dropped (`socket-retired-cid-recv-is-drop`). A peer that cannot
 * declare a left path's packets lost (stock quiche) never resends what they carried.
 *
 * The edits: `ConnectionIdentifiers` keeps the ids the peer retired, the newest `2 * source_conn_id_limit`
 * of them, and a packet whose id is among them is received on the path its 4-tuple names. Nothing else
 * follows from it: no path is created for such a packet and no id is linked. A retired id on a new
 * 4-tuple is still dropped, and every packet still has to decrypt.
 *
 * Reproduced by `QuichePatchCidRetirementTests.packetsOnASlowerLeftPathAreReceivedAfterThePeerRetiresTheirConnectionId`.
 * Applied after [patchQuicheRetiredCidRecvIsDrop] and [patchQuicheRetiredScidIsNotAdvertised], whose edits
 * its anchors include. Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheRetiredScidStillReceivedOnAHeldPath(sourceDir: File) {
    val marker = "socket-retired-scid-still-received"
    val cidRs = sourceDir.resolve("quiche/src/cid.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!cidRs.exists() || !libRs.exists()) return
    if (cidRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name}: a quiche bump " +
                    "moved it. Re-fit patchQuicheRetiredScidStillReceivedOnAHeldPath, or delete it if quiche now " +
                    "receives a packet bearing a just-retired id on a path it holds. Either way keep " +
                    "QuichePatchCidRetirementTests.packetsOnASlowerLeftPathAreReceivedAfterThePeerRetiresTheirConnectionId.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        cidRs,
        "    retired_scids: VecDeque<ConnectionId<'static>>,\n",
        "    retired_scids: VecDeque<ConnectionId<'static>>,\n\n" +
            "    /// $marker: source ids the peer retired, newest last, so a packet already in flight on a path\n" +
            "    /// quiche still holds is received rather than dropped.\n" +
            "    socket_retired_scids_seen: VecDeque<ConnectionId<'static>>,\n",
    )
    replaceOnce(
        cidRs,
        "            self.retired_scids.push_back(e.cid);\n",
        "            // $marker\n" +
            "            self.socket_retired_scids_seen.push_back(e.cid.clone());\n" +
            "            while self.socket_retired_scids_seen.len() > 2 * self.source_conn_id_limit {\n" +
            "                self.socket_retired_scids_seen.pop_front();\n" +
            "            }\n" +
            "            self.retired_scids.push_back(e.cid);\n",
    )
    replaceOnce(
        cidRs,
        "    pub fn find_scid_seq(\n",
        "    /// $marker: whether [scid] is one of ours the peer retired.\n" +
            "    pub fn socket_was_retired(&self, scid: &ConnectionId) -> bool {\n" +
            "        self.socket_retired_scids_seen.iter().any(|c| c == scid)\n" +
            "    }\n\n" +
            "    pub fn find_scid_seq(\n",
    )
    replaceOnce(
        libRs,
        "        let (in_scid_seq, mut in_scid_pid) =\n            ids.find_scid_seq(dcid).ok_or(Error::Done)?;\n",
        "        // $marker: a packet bearing an id the peer just retired, on a path\n" +
            "        // quiche holds, is the peer's packet on that path; anywhere else it is dropped.\n" +
            "        let (in_scid_seq, mut in_scid_pid) = match ids.find_scid_seq(dcid) {\n" +
            "            Some(found) => found,\n" +
            "            None => match recv_pid {\n" +
            "                Some(recv_pid) if ids.socket_was_retired(dcid) => return Ok(recv_pid),\n" +
            "                _ => return Err(Error::Done),\n" +
            "            },\n" +
            "        };\n",
    )
    logger.lifecycle("Patched quiche source: a just-retired id is still received on a path quiche holds")
}

/**
 * Patch quiche so an **ACK advances loss detection on every path**, not only on the path that happens
 * to have sent the acknowledged packets — otherwise a path the peer has migrated away from orphans its
 * in-flight packets for the life of the connection.
 *
 * **Why this is needed (DitchOoM/socket#393).** Packet numbers are per packet-number *space*, not per
 * path (RFC 9002 Section 2), but quiche keeps `largest_acked_packet` and the sent-packet list per path.
 * `Recovery::on_ack_received` returns early — before advancing `largest_acked_packet` and before
 * `detect_lost_packets` — whenever the ACK acknowledges nothing *this* path sent. For a path the
 * connection is still using that early return is a harmless optimisation. For a path the peer has
 * moved away from it is terminal, because all three ways a packet can leave flight are closed at once:
 *
 *  1. **It can never be acked** — the peer is no longer at that address and never received it.
 *  2. **It can never be declared lost** — the only ACK-driven loss pass for the path is behind this
 *     early return, and its `largest_acked_packet` is frozen at whatever it was when the path last had
 *     a packet acked, so neither the time nor the packet-number threshold can ever fire again.
 *  3. **Its PTO can never be probed** — `on_timeout` still runs the path's loss-detection timer, but
 *     `get_send_path_id` only ever returns the *active* path or one that is `probing_required()`, so
 *     `send()` returns `Done` and the probe never leaves the host.
 *
 * The packets sit in flight forever. The STREAM data they carry is never retransmitted, so the peer's
 * stream stalls at that offset permanently while the connection itself stays healthy — established,
 * rtt normal, cwnd open, `lost=0` — and the driver is woken by a doubling PTO that can never send
 * anything. Measured on a loopback migration (macOS arm64, quiche 0.29.3): server path 0
 * `pto` climbing 2 -> 11 with `lost=0` and `connSend` returning `Done` on every one of those wakes,
 * while the client sat parked on a 90-second idle timer waiting for one 64-byte chunk that had been
 * sent, once, to the address it had just left.
 *
 * The edit advances `largest_acked_packet` from the ACK and runs the path's ordinary loss detection —
 * nothing more. It changes no threshold and invents no loss: it lets the existing time and
 * packet-number rules see an ACK that is already proof those packets are late. Recovered frames leave
 * on the active path, because `send_single` already drains lost frames from **every** path.
 *
 * Reproducer / regression guard:
 * `QuichePatchOrphanPathLossTests`, one test per recovery implementation. On virtual time it is
 * deterministic: without the patch the server reads 20 of 245 bytes and the stream stays wedged.
 *
 * Both recovery implementations are patched, each with its own arm of that test: `congestion` (CUBIC/RENO,
 * quiche's default) and `gcongestion` (BBR2, this library's default `CongestionControl.Bbr2`).
 *
 * Upstream-reportable like the `TransportParams` repr bug and the DCID re-linking; carried here until
 * then. **Idempotent and loud in both directions** (the [patchQuicheForCallerClock] discipline): the
 * marker returns early, and a moved or upstream-fixed anchor throws rather than silently no-opping.
 */
fun patchQuicheOrphanPathLoss(sourceDir: File) {
    val legacyRs = sourceDir.resolve("quiche/src/recovery/congestion/recovery.rs")
    val gcongestionRs = sourceDir.resolve("quiche/src/recovery/gcongestion/recovery.rs")
    if (!legacyRs.exists() || !gcongestionRs.exists()) return

    fun missingAnchor(what: String): Nothing =
        throw GradleException(
            "socket-orphan-path-loss (DitchOoM/socket#393): $what was not found. A quiche bump moved or " +
                "reshaped it — possibly fixing the per-path loss-detection gap this patch works around (an " +
                "ACK that acknowledges nothing a path sent never advances that path's largest_acked_packet, " +
                "so a migrated-from path can never declare its in-flight packets lost). If upstream fixed it: " +
                "DELETE this patch and its call site, and KEEP the regression guard " +
                "(QuichePatchOrphanPathLossTests), which " +
                "outlives the patch. Otherwise re-fit the anchor and re-verify with that test — it reproduces " +
                "the stall deterministically on virtual time. See https://github.com/DitchOoM/socket/issues/393",
        )

    val marker = "socket-orphan-path-loss"

    // ── Edit 1 (congestion/recovery.rs): CUBIC/RENO — quiche's default.
    val legacyText = legacyRs.readText()
    if (!legacyText.contains(marker)) {
        val anchor =
            """
            |        if self.newly_acked.is_empty() {
            |            return Ok(OnAckReceivedOutcome::default());
            |        }
            """.trimMargin()
        if (!legacyText.contains(anchor)) {
            missingAnchor(
                "Recovery::on_ack_received's empty-newly_acked early return in " +
                    "quiche/src/recovery/congestion/recovery.rs",
            )
        }
        val replacement =
            """
            |        // $marker (DitchOoM/socket#393): an ACK that acknowledges nothing THIS path sent is
            |        // still evidence about this path. Packet numbers are per packet-number SPACE, not per
            |        // path (RFC 9002 Section 2), so an ACK for a higher-numbered packet sent on another
            |        // path proves this path's older packets are late. Returning here without advancing
            |        // `largest_acked_packet` freezes loss detection for any path the peer has migrated
            |        // away from: its packets can never be acked (the peer left that address), never be
            |        // declared lost (no threshold can fire against a frozen largest_acked), and its PTO
            |        // can never be probed (`get_send_path_id` only returns the active or a probing path).
            |        // The STREAM data they carry is then never retransmitted and the peer's stream stalls
            |        // at that offset for the life of an otherwise healthy connection.
            |        if self.newly_acked.is_empty() {
            |            let mut lost_packets = 0;
            |            let mut lost_bytes = 0;
            |
            |            if let Some(largest_in_ack) = peer_sent_ack_ranges.last() {
            |                let advanced = self.epochs[epoch]
            |                    .largest_acked_packet
            |                    .is_none_or(|current| largest_in_ack > current);
            |
            |                if advanced && self.epochs[epoch].in_flight_count > 0 {
            |                    self.epochs[epoch].largest_acked_packet = Some(largest_in_ack);
            |
            |                    let (lp, lb) = self.detect_lost_packets(epoch, now, trace_id);
            |                    lost_packets = lp;
            |                    lost_bytes = lb;
            |
            |                    self.set_loss_detection_timer(handshake_status, now);
            |                }
            |            }
            |
            |            return Ok(OnAckReceivedOutcome {
            |                lost_packets,
            |                lost_bytes,
            |                ..Default::default()
            |            });
            |        }
            """.trimMargin()
        legacyRs.writeText(legacyText.replaceFirst(anchor, replacement))
        logger.lifecycle("Patched quiche source: $marker in congestion/recovery.rs (CUBIC/RENO)")
    }

    // ── Edit 2 (gcongestion/recovery.rs): BBR2, reachable via the public CongestionControl.Bbr2. Same
    // early return, same repair; this arm carries `acked_bytes`/`spurious_losses` through as upstream does.
    val gcongestionText = gcongestionRs.readText()
    if (!gcongestionText.contains(marker)) {
        val anchor =
            """
            |        if self.newly_acked.is_empty() {
            |            return Ok(OnAckReceivedOutcome {
            |                acked_bytes,
            |                spurious_losses,
            |                ..Default::default()
            |            });
            |        }
            """.trimMargin()
        if (!gcongestionText.contains(anchor)) {
            missingAnchor(
                "GRecovery::on_ack_received's empty-newly_acked early return in " +
                    "quiche/src/recovery/gcongestion/recovery.rs",
            )
        }
        val replacement =
            """
            |        // $marker (DitchOoM/socket#393): see the congestion/recovery.rs twin — an ACK that
            |        // acknowledges nothing this path sent must still advance the path's loss detection,
            |        // or a path the peer migrated away from orphans its in-flight packets forever.
            |        if self.newly_acked.is_empty() {
            |            if let Some(largest_in_ack) = peer_sent_ack_ranges.last() {
            |                let advanced = self.epochs[epoch]
            |                    .largest_acked_packet
            |                    .is_none_or(|current| largest_in_ack > current);
            |
            |                if advanced && self.epochs[epoch].pkts_in_flight > 0 {
            |                    self.epochs[epoch].largest_acked_packet = Some(largest_in_ack);
            |
            |                    let (lost_bytes, lost_packets) =
            |                        self.detect_and_remove_lost_packets(epoch, now);
            |
            |                    self.lost_count += lost_packets;
            |                    self.set_loss_detection_timer(handshake_status, now);
            |
            |                    return Ok(OnAckReceivedOutcome {
            |                        lost_packets,
            |                        lost_bytes,
            |                        acked_bytes,
            |                        spurious_losses,
            |                    });
            |                }
            |            }
            |
            |            return Ok(OnAckReceivedOutcome {
            |                acked_bytes,
            |                spurious_losses,
            |                ..Default::default()
            |            });
            |        }
            """.trimMargin()
        gcongestionRs.writeText(gcongestionText.replaceFirst(anchor, replacement))
        logger.lifecycle("Patched quiche source: $marker in gcongestion/recovery.rs (BBR2)")
    }
}

/**
 * When quiche evicts a path from its table to make room for a new one, queue every frame that path still
 * owed the peer for retransmission on the active path, instead of dropping it with the path.
 *
 * `make_room_for_new_path` evicts the first `unused()` path once the table holds `max_concurrent_paths`,
 * and `unused()` looks only at the path's designation and connection ID — upstream marks it `FIXME: we
 * should check that there is nothing in the sent queue`. The path goes with its `Recovery`, and with it
 * every packet still in flight and every frame already declared lost but not yet resent. Nothing else
 * holds those frames: STREAM data in them is never retransmitted (RFC 9000 §13.3 requires it until it is
 * acknowledged), and the peer's stream has a hole for the life of the connection.
 *
 * A client reaches this whenever it migrates off a path holding unacknowledged data and probes again
 * before any ACK arrives: retiring the old path's connection ID ([patchQuicheRetireDcidNoRelink]) makes
 * it `unused()`, and `socket-orphan-path-loss` ([patchQuicheOrphanPathLoss]) can only declare its
 * packets lost on an ACK, which a held uplink keeps away. Seen on the 2026-09-28 iPhone walk: 67 STREAM
 * frames lost this way, a 6 h stall. A server reaches it the same way after its peer migrates.
 *
 * The edits: `RecoveryOps` gains `socket_take_outstanding_frames` (the frames of every packet neither
 * acknowledged nor declared lost, and every lost frame not yet resent) and `socket_requeue_lost_frames`,
 * in both recovery implementations; `make_room_for_new_path` returns the evicted path, and `insert_path`
 * moves its frames into the lost queue of the designated-active path (the new path when there is none),
 * which `send` drains for every path. PING, PATH_CHALLENGE and PATH_RESPONSE stay behind: each belongs to
 * the path it was sent on and none is retransmitted. A frame whose packet did arrive is sent again, which
 * the peer discards as a duplicate. Which paths are evicted, and when, is unchanged.
 *
 * Reproduced by `QuichePatchEvictedPathTests.streamDataInFlightOnAnEvictedPathIsStillDelivered`. Marker-guarded
 * and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheEvictedPathFramesRequeued(sourceDir: File) {
    val marker = "socket-evicted-path-frames-requeued"
    val recoveryRs = sourceDir.resolve("quiche/src/recovery/mod.rs")
    val legacyRs = sourceDir.resolve("quiche/src/recovery/congestion/recovery.rs")
    val gcongestionRs = sourceDir.resolve("quiche/src/recovery/gcongestion/recovery.rs")
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    if (listOf(recoveryRs, legacyRs, gcongestionRs, pathRs).any { !it.exists() }) return
    if (pathRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche " +
                    "bump moved it. Re-fit patchQuicheEvictedPathFramesRequeued, or delete it if quiche now keeps " +
                    "a path with frames in flight or retransmits them when it evicts the path. Either way keep " +
                    "QuichePatchEvictedPathTests.streamDataInFlightOnAnEvictedPathIsStillDelivered.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        recoveryRs,
        "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool;\n",
        "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool;\n\n" +
            "    // $marker: every frame of a packet neither acknowledged nor declared lost, and every lost\n" +
            "    // frame not yet resent, taken out of this recovery.\n" +
            "    fn socket_take_outstanding_frames(&mut self, epoch: packet::Epoch) -> Vec<frame::Frame>;\n\n" +
            "    // $marker: queue [frames] for retransmission as if this path had declared them lost.\n" +
            "    fn socket_requeue_lost_frames(&mut self, epoch: packet::Epoch, frames: Vec<frame::Frame>);\n",
    )
    replaceOnce(
        legacyRs,
        "    fn has_lost_frames(&self, epoch: Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n",
        "    fn has_lost_frames(&self, epoch: Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n\n" +
            """
            |    // $marker
            |    fn socket_take_outstanding_frames(&mut self, epoch: Epoch) -> Vec<frame::Frame> {
            |        let e = &mut self.epochs[epoch];
            |        let mut frames: Vec<frame::Frame> = e.lost_frames_ack.drain(..).collect();
            |        frames.extend(e.lost_frames_pto.drain(..));
            |        for p in e.sent_packets.iter_mut() {
            |            if p.time_acked.is_none() && p.time_lost.is_none() {
            |                frames.extend(p.frames.drain(..));
            |            }
            |        }
            |        frames
            |    }
            |
            |    // $marker
            |    fn socket_requeue_lost_frames(&mut self, epoch: Epoch, frames: Vec<frame::Frame>) {
            |        self.epochs[epoch].lost_frames_ack.extend(frames);
            |    }
            |
            """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n",
        "    fn has_lost_frames(&self, epoch: packet::Epoch) -> bool {\n        self.epochs[epoch].has_lost_frames()\n    }\n\n" +
            """
            |    // $marker
            |    fn socket_take_outstanding_frames(&mut self, epoch: packet::Epoch) -> Vec<frame::Frame> {
            |        let e = &mut self.epochs[epoch];
            |        let mut frames: Vec<frame::Frame> = e.lost_frames_ack.drain(..).collect();
            |        frames.extend(e.lost_frames_pto.drain(..));
            |        for p in e.sent_packets.iter_mut() {
            |            if let SentStatus::Sent { frames: sent, .. } = &mut p.status {
            |                frames.extend(sent.drain(..));
            |            }
            |        }
            |        frames
            |    }
            |
            |    // $marker
            |    fn socket_requeue_lost_frames(&mut self, epoch: packet::Epoch, frames: Vec<frame::Frame>) {
            |        self.epochs[epoch].lost_frames_ack.extend(frames);
            |    }
            |
            """.trimMargin(),
    )
    replaceOnce(
        pathRs,
        "    fn make_room_for_new_path(&mut self) -> Result<()> {\n" +
            "        if self.paths.len() < self.max_concurrent_paths {\n            return Ok(());\n        }\n",
        "    // $marker: returns the evicted path, so insert_path can\n" +
            "    // requeue the frames it still owed the peer.\n" +
            "    fn make_room_for_new_path(&mut self) -> Result<Option<Path>> {\n" +
            "        if self.paths.len() < self.max_concurrent_paths {\n            return Ok(None);\n        }\n",
    )
    replaceOnce(
        pathRs,
        "        self.notify_event(PathEvent::Closed(path.local_addr, path.peer_addr));\n\n        Ok(())\n    }\n",
        "        self.notify_event(PathEvent::Closed(path.local_addr, path.peer_addr));\n\n        Ok(Some(path))\n    }\n",
    )
    replaceOnce(
        pathRs,
        "        self.make_room_for_new_path()?;\n",
        "        let evicted = self.make_room_for_new_path()?;\n",
    )
    replaceOnce(
        pathRs,
        """
        |        if is_server {
        |            self.notify_event(PathEvent::New(local_addr, peer_addr));
        |        }
        |
        |        Ok(pid)
        """.trimMargin(),
        """
        |        if is_server {
        |            self.notify_event(PathEvent::New(local_addr, peer_addr));
        |        }
        |
        |        // $marker: an evicted path's frames still owed to the peer are
        |        // resent from the active path, not dropped with it.
        |        if let Some(mut evicted) = evicted {
        |            let heir = self
        |                .paths
        |                .iter()
        |                .find(|(_, p)| p.socket_designated_active())
        |                .map_or(pid, |(heir, _)| heir);
        |            for &epoch in crate::packet::Epoch::epochs(
        |                crate::packet::Epoch::Initial..=crate::packet::Epoch::Application,
        |            ) {
        |                let frames = evicted
        |                    .recovery
        |                    .socket_take_outstanding_frames(epoch)
        |                    .into_iter()
        |                    .filter(|f| {
        |                        !matches!(
        |                            f,
        |                            crate::frame::Frame::Ping { .. } |
        |                                crate::frame::Frame::PathChallenge { .. } |
        |                                crate::frame::Frame::PathResponse { .. }
        |                        )
        |                    })
        |                    .collect();
        |                self.paths[heir]
        |                    .recovery
        |                    .socket_requeue_lost_frames(epoch, frames);
        |            }
        |        }
        |
        |        Ok(pid)
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: an evicted path's outstanding frames are requeued, not dropped")
}

/**
 * Make a server retire the connection ID of a path its peer has abandoned, so that path becomes
 * evictable and the peer gets the ID's slot back.
 *
 * A client probe whose PATH_CHALLENGE reaches the server after the client gave up on it — a held
 * cellular uplink delivers them seconds late — still creates a server path, and the server links one of
 * the client's spare connection IDs to it to answer. The client never answers the server's own
 * challenge, so the path fails validation, and it retires the server ID it probed with. Neither
 * releases anything: quiche's RETIRE_CONNECTION_ID handler only clears the path's source ID ("We do not
 * remove unused paths now"), `on_failed_validation` keeps the destination ID, and
 * [patchQuicheRetireDcidNoRelink] retires a server path's ID only when the peer migrates off it. The
 * path is never `unused()`, so it is never evicted, and the client's ID is never returned. About
 * `active_conn_id_limit - 1` such probes fill the table: `make_room_for_new_path` answers `Done` for
 * every new 4-tuple and `recv` drops the datagram before any qlog event, so the connection can never
 * migrate again and neither end can see why. Seen on the 2026-09-26 iPhone walk: 1,710 of 1,710 probes
 * dropped over 29 h.
 *
 * The edits, server-only (a client's driver retires the paths it abandons itself):
 *  - `Path::socket_abandoned_by_peer`: not the designated-active path, not validated, no challenge
 *    left to answer, and either its source ID was retired by the peer or its validation failed.
 *  - `Connection::socket_release_abandoned_paths` retires the destination ID of every such path, which
 *    sends RETIRE_CONNECTION_ID (the peer issues a replacement) and leaves the path `unused()`. It runs
 *    after every received packet's frames and after every timeout.
 *  - The DCID refill loop skips such paths, or it would hand the retired slot straight back.
 * A new challenge on the path's 4-tuple (a NAT reusing the port) makes it answerable again.
 *
 * Reproduced by `QuichePatchEvictedPathTests.lateChallengesFromAbandonedProbesLeaveTheServerRoomForANewPath`.
 * Applied after [patchQuicheRetireDcidNoRelink], whose refill filter it extends. Marker-guarded and loud:
 * a re-run returns, a moved anchor throws.
 */
fun patchQuicheServerReleasesAbandonedPaths(sourceDir: File) {
    val marker = "socket-server-releases-abandoned-paths"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    if (!libRs.exists() || !pathRs.exists()) return
    if (pathRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche " +
                    "bump or a change to patchQuicheRetireDcidNoRelink moved it. Re-fit " +
                    "patchQuicheServerReleasesAbandonedPaths, or delete it if quiche now releases a path its peer " +
                    "abandoned. Either way keep " +
                    "QuichePatchEvictedPathTests.lateChallengesFromAbandonedProbesLeaveTheServerRoomForANewPath.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        pathRs,
        "    /// Returns whether the path is unused.\n",
        """
        |    // $marker: a path the peer has given up on — not the designated-active
        |    // path, never validated, no challenge left to answer, and either the
        |    // peer retired the ID it reached us with or our validation failed.
        |    pub fn socket_abandoned_by_peer(&self) -> bool {
        |        !self.active &&
        |            !self.validated() &&
        |            self.received_challenges.is_empty() &&
        |            (self.active_scid_seq.is_none() || self.validation_failed())
        |    }
        |
        |    /// Returns whether the path is unused.
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        "                p.active_dcid_seq.is_none() &&\n" +
            "                    (p.socket_designated_active() || p.probing_required())\n",
        "                p.active_dcid_seq.is_none() &&\n" +
            "                    // $marker\n" +
            "                    !(self.is_server && p.socket_abandoned_by_peer()) &&\n" +
            "                    (p.socket_designated_active() || p.probing_required())\n",
    )
    replaceOnce(
        libRs,
        "        // Now that we processed all the frames, if there is a path that has no\n",
        "        // $marker\n        self.socket_release_abandoned_paths();\n\n" +
            "        // Now that we processed all the frames, if there is a path that has no\n",
    )
    replaceOnce(
        libRs,
        "        self.paths.notify_failed_validations();\n",
        "        self.paths.notify_failed_validations();\n\n" +
            "        // $marker\n        self.socket_release_abandoned_paths();\n",
    )
    replaceOnce(
        libRs,
        "    /// Processes path-specific events.\n",
        """
        |    // $marker: a server retires the destination ID of every path its peer
        |    // abandoned, which returns the ID to the peer and leaves the path
        |    // evictable. Best-effort per path: a refusal leaves that one pinned.
        |    fn socket_release_abandoned_paths(&mut self) {
        |        if !self.is_server {
        |            return;
        |        }
        |
        |        let abandoned: Vec<u64> = self
        |            .paths
        |            .iter()
        |            .filter(|(_, p)| p.socket_abandoned_by_peer())
        |            .filter_map(|(_, p)| p.active_dcid_seq)
        |            .collect();
        |
        |        for seq in abandoned {
        |            let _ = self.retire_dcid(seq);
        |        }
        |    }
        |
        |    /// Processes path-specific events.
        |
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: a server retires the connection id of a path its peer abandoned")
}

/**
 * Make a server that follows its peer onto an address whose validation failed validate that address afresh.
 *
 * A peer that sends a non-probing packet from a new address moves the server onto it before it is validated (RFC 9000
 * §9.3). When that validation fails (the challenges or their answers lost, as on a link held up for a few probe
 * timeouts), the path stays in the table as `Failed` and the server falls back to the old one. A peer that is in fact
 * on the new address goes on sending from it, and its next non-probing packet moves the server onto the failed path
 * again: `Paths::set_active_path` marks it active and asks for validation, but leaves it `Failed`, so `Path::active()`
 * (which needs a working path) holds for no path, `get_active_path_id` answers `InvalidState`, and `recv` closes the
 * connection with PROTOCOL_VIOLATION. A server measured this mid-download: 1024 connections on one loop, a few
 * clients going silent long enough to move to a fresh port.
 *
 * The edits, server-only:
 *  - `Paths::set_active_path`: a path being moved onto unvalidated that had failed its validation starts again as
 *    `Unknown`, its lost-probe count and in-flight challenges forgotten, so it is working and active with its
 *    validation requested, as a path seen for the first time is.
 *  - `socket_release_abandoned_paths` (from [patchQuicheServerReleasesAbandonedPaths]): a path moved onto with no spare
 *    ID borrowed the active path's (`on_peer_migrated`). When it fails again and is abandoned, it gives that ID back
 *    instead of retiring it: retired, the active path was handed a fresh ID while the abandoned path kept the retired
 *    one, and the peer's next move back onto it made every send fail (`get_dcid`: InvalidState), which the core ends
 *    with INTERNAL_ERROR.
 *
 * Reproduced by `FailedPathRevalidationTests.aPeerStillOnAnAddressWhoseValidationFailedIsFollowedAgain`.
 * Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheFailedPathRevalidates(sourceDir: File) {
    val marker = "socket-failed-path-revalidates"
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    if (!pathRs.exists()) return
    val text = pathRs.readText()
    if (text.contains(marker)) return
    val anchor =
        """
        |            } else {
        |                new_active_path.migrating = true;
        |
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the server branch of `Paths::set_active_path` was not found exactly once in path.rs — a quiche " +
                "bump moved it. Re-fit patchQuicheFailedPathRevalidates, or delete it if quiche now validates a failed " +
                "path afresh when its peer moves back onto it. Either way keep " +
                "FailedPathRevalidationTests.aPeerStillOnAnAddressWhoseValidationFailedIsFollowedAgain.",
        )
    }
    pathRs.writeText(
        text.replace(
            anchor,
            """
            |            } else {
            |                new_active_path.migrating = true;
            |
            |                // $marker: a path whose validation failed is a new address
            |                // the next time the peer moves onto it: left `Failed` it is not working, no path
            |                // is active, and recv() closes the connection with PROTOCOL_VIOLATION.
            |                if new_active_path.validation_failed() {
            |                    new_active_path.state = PathState::Unknown;
            |                    new_active_path.probing_lost = 0;
            |                    new_active_path.last_probe_lost_time = None;
            |                    new_active_path.in_flight_challenges.clear();
            |                }
            |
            """.trimMargin(),
        ),
    )
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val libText = libRs.readText()
    val leftPaths = "        // socket-server-releases-left-paths: once the active path validates, the paths the\n"
    if (libText.split(leftPaths).size != 2) {
        throw GradleException(
            "$marker: the left-paths step of `socket_release_abandoned_paths` was not found exactly once in lib.rs — " +
                "a quiche bump or a change to patchQuicheServerReleasesLeftPaths moved it. Re-fit " +
                "patchQuicheFailedPathRevalidates, keeping " +
                "FailedPathRevalidationTests.aPeerStillOnAnAddressWhoseValidationFailedIsFollowedAgain.",
        )
    }
    libRs.writeText(
        libText.replace(
            leftPaths,
            """
            |        // $marker: a path moved onto with no spare ID borrowed the
            |        // active path's (on_peer_migrated). Abandoned, it gives the loan back instead of
            |        // retiring the ID the active path still sends with.
            |        let lent = self
            |            .paths
            |            .iter()
            |            .find(|(_, p)| p.socket_designated_active())
            |            .and_then(|(_, p)| p.active_dcid_seq);
            |        if let Some(lent) = lent {
            |            abandoned.retain(|seq| *seq != lent);
            |            for (_, p) in self.paths.iter_mut() {
            |                if !p.socket_designated_active() &&
            |                    p.active_dcid_seq == Some(lent) &&
            |                    p.socket_abandoned_by_peer()
            |                {
            |                    p.active_dcid_seq = None;
            |                }
            |            }
            |        }
            |
            |
            """.trimMargin() + leftPaths,
        ),
    )
    logger.lifecycle("Patched quiche source: a server validates afresh a failed path its peer moves back onto")
}

/**
 * Ask for a fresh PATH_CHALLENGE when loss detection declares one lost.
 *
 * quiche retries a PATH_CHALLENGE only from `Path::on_loss_detection_timeout`: a loss TIMER that passes the challenge
 * forgets it and asks for validation again. The frame-loss handler in `send_single` drops a lost `PathChallenge` on the
 * floor ("path challenge and response have their own retry logic"). A challenge declared lost by the packet or time
 * threshold (RFC 9002 §6.1: later packets acknowledged) is therefore never asked again, and on a connection that keeps
 * receiving acknowledgements the loss timer is pushed back by every one. iPhone walk 2 (2026-12-13): the server's
 * challenge on a client's new IPv4 path was lost on the downlink; the server sent no other for 19.06 s (PTO count 1 to 4
 * only when the traffic paused), and held its replies behind the unvalidated path meanwhile.
 *
 * The edits:
 *  - `Path::socket_challenge_lost(data)`: forgets that in-flight challenge and, when the path is neither validated nor
 *    failed and has a destination ID to send with, requests validation, as the timer branch does. It does not count
 *    towards `probing_lost`: loss detection ran because the peer is acknowledging packets, so the path is not silent,
 *    and a path that does fall silent still fails by the timer branch's count. Repeat challenges stay paced by loss
 *    detection (one per round trip at most) and by the anti-amplification budget, which `send` still applies.
 *  - the lost-frame handler calls it for `PathChallenge`; `PathResponse` stays dropped (RFC 9000 §8.2.2).
 *
 * Reproduced by `ServerPathChallengeRetryTests.aServerChallengeLostOnTheNewPathIsAskedAgainWhileTrafficFlows`.
 * Marker-guarded and loud: a re-run returns, a moved anchor throws.
 */
fun patchQuicheLostChallengeIsAskedAgain(sourceDir: File) {
    val marker = "socket-lost-challenge-asked-again"
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!pathRs.exists() || !libRs.exists()) return
    val pathText = pathRs.readText()
    val libText = libRs.readText()
    if (pathText.contains(marker) && libText.contains(marker)) return
    val pathAnchor = "    pub fn on_challenge_received(&mut self, data: [u8; 8]) {\n"
    val libAnchor =
        """
        |                    frame::Frame::PathChallenge { .. } |
        |                    frame::Frame::PathResponse { .. } => (),
        |
        """.trimMargin()
    if (pathText.split(pathAnchor).size != 2 || libText.split(libAnchor).size != 2) {
        throw GradleException(
            "$marker: `Path::on_challenge_received` or the lost-frame arm for PathChallenge / PathResponse was not found " +
                "exactly once in path.rs / lib.rs - a quiche bump moved it. Re-fit patchQuicheLostChallengeIsAskedAgain, " +
                "or delete it if quiche now asks again for a challenge loss detection declares lost. Either way keep " +
                "ServerPathChallengeRetryTests.aServerChallengeLostOnTheNewPathIsAskedAgainWhileTrafficFlows.",
        )
    }
    pathRs.writeText(
        pathText.replace(
            pathAnchor,
            """
            |    // $marker: a challenge loss detection declared lost is forgotten and asked
            |    // again, as a loss timer's branch does; it is not counted as a silent path.
            |    pub fn socket_challenge_lost(&mut self, data: [u8; 8]) {
            |        let before = self.in_flight_challenges.len();
            |        self.in_flight_challenges.retain(|(d, ..)| *d != data);
            |        if self.in_flight_challenges.len() == before {
            |            return;
            |        }
            |        if !self.validated() && !self.validation_failed() && self.active_dcid_seq.is_some() {
            |            self.request_validation();
            |        }
            |    }
            |
            |
            """.trimMargin() + pathAnchor,
        ),
    )
    libRs.writeText(
        libText.replace(
            libAnchor,
            """
            |                    // $marker
            |                    frame::Frame::PathChallenge { data } =>
            |                        p.socket_challenge_lost(data),
            |
            |                    frame::Frame::PathResponse { .. } => (),
            |
            """.trimMargin(),
        ),
    )
    logger.lifecycle("Patched quiche source: a PATH_CHALLENGE loss detection declares lost is asked again")
}

/**
 * Make a server retire the connection ID of a validated path its peer has left, once the path it moved to validates.
 *
 * A peer whose address changes without a probe — a NAT rebinding, the client unaware — sends its next packet from a
 * new 4-tuple, and the server moves onto that path before validating it (RFC 9000 §9.3). [patchQuicheRetireDcidNoRelink]
 * retires the old path's ID only on a move onto a VALIDATED path, since an unvalidated one may fail and fall back to the
 * old path. Nothing retires it once the new path validates: the old path stays validated, not active, and holding one of
 * the peer's IDs for the rest of the connection. Each rebinding spends one, and after `active_conn_id_limit - 1` of
 * them the server has none spare, so the peer can no longer probe a path: its moves fail.
 *
 * The edits, server-only:
 *  - `Path::socket_left_by_peer`: not the designated-active path, validated, no challenge left to answer, and either
 *    the peer retired the ID it reached us with there, or it now reaches the active path with that same ID — a peer's
 *    probe of a new path uses a fresh ID (RFC 9000 §9.5), so a path sharing the active path's ID is one it left.
 *  - `socket_release_abandoned_paths` (from [patchQuicheServerReleasesAbandonedPaths]) also retires the destination ID
 *    of every such path, but only while the active path is validated: until then the old path is the fallback.
 * The refill loop already skips a validated path that is not active, so the retirement sticks.
 *
 * Reproduced by `NatRebindIdTests.aPeerRebindingAgainAndAgainLeavesNoConnectionIdOnThePathsItLeft`. Applied after
 * [patchQuicheServerReleasesAbandonedPaths], whose function it extends. Marker-guarded and loud: a re-run returns, a
 * moved anchor throws.
 */
fun patchQuicheServerReleasesLeftPaths(sourceDir: File) {
    val marker = "socket-server-releases-left-paths"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    if (!libRs.exists() || !pathRs.exists()) return
    if (pathRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.name} — a quiche bump or " +
                    "a change to patchQuicheServerReleasesAbandonedPaths moved it. Re-fit " +
                    "patchQuicheServerReleasesLeftPaths, or delete it if quiche now retires the ID of a path its peer " +
                    "left. Either way keep NatRebindIdTests.aPeerRebindingAgainAndAgainLeavesNoConnectionIdOnThePathsItLeft.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        pathRs,
        "    /// Returns whether the path is unused.\n",
        """
        |    // $marker: a validated path the peer has left — not the designated-active
        |    // path, no challenge left to answer, and the peer either retired the ID
        |    // it reached us with here or now reaches the active path with it.
        |    pub fn socket_left_by_peer(&self, active_scid_seq: Option<u64>) -> bool {
        |        !self.active &&
        |            self.validated() &&
        |            self.received_challenges.is_empty() &&
        |            (self.active_scid_seq.is_none() ||
        |                self.active_scid_seq == active_scid_seq)
        |    }
        |
        |    /// Returns whether the path is unused.
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        "        let abandoned: Vec<u64> = self\n" +
            "            .paths\n" +
            "            .iter()\n" +
            "            .filter(|(_, p)| p.socket_abandoned_by_peer())\n" +
            "            .filter_map(|(_, p)| p.active_dcid_seq)\n" +
            "            .collect();\n",
        """
        |        let mut abandoned: Vec<u64> = self
        |            .paths
        |            .iter()
        |            .filter(|(_, p)| p.socket_abandoned_by_peer())
        |            .filter_map(|(_, p)| p.active_dcid_seq)
        |            .collect();
        |
        |        // $marker: once the active path validates, the paths the
        |        // peer left are no fallback; their IDs go back to the peer.
        |        let active = self
        |            .paths
        |            .iter()
        |            .find(|(_, p)| p.socket_designated_active())
        |            .filter(|(_, p)| p.validated())
        |            .map(|(_, p)| (p.active_scid_seq, p.active_dcid_seq));
        |        if let Some((active_scid, active_dcid)) = active {
        |            abandoned.extend(
        |                self.paths
        |                    .iter()
        |                    .filter(|(_, p)| p.socket_left_by_peer(active_scid))
        |                    .filter_map(|(_, p)| p.active_dcid_seq)
        |                    .filter(|seq| Some(*seq) != active_dcid),
        |            );
        |        }
        |
        """.trimMargin(),
    )
    logger.lifecycle("Patched quiche source: a server retires the connection id of a validated path its peer left")
}

/**
 * A probe timeout (PTO) re-sends stream data first, the data that has waited longest first, in two probes.
 *
 * **Why.** quiche re-sent the frames of the one or two OLDEST unacknowledged packets at every PTO. A server whose
 * HANDSHAKE_DONE and session ticket were lost twice filled every probe with them: the response sent after them was
 * never sent again and the connection idled out (quic-interop-runner `handshakeloss`, xquic client, run 48196453543).
 * DATAGRAM frames, which are never re-sent, took probes the same way.
 *
 * The edits, in both recovery implementations (BBRv2 runs on one, Reno and CUBIC on the other):
 *  - `SocketProbes` picks what a probe re-sends. Stream data goes before CRYPTO, tokens and connection ids, whose turn
 *    comes when no stream data is outstanding and in the second probe of every fourth PTO in a row. A cursor for each
 *    kind passes over packets whose data a later packet already re-sent, so none keeps another out of the probes.
 *    HANDSHAKE_DONE still rides every probe ([patchQuicheHandshakeDoneRidesEveryProbe]).
 *  - a PTO with stream data to re-send sends two probes from its first expiry, and never more (RFC 9002 §6.2.4). What
 *    fits one datagram is sent in both, so either arriving is enough. A client's
 *    handshake is [patchQuicheClientHandshakeProbes]'s.
 *
 * Congestion control is untouched: it hears of a PTO, and of what the probes put in flight, as before.
 * Reproduced by `PtoProbeTestSuite`.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuichePtoProbes(sourceDir: File) {
    val marker = "socket-pto-probes"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    val recoveryRs = src.resolve("recovery/mod.rs")
    val legacyRs = src.resolve("recovery/congestion/recovery.rs")
    val gcongestionRs = src.resolve("recovery/gcongestion/recovery.rs")
    if (listOf(libRs, recoveryRs, legacyRs, gcongestionRs).any { !it.exists() }) return
    if (libRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.relativeTo(src)} — a quiche " +
                    "bump or another patch moved it. Re-fit patchQuichePtoProbes, and keep PtoProbeTestSuite.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    src.resolve("recovery/socket_probes.rs").writeText(
        """
        |// socket-pto-probes: what a PTO's probes re-send, shared by both recovery implementations.
        |
        |use crate::frame::Frame;
        |
        |/// What a packet number space's next probes re-send.
        |///
        |/// Each kind of data is re-sent from the packet sent least recently. A packet below its kind's cursor has been re-sent
        |/// in a later packet, so the first packet at or past the cursor holds the data that has waited longest, and no packet
        |/// keeps another's data out of the probes by staying unacknowledged.
        |#[derive(Debug, Default)]
        |pub(crate) struct SocketProbes {
        |    streams_from: u64,
        |    session_from: u64,
        |    second: SecondProbe,
        |}
        |
        |/// What the second probe of a PTO re-sends once the first has left with everything queued for it.
        |#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
        |enum SecondProbe {
        |    #[default]
        |    Nothing,
        |    /// The next stream data waiting, or else a copy of the first probe.
        |    NextOrCopy,
        |    /// The session data that stream data has kept waiting.
        |    Session,
        |}
        |
        |/// Stream data, or what the peer can do without for now: a session ticket, a token, spare connection ids. In the
        |/// Initial and Handshake spaces all data is `Session`.
        |#[derive(Clone, Copy, Debug, PartialEq, Eq)]
        |enum Kind {
        |    Streams,
        |    Session,
        |}
        |
        |impl Kind {
        |    fn in_packet(self, frames: &[Frame]) -> bool {
        |        frames.iter().any(|f| match self {
        |            Kind::Streams => matches!(f, Frame::StreamHeader { .. } | Frame::Stream { .. }),
        |            Kind::Session => matches!(f, Frame::CryptoHeader { .. } | Frame::Crypto { .. }),
        |        })
        |    }
        |
        |    fn resends(self, frame: &Frame) -> bool {
        |        match frame {
        |            Frame::DatagramHeader { .. } | Frame::Ping { .. } => false,
        |            Frame::CryptoHeader { .. } |
        |            Frame::NewToken { .. } |
        |            Frame::NewConnectionId { .. } => self == Kind::Session,
        |            Frame::StreamHeader { .. } => self == Kind::Streams,
        |            _ => true,
        |        }
        |    }
        |}
        |
        |impl SocketProbes {
        |    /// Of every this many PTOs in a row, one re-sends session data beside the stream data.
        |    const SESSION_TURN: u32 = 4;
        |
        |    /// Queues up to `limit` packets' frames for a PTO, the `pto_count`th in a row, and returns whether it is stream data.
        |    /// `outstanding` is every packet neither acknowledged nor declared lost, oldest first.
        |    pub(crate) fn on_pto<'a>(
        |        &mut self, limit: usize, pto_count: u32,
        |        outstanding: impl Iterator<Item = (u64, &'a [Frame])> + Clone,
        |        queue: &mut impl Extend<Frame>,
        |    ) -> bool {
        |        let session_turn = pto_count > 0 && pto_count % Self::SESSION_TURN == 0;
        |        let streams = if session_turn { 1 } else { limit };
        |        for (kind, limit, second) in [
        |            (
        |                Kind::Streams,
        |                streams,
        |                if session_turn {
        |                    SecondProbe::Session
        |                } else {
        |                    SecondProbe::NextOrCopy
        |                },
        |            ),
        |            (Kind::Session, limit, SecondProbe::NextOrCopy),
        |        ] {
        |            let picked = match self.pick(kind, limit, outstanding.clone(), queue) {
        |                0 => {
        |                    // Everything outstanding is below the cursor: begin again.
        |                    *self.from(kind) = 0;
        |                    self.pick(kind, limit, outstanding.clone(), queue)
        |                },
        |                n => n,
        |            };
        |            if picked > 0 {
        |                self.second = second;
        |                return kind == Kind::Streams;
        |            }
        |        }
        |        self.second = SecondProbe::Nothing;
        |        false
        |    }
        |
        |    /// Queues the second probe's frames. `first` is the probe already sent, the newest packet in `outstanding`.
        |    pub(crate) fn on_second<'a>(
        |        &mut self, first: u64,
        |        outstanding: impl Iterator<Item = (u64, &'a [Frame])> + Clone,
        |        queue: &mut impl Extend<Frame>,
        |    ) {
        |        let kinds: &[Kind] = match std::mem::take(&mut self.second) {
        |            SecondProbe::Nothing => return,
        |            SecondProbe::NextOrCopy => &[Kind::Streams],
        |            SecondProbe::Session => &[Kind::Session, Kind::Streams],
        |        };
        |        let waiting = outstanding.clone().filter(|(pkt_num, _)| *pkt_num < first);
        |        for kind in kinds {
        |            if self.pick(*kind, 1, waiting.clone(), queue) > 0 {
        |                return;
        |            }
        |        }
        |        let copied = outstanding.filter(|(pkt_num, _)| *pkt_num == first);
        |        for kind in [Kind::Streams, Kind::Session] {
        |            if self.pick(kind, 1, copied.clone(), queue) > 0 {
        |                return;
        |            }
        |        }
        |    }
        |
        |    /// Queues the packet that has waited longest, for data re-sent beside another space's probe.
        |    pub(crate) fn one<'a>(
        |        &mut self, outstanding: impl Iterator<Item = (u64, &'a [Frame])> + Clone,
        |        queue: &mut impl Extend<Frame>,
        |    ) {
        |        self.on_pto(1, 0, outstanding, queue);
        |        self.no_second();
        |    }
        |
        |    pub(crate) fn no_second(&mut self) {
        |        self.second = SecondProbe::Nothing;
        |    }
        |
        |    fn pick<'a>(
        |        &mut self, kind: Kind, limit: usize,
        |        outstanding: impl Iterator<Item = (u64, &'a [Frame])>,
        |        queue: &mut impl Extend<Frame>,
        |    ) -> usize {
        |        let from = self.from(kind);
        |        let start = *from;
        |        let mut picked = 0;
        |        for (pkt_num, frames) in outstanding
        |            .filter(|(pkt_num, frames)| {
        |                *pkt_num >= start && kind.in_packet(frames)
        |            })
        |            .take(limit)
        |        {
        |            queue.extend(frames.iter().filter(|f| kind.resends(f)).cloned());
        |            *from = pkt_num + 1;
        |            picked += 1;
        |        }
        |        picked
        |    }
        |
        |    fn from(&mut self, kind: Kind) -> &mut u64 {
        |        match kind {
        |            Kind::Streams => &mut self.streams_from,
        |            Kind::Session => &mut self.session_from,
        |        }
        |    }
        |}
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |
        |        // Process lost frames. There might be several paths having lost frames.
        |
        """.trimMargin(),
        """
        |
        |        // socket-pto-probes: a PTO's second probe, when the first left nothing waiting to be sent.
        |        if epoch == packet::Epoch::Application &&
        |            !is_closing &&
        |            !self.streams.has_flushable() &&
        |            !crypto_ctx.crypto_stream.is_flushable()
        |        {
        |            let recovery = &mut self.paths.get_mut(send_pid)?.recovery;
        |            if recovery.loss_probes(epoch) == 1 &&
        |                !recovery.has_lost_frames(epoch)
        |            {
        |                recovery.socket_second_probe(epoch);
        |            }
        |        }
        |
        |        // Process lost frames. There might be several paths having lost frames.
        |
        """.trimMargin(),
    )
    replaceOnce(
        recoveryRs,
        """
        |    fn loss_probes(&self, epoch: packet::Epoch) -> usize;
        |
        """.trimMargin(),
        """
        |    fn loss_probes(&self, epoch: packet::Epoch) -> usize;
        |
        |    // socket-pto-probes: the first of a PTO's two probes has left with everything queued: queue the second's.
        |    fn socket_second_probe(&mut self, epoch: packet::Epoch);
        |
        """.trimMargin(),
    )
    replaceOnce(
        recoveryRs,
        """
        |mod congestion;
        |
        """.trimMargin(),
        """
        |mod congestion;
        |mod socket_probes; // socket-pto-probes
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |    loss_probes: usize,
        |
        """.trimMargin(),
        """
        |    // socket-pto-probes: what the next probes re-send.
        |    socket_probes: crate::recovery::socket_probes::SocketProbes,
        |
        |    loss_probes: usize,
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |    pmtud_lost_packets: SmallVec<[u64; 1]>,
        |
        """.trimMargin(),
        """
        |    pmtud_lost_packets: SmallVec<[u64; 1]>,
        |}
        |
        |// socket-pto-probes: the packets neither acknowledged nor declared lost that carry data, oldest first.
        |fn socket_outstanding(
        |    sent: &VecDeque<SentPacket>,
        |) -> impl Iterator<Item = (u64, &[frame::Frame])> + Clone {
        |    sent.iter().filter_map(|p| match &p.status {
        |        SentStatus::Sent {
        |            has_data: true,
        |            frames,
        |            ..
        |        } => Some((p.pkt_num, frames.as_slice())),
        |        _ => None,
        |    })
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        let oldest = e.sent_packets.iter().find_map(|p| match &p.status {
        |            SentStatus::Sent { has_data: true, frames, .. } => Some(frames.clone()),
        |            _ => None,
        |        });
        |        if let Some(frames) = oldest {
        |            e.lost_frames_pto.extend(frames);
        |        }
        |
        """.trimMargin(),
        """
        |        e.socket_probes.one(
        |            socket_outstanding(&e.sent_packets),
        |            &mut e.lost_frames_pto,
        |        );
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        self.epochs[epoch].lost_frames_count()
        |
        """.trimMargin(),
        """
        |        self.epochs[epoch].lost_frames_count()
        |    }
        |
        |    // socket-pto-probes
        |    fn socket_second_probe(&mut self, epoch: crate::packet::Epoch) {
        |        let e = &mut self.epochs[epoch];
        |        if let Some(first) = e.sent_packets.back() {
        |            e.socket_probes.on_second(
        |                first.pkt_num,
        |                socket_outstanding(&e.sent_packets),
        |                &mut e.lost_frames_pto,
        |            );
        |        }
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        let unacked_frames = epoch
        |            .sent_packets
        |            .iter()
        |            .filter_map(|p| {
        |                if let SentStatus::Sent {
        |                    has_data: true,
        |                    frames,
        |                    ..
        |                } = &p.status
        |                {
        |                    Some(frames)
        |                } else {
        |                    None
        |                }
        |            })
        |            .take(MAX_PTO_PROBES_COUNT)
        |            .flatten()
        |            .filter(|f| !matches!(f, frame::Frame::DatagramHeader { .. }));
        |        epoch.lost_frames_pto.extend(unacked_frames.cloned());
        |
        """.trimMargin(),
        """
        |        epoch.socket_probes.on_pto(
        |            MAX_PTO_PROBES_COUNT,
        |            0,
        |            socket_outstanding(&epoch.sent_packets),
        |            &mut epoch.lost_frames_pto,
        |        );
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        let epoch = &mut self.epochs[crate::packet::Epoch::Application];
        |
        """.trimMargin(),
        """
        |        let epoch = &mut self.epochs[crate::packet::Epoch::Application];
        |        // socket-pto-probes: not a PTO's second probe.
        |        if epoch.loss_probes == 0 {
        |            epoch.socket_probes.no_second();
        |        }
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        let epoch = &mut self.epochs[epoch];
        |
        |        epoch.loss_probes = MAX_PTO_PROBES_COUNT.min(self.pto_count as usize);
        |
        |        let sent_packets_iter_limit = if !epoch.lost_frames_pto.is_empty() {
        |            // Skip the search for frames to add to PTO probes if frames
        |            // added in a prior PTO haven't been processed yet.
        |            0
        |        } else {
        |            usize::MAX
        |        };
        |
        |        // Skip packets that have already been acked or lost, and packets
        |        // that don't contain either CRYPTO or STREAM frames and only return as
        |        // many packets as the number of probe packets that will be sent.
        |        let unacked_frames = epoch
        |            .sent_packets
        |            .iter()
        |            .take(sent_packets_iter_limit)
        |            .filter_map(|p| {
        |                if let SentStatus::Sent {
        |                    has_data: true,
        |                    frames,
        |                    ..
        |                } = &p.status
        |                {
        |                    Some(frames)
        |                } else {
        |                    None
        |                }
        |            })
        |            .take(epoch.loss_probes)
        |            .flatten()
        |            .filter(|f| !matches!(f, frame::Frame::DatagramHeader { .. }));
        |
        |        // Retransmit the frames from the oldest sent packets on PTO. However
        |        // the packets are not actually declared lost (so there is no effect to
        |        // congestion control), we just reschedule the data they carried.
        |        //
        |        // This will also trigger sending an ACK and retransmitting frames like
        |        // HANDSHAKE_DONE and MAX_DATA / MAX_STREAM_DATA as well, in addition
        |        // to CRYPTO and STREAM, if the original packet carried them.
        |        epoch.lost_frames_pto.extend(unacked_frames.cloned());
        |
        """.trimMargin(),
        """
        |        let socket_application = epoch == crate::packet::Epoch::Application;
        |        let epoch = &mut self.epochs[epoch];
        |
        |        epoch.loss_probes = MAX_PTO_PROBES_COUNT.min(self.pto_count as usize);
        |
        |        // socket-pto-probes: skipped while frames queued by an earlier PTO wait to be sent. A PTO with stream data to
        |        // re-send sends two probes from its first expiry (RFC 9002 §6.2.4).
        |        if epoch.lost_frames_pto.is_empty() {
        |            let limit = if socket_application {
        |                MAX_PTO_PROBES_COUNT
        |            } else {
        |                epoch.loss_probes
        |            };
        |            let streams = epoch.socket_probes.on_pto(
        |                limit,
        |                self.pto_count,
        |                socket_outstanding(&epoch.sent_packets),
        |                &mut epoch.lost_frames_pto,
        |            );
        |            if streams {
        |                epoch.loss_probes = MAX_PTO_PROBES_COUNT;
        |            }
        |        }
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |    loss_probes: usize,
        |
        """.trimMargin(),
        """
        |    // socket-pto-probes: what the next probes re-send.
        |    socket_probes: crate::recovery::socket_probes::SocketProbes,
        |
        |    loss_probes: usize,
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |    pmtud_lost_bytes: usize,
        |
        """.trimMargin(),
        """
        |    pmtud_lost_bytes: usize,
        |}
        |
        |// socket-pto-probes: the packets neither acknowledged nor declared lost that carry data, oldest first.
        |fn socket_outstanding(
        |    sent: &VecDeque<Sent>,
        |) -> impl Iterator<Item = (u64, &[frame::Frame])> + Clone {
        |    sent.iter()
        |        .filter(|p| p.has_data && p.time_acked.is_none() && p.time_lost.is_none())
        |        .map(|p| (p.pkt_num, p.frames.as_slice()))
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        if let Some(p) = e.sent_packets.iter().find(|p| {
        |            p.has_data && p.time_acked.is_none() && p.time_lost.is_none()
        |        }) {
        |            e.lost_frames_pto.extend_from_slice(&p.frames);
        |        }
        |
        """.trimMargin(),
        """
        |        e.socket_probes.one(
        |            socket_outstanding(&e.sent_packets),
        |            &mut e.lost_frames_pto,
        |        );
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        self.epochs[epoch].lost_frames_count()
        |
        """.trimMargin(),
        """
        |        self.epochs[epoch].lost_frames_count()
        |    }
        |
        |    // socket-pto-probes
        |    fn socket_second_probe(&mut self, epoch: crate::packet::Epoch) {
        |        let e = &mut self.epochs[epoch];
        |        if let Some(first) = e.sent_packets.back() {
        |            e.socket_probes.on_second(
        |                first.pkt_num,
        |                socket_outstanding(&e.sent_packets),
        |                &mut e.lost_frames_pto,
        |            );
        |        }
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        let unacked_iter = epoch
        |            .sent_packets
        |            .iter()
        |            .filter(|p| p.has_data && p.time_acked.is_none() && p.time_lost.is_none())
        |            .take(MAX_PTO_PROBES_COUNT);
        |        for unacked in unacked_iter {
        |            epoch.lost_frames_pto.extend_from_slice(&unacked.frames);
        |        }
        |
        """.trimMargin(),
        """
        |        epoch.socket_probes.on_pto(
        |            MAX_PTO_PROBES_COUNT,
        |            0,
        |            socket_outstanding(&epoch.sent_packets),
        |            &mut epoch.lost_frames_pto,
        |        );
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        let epoch = &mut self.epochs[crate::packet::Epoch::Application];
        |
        """.trimMargin(),
        """
        |        let epoch = &mut self.epochs[crate::packet::Epoch::Application];
        |        // socket-pto-probes: not a PTO's second probe.
        |        if epoch.loss_probes == 0 {
        |            epoch.socket_probes.no_second();
        |        }
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        let epoch = &mut self.epochs[epoch];
        |
        |        epoch.loss_probes =
        |            cmp::min(self.pto_count as usize, MAX_PTO_PROBES_COUNT);
        |
        |        let sent_packets_iter_limit = if !epoch.lost_frames_pto.is_empty() {
        |            // Skip the search for frames to add to PTO probes if frames
        |            // added in a prior PTO haven't been processed yet.
        |            0
        |        } else {
        |            usize::MAX
        |        };
        |
        |        let unacked_iter = epoch.sent_packets
        |            .iter()
        |            .take(sent_packets_iter_limit)
        |            // Skip packets that have already been acked or lost, and packets
        |            // that don't contain either CRYPTO or STREAM frames.
        |            .filter(|p| p.has_data && p.time_acked.is_none() && p.time_lost.is_none())
        |            // Only return as many packets as the number of probe packets that
        |            // will be sent.
        |            .take(epoch.loss_probes);
        |
        |        // Retransmit the frames from the oldest sent packets on PTO. However
        |        // the packets are not actually declared lost (so there is no effect to
        |        // congestion control), we just reschedule the data they carried.
        |        //
        |        // This will also trigger sending an ACK and retransmitting frames like
        |        // HANDSHAKE_DONE and MAX_DATA / MAX_STREAM_DATA as well, in addition
        |        // to CRYPTO and STREAM, if the original packet carried them.
        |        for unacked in unacked_iter {
        |            epoch.lost_frames_pto.extend_from_slice(&unacked.frames);
        |
        """.trimMargin(),
        """
        |        let socket_application = epoch == crate::packet::Epoch::Application;
        |        let epoch = &mut self.epochs[epoch];
        |
        |        epoch.loss_probes =
        |            cmp::min(self.pto_count as usize, MAX_PTO_PROBES_COUNT);
        |
        |        // socket-pto-probes: skipped while frames queued by an earlier PTO wait to be sent. A PTO with stream data to
        |        // re-send sends two probes from its first expiry (RFC 9002 §6.2.4).
        |        if epoch.lost_frames_pto.is_empty() {
        |            let limit = if socket_application {
        |                MAX_PTO_PROBES_COUNT
        |            } else {
        |                epoch.loss_probes
        |            };
        |            let streams = epoch.socket_probes.on_pto(
        |                limit,
        |                self.pto_count,
        |                socket_outstanding(&epoch.sent_packets),
        |                &mut epoch.lost_frames_pto,
        |            );
        |            if streams {
        |                epoch.loss_probes = MAX_PTO_PROBES_COUNT;
        |            }
        |
        """.trimMargin(),
    )
}

/**
 * A client whose handshake the server has not answered sends two probes from its first PTO, and never more than two
 * datagrams a PTO.
 *
 * **Why.** quiche sends one probe on the first PTO, about a second in, and two on each after it. Most of the short
 * downloads that fail at 30 % loss are clients whose first packets were all lost (docs/perf-log.md).
 *
 * The edits, in both recovery implementations:
 *  - until the server acknowledges a Handshake or 1-RTT packet, or confirms the handshake, a PTO with handshake data to
 *    re-send sends two probes. A probe with none, sent to let a server past its anti-amplification limit, is as it was.
 *    A server never waits for that answer, so nothing of its changes.
 *  - a Handshake PTO that re-sends 1-RTT data beside its probe ([patchQuicheHandshakeProbeCarriesAppData]) sends one
 *    Handshake probe: the 1-RTT data has a datagram of its own, and RFC 9002 §6.2.4 allows two. It was three from the
 *    second PTO.
 *
 * The timeout and its backoff are unchanged, so against base a connect that is never answered sends one datagram more.
 * Reproduced by `PtoProbeTestSuite`.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheClientHandshakeProbes(sourceDir: File) {
    val marker = "socket-client-handshake-probes"
    val recovery = sourceDir.resolve("quiche/src/recovery")
    val implementations = listOf("congestion", "gcongestion").map { recovery.resolve("$it/recovery.rs") }
    if (implementations.any { !it.exists() }) return

    for (file in implementations) {
        if (file.readText().contains(marker)) continue

        fun replaceOnce(
            anchor: String,
            replacement: String,
        ) {
            val text = file.readText()
            if (text.split(anchor).size != 2) {
                throw GradleException(
                    "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.relativeTo(recovery)} — a " +
                        "quiche bump or another patch moved it. Re-fit patchQuicheClientHandshakeProbes, and keep PtoProbeTestSuite.",
                )
            }
            file.writeText(text.replace(anchor, replacement))
        }

        replaceOnce(
            """
            |            let limit = if socket_application {
            |
            """.trimMargin(),
            """
            |            // $marker: and so does a client's PTO until the server answers its handshake.
            |            let socket_unanswered = !handshake_status.peer_verified_address;
            |            let limit = if socket_application || socket_unanswered {
            |
            """.trimMargin(),
        )
        replaceOnce(
            """
            |            if streams {
            |
            """.trimMargin(),
            """
            |            if streams ||
            |                (socket_unanswered && !epoch.lost_frames_pto.is_empty())
            |            {
            |
            """.trimMargin(),
        )
        replaceOnce(
            """
            |        if e.has_lost_frames() {
            |            return;
            |        }
            |        e.socket_probes.one(
            |            socket_outstanding(&e.sent_packets),
            |            &mut e.lost_frames_pto,
            |        );
            |
            """.trimMargin(),
            """
            |        if !e.has_lost_frames() {
            |            e.socket_probes.one(
            |                socket_outstanding(&e.sent_packets),
            |                &mut e.lost_frames_pto,
            |            );
            |        }
            |        // $marker: one Handshake probe beside it, two datagrams in all (RFC 9002 §6.2.4).
            |        if e.has_lost_frames() {
            |            let probing = &mut self.epochs[crate::packet::Epoch::Handshake];
            |            probing.loss_probes = probing.loss_probes.min(1);
            |        }
            |
            """.trimMargin(),
        )
    }
    logger.lifecycle("Patched quiche source: a client's unanswered handshake sends two probes from its first PTO")
}

/**
 * A path with no RTT sample takes its PTO from the time the handshake took, not from the 333 ms assumed at the start.
 *
 * **Why.** A server whose client acknowledges nothing in the Handshake space discards that space's keys with no RTT
 * sample, though the Finished answered its flight one round trip later. Its first PTO was then about a second on a
 * 34 ms path (quic-interop-runner `handshakeloss`, xquic client, run 48196453543).
 *
 * The edits:
 *  - the connection notes when its first packet left. When the handshake completes, the time since is at least one round
 *    trip, whichever packet was lost, re-sent or answered late, so it can only be too long. `SocketFirstPto` uses three
 *    times it, at least 30 ms, as the PTO before `max_ack_delay` (RFC 9002 §6.2.1), and only where that is shorter.
 *  - the first RTT sample ends it. One longer than that PTO and `max_ack_delay` is a late acknowledgement, not a round
 *    trip (a 15.6 s one made a 55 s PTO), and the PTO then
 *    follows the samples after it, with the handshake's time until there is one.
 *
 * The RTT estimate itself, and so loss detection and congestion control, is untouched. Backoff still doubles.
 * Reproduced by `FirstPtoFromHandshakeTests`.
 *
 * **Idempotent and loud** (the [patchQuicheForCallerClock] discipline).
 */
fun patchQuicheFirstPtoFromHandshake(sourceDir: File) {
    val marker = "socket-first-pto-from-handshake"
    val src = sourceDir.resolve("quiche/src")
    val libRs = src.resolve("lib.rs")
    val recoveryRs = src.resolve("recovery/mod.rs")
    val legacyRs = src.resolve("recovery/congestion/recovery.rs")
    val gcongestionRs = src.resolve("recovery/gcongestion/recovery.rs")
    if (listOf(libRs, recoveryRs, legacyRs, gcongestionRs).any { !it.exists() }) return
    if (libRs.readText().contains(marker)) return

    fun replaceOnce(
        file: File,
        anchor: String,
        replacement: String,
    ) {
        val text = file.readText()
        if (text.split(anchor).size != 2) {
            throw GradleException(
                "$marker: `${anchor.trim().lines().first()}` not found exactly once in ${file.relativeTo(src)} — a quiche " +
                    "bump or another patch moved it. Re-fit patchQuicheFirstPtoFromHandshake, and keep FirstPtoFromHandshakeTests.",
            )
        }
        file.writeText(text.replace(anchor, replacement))
    }

    replaceOnce(
        libRs,
        """
        |    // socket-probe-datagram-carries-handshake: the lowest space the datagram being built may take a packet from.
        |
        """.trimMargin(),
        """
        |    // socket-first-pto-from-handshake: when our first packet was sent.
        |    socket_first_sent: Option<Instant>,
        |
        |    // socket-probe-datagram-carries-handshake: the lowest space the datagram being built may take a packet from.
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |            socket_flight_resends: 0,
        |
        """.trimMargin(),
        """
        |            socket_flight_resends: 0,
        |
        |            socket_first_sent: None,
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |        // socket-one-rtt-ack-confirms
        |
        """.trimMargin(),
        """
        |        // socket-first-pto-from-handshake
        |        self.socket_first_sent.get_or_insert(now);
        |
        |        // socket-one-rtt-ack-confirms
        |
        """.trimMargin(),
    )
    replaceOnce(
        libRs,
        """
        |            // The handshake is considered confirmed at the server when the
        |
        """.trimMargin(),
        """
        |            // socket-first-pto-from-handshake: at least a round trip, whatever was lost or re-sent on the way.
        |            if let (Some(first_sent), Ok(path)) =
        |                (self.socket_first_sent, self.paths.get_active_mut())
        |            {
        |                path.recovery.socket_handshake_took(
        |                    now.saturating_duration_since(first_sent),
        |                );
        |            }
        |
        |            // The handshake is considered confirmed at the server when the
        |
        """.trimMargin(),
    )
    replaceOnce(
        recoveryRs,
        """
        |#[enum_dispatch::enum_dispatch]
        |
        """.trimMargin(),
        """
        |// socket-first-pto-from-handshake: what a path's PTO is computed from until it has an RTT sample worth using.
        |#[derive(Clone, Copy, Debug, PartialEq, Eq)]
        |pub(crate) enum SocketFirstPto {
        |    /// The RTT estimate, which starts from the configured initial RTT.
        |    Estimate,
        |    /// The time the handshake took, at least one round trip. No RTT sample has been taken.
        |    Handshake(Duration),
        |    /// The same: the one RTT sample taken is an acknowledgement that came too late to be a round trip.
        |    LateSample(Duration),
        |    /// The RTT samples after a late one, which the estimate takes many more to forget.
        |    Since { smoothed: Duration, var: Duration },
        |}
        |
        |impl SocketFirstPto {
        |    /// No handshake measures a shorter round trip than this.
        |    const FLOOR: Duration = Duration::from_millis(10);
        |
        |    /// The handshake took `took` from our first packet. Never raises the PTO an unsampled estimate gives.
        |    pub(crate) fn measured(took: Duration, estimate: &rtt::RttStats) -> Self {
        |        let rtt = took.max(Self::FLOOR);
        |        if estimate.has_first_rtt_sample || rtt >= estimate.rtt() {
        |            SocketFirstPto::Estimate
        |        } else {
        |            SocketFirstPto::Handshake(rtt)
        |        }
        |    }
        |
        |    /// An RTT sample: the estimate takes over, unless the first is longer than the PTO the handshake's time sets.
        |    pub(crate) fn sampled(self, sample: Duration, max_ack_delay: Duration) -> Self {
        |        match self {
        |            SocketFirstPto::Handshake(rtt) if sample > Self::pto_of(rtt) + max_ack_delay =>
        |                SocketFirstPto::LateSample(rtt),
        |            SocketFirstPto::Estimate | SocketFirstPto::Handshake(_) =>
        |                SocketFirstPto::Estimate,
        |            SocketFirstPto::LateSample(_) => SocketFirstPto::Since {
        |                smoothed: sample,
        |                var: sample / 2,
        |            },
        |            // RFC 9002 §5.3.
        |            SocketFirstPto::Since { smoothed, var } => SocketFirstPto::Since {
        |                smoothed: (smoothed * 7 + sample) / 8,
        |                var: (var * 3 + smoothed.abs_diff(sample)) / 4,
        |            },
        |        }
        |    }
        |
        |    /// The PTO without max_ack_delay (RFC 9002 §6.2.1), given what the estimate says.
        |    pub(crate) fn pto(self, estimate: Duration) -> Duration {
        |        match self {
        |            SocketFirstPto::Estimate => estimate,
        |            SocketFirstPto::Handshake(rtt) | SocketFirstPto::LateSample(rtt) =>
        |                std::cmp::min(estimate, Self::pto_of(rtt)),
        |            SocketFirstPto::Since { smoothed, var } =>
        |                std::cmp::min(estimate, smoothed + std::cmp::max(var * 4, GRANULARITY)),
        |        }
        |    }
        |
        |    // smoothed_rtt + 4 * rttvar after one sample of `rtt`.
        |    fn pto_of(rtt: Duration) -> Duration {
        |        rtt * 3
        |    }
        |}
        |
        |#[enum_dispatch::enum_dispatch]
        |
        """.trimMargin(),
    )
    replaceOnce(
        recoveryRs,
        """
        |    fn socket_probe_past_cwnd(&mut self);
        |
        """.trimMargin(),
        """
        |    fn socket_probe_past_cwnd(&mut self);
        |
        |    // socket-first-pto-from-handshake: the handshake took `took`, from our first packet to its completion.
        |    fn socket_handshake_took(&mut self, took: Duration);
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |    rtt_stats: RttStats,
        |
        """.trimMargin(),
        """
        |    // socket-first-pto-from-handshake
        |    socket_first_pto: crate::recovery::SocketFirstPto,
        |
        |    rtt_stats: RttStats,
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |            socket_pto_ceiling: crate::recovery::SocketPtoCeiling::Unset,
        |
        """.trimMargin(),
        """
        |            socket_pto_ceiling: crate::recovery::SocketPtoCeiling::Unset,
        |
        |            socket_first_pto: crate::recovery::SocketFirstPto::Estimate,
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        let mut duration = self.pto() * 2_u32.saturating_pow(self.pto_count);
        |
        """.trimMargin(),
        """
        |        // socket-first-pto-from-handshake
        |        let mut duration = self.socket_first_pto.pto(self.pto()) *
        |            2_u32.saturating_pow(self.pto_count);
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |            // socket-handshake-pto-ceiling-v3: the first sample in the application space after confirmation releases the ceiling.
        |
        """.trimMargin(),
        """
        |            // socket-first-pto-from-handshake
        |            self.socket_first_pto = self
        |                .socket_first_pto
        |                .sampled(latest_rtt, self.rtt_stats.max_ack_delay);
        |            // socket-handshake-pto-ceiling-v3: the first sample in the application space after confirmation releases the ceiling.
        |
        """.trimMargin(),
    )
    replaceOnce(
        gcongestionRs,
        """
        |        epoch.loss_probes = epoch.loss_probes.max(1);
        |
        """.trimMargin(),
        """
        |        epoch.loss_probes = epoch.loss_probes.max(1);
        |    }
        |
        |    // socket-first-pto-from-handshake
        |    fn socket_handshake_took(&mut self, took: Duration) {
        |        self.socket_first_pto = crate::recovery::SocketFirstPto::measured(took, &self.rtt_stats);
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |    rtt_stats: RttStats,
        |
        """.trimMargin(),
        """
        |    // socket-first-pto-from-handshake
        |    socket_first_pto: crate::recovery::SocketFirstPto,
        |
        |    rtt_stats: RttStats,
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |            socket_pto_ceiling: crate::recovery::SocketPtoCeiling::Unset,
        |
        """.trimMargin(),
        """
        |            socket_pto_ceiling: crate::recovery::SocketPtoCeiling::Unset,
        |
        |            socket_first_pto: crate::recovery::SocketFirstPto::Estimate,
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        let mut duration = self.pto() * 2_u32.saturating_pow(self.pto_count);
        |
        """.trimMargin(),
        """
        |        // socket-first-pto-from-handshake
        |        let mut duration = self.socket_first_pto.pto(self.pto()) *
        |            2_u32.saturating_pow(self.pto_count);
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |            // socket-handshake-pto-ceiling-v3: the first sample in the application space after confirmation releases the ceiling.
        |
        """.trimMargin(),
        """
        |            // socket-first-pto-from-handshake
        |            self.socket_first_pto = self
        |                .socket_first_pto
        |                .sampled(latest_rtt, self.rtt_stats.max_ack_delay);
        |            // socket-handshake-pto-ceiling-v3: the first sample in the application space after confirmation releases the ceiling.
        |
        """.trimMargin(),
    )
    replaceOnce(
        legacyRs,
        """
        |        epoch.loss_probes = epoch.loss_probes.max(1);
        |
        """.trimMargin(),
        """
        |        epoch.loss_probes = epoch.loss_probes.max(1);
        |    }
        |
        |    // socket-first-pto-from-handshake
        |    fn socket_handshake_took(&mut self, took: Duration) {
        |        self.socket_first_pto = crate::recovery::SocketFirstPto::measured(took, &self.rtt_stats);
        |
        """.trimMargin(),
    )
}

/**
 * Patch quiche's build.rs so the **linux** cdylib gets an UNVERSIONED soname (`libquiche.so`).
 *
 * quiche's `build.rs` calls `cdylib_link_lines::metabuild()`, which — on linux — emits
 * `-Wl,-soname,libquiche.so.<major>` (e.g. `libquiche.so.0`). We ship and extract the file as plain
 * `libquiche.so`, and the JNI shim DT_NEEDEDs that exact name; a versioned soname would make the shim
 * depend on `libquiche.so.0`, which we never ship. (Android's metabuild branch already emits an
 * unversioned soname; macOS uses install_name, retargeted to @rpath post-build.) `-C link-arg` can't
 * win — metabuild's `rustc-cdylib-link-arg` is appended *after* it — so we fix it at the source: emit
 * our own `-soname` right after the metabuild call, making it the last (winning) `-soname` on the link
 * line. This is the underlying fix; no post-build ELF/soname surgery is needed.
 *
 * Idempotent (marker-guarded); a missing metabuild block throws rather than shipping a versioned soname.
 */
fun patchQuicheBuildRsForUnversionedSoname(sourceDir: File) {
    val buildRs = sourceDir.resolve("quiche/src/build.rs")
    if (!buildRs.exists()) return
    val text = buildRs.readText()
    if (text.contains("socket-unversioned-soname")) return // already patched

    val original =
        """
        |    if target_os != "windows" {
        |        cdylib_link_lines::metabuild();
        |    }
        """.trimMargin()
    if (!text.contains(original)) {
        throw GradleException(
            "socket-unversioned-soname: the `cdylib_link_lines::metabuild()` block was not found in " +
                "quiche/src/build.rs. A quiche bump reshaped it — re-fit patchQuicheBuildRsForUnversionedSoname " +
                "so the linux cdylib keeps the unversioned `libquiche.so` soname the JNI shim DT_NEEDEDs.",
        )
    }

    val replacement =
        """
        |    if target_os != "windows" {
        |        cdylib_link_lines::metabuild();
        |        // socket-unversioned-soname: metabuild versions the linux soname (libquiche.so.<major>),
        |        // but we ship/extract plain libquiche.so and the JNI shim DT_NEEDEDs that exact name.
        |        // Emitted after metabuild so it is the last -soname on the link line and wins.
        |        if target_os == "linux" {
        |            println!("cargo:rustc-cdylib-link-arg=-Wl,-soname,libquiche.so");
        |        }
        |    }
        """.trimMargin()

    buildRs.writeText(text.replace(original, replacement))
    logger.lifecycle("Patched quiche build.rs: unversioned linux cdylib soname (libquiche.so)")
}

/**
 * Patch quiche's SOURCE so its internal clock is **caller-drivable** for deterministic simulation
 * (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §6.1, phase P7). This retires the long-standing "quiche FFI is not
 * caller-clocked" cap: with it, a Tier-A QUIC sim can pin libquiche's loss/PTO/RTT/pacing/congestion clock
 * to virtual time and go bit-exact instead of "trace-prefix-exact ±1 datagram".
 *
 * quiche reads the monotonic clock at **over a hundred `Instant::now()` sites across ~20 files** (leaf modules —
 * `minmax`, `delivery_rate`, the congestion controllers — read it directly, so a per-`Connection` field
 * can't reach them) plus **one** `pkt_space.largest_rx_pkt_time.elapsed()` (which is `Instant::now() -
 * self` under the hood). A per-field clock is therefore intractable; the tractable shape is a uniform
 * mechanical substitution to a crate-internal `crate::now()` that returns a **thread-local virtual
 * instant when the calling thread has set one, else the real `Instant::now()`**. quiche is single-threaded
 * per connection in our usage and the Kotlin driver pushes the virtual time in the same synchronous frame
 * as each connection call ([CallerClockQuicheApi]), so the thread-local is sound and **zero cost / zero
 * behaviour change in production** (nothing ever sets it → `now()` is a plain `Instant::now()`).
 *
 * Four edits, all inside the git clone (like the two `build.rs` patches — a maintained source patch, not a
 * fork or a binary swap):
 *  1. rewrite every `Instant::now()` (and the one `.elapsed()`) across the `quiche/src` Rust tree → `crate::now()`;
 *  2. append the `crate::now()` machinery (thread-local + fixed anchor + set/clear) to `lib.rs`;
 *  3. append the C FFI entries `quiche_set_virtual_time_nanos` / `quiche_clear_virtual_time` to `ffi.rs`;
 *  4. declare those two in `quiche/include/quiche.h` so the K/N cinterop generates bindings for them.
 *
 * **Idempotent and crash-safe.** Guarded by a `socket-caller-clock` marker in `lib.rs` that is written
 * **last**, so the marker is present only when all four edits succeeded; a partial run re-does the
 * (idempotent) rewrite and the individually-guarded appends. **Fails loudly on drift:** after the rewrite
 * it asserts no `Instant::now()`/`.elapsed()` remains (a quiche bump that adds a clock site, or changes the
 * `.elapsed()` expression, throws here instead of silently leaving a real-time read un-clocked).
 *
 * That many sites across recovery internals is a wider blast radius than the two `build.rs` patches — it will
 * conflict more often on bumps, which is exactly why upstreaming a pluggable clock to Cloudflare is the
 * real long-term plan (RFC §6.1); this patch is what we carry until that lands.
 */
fun patchQuicheForCallerClock(sourceDir: File) {
    val srcDir = sourceDir.resolve("quiche/src")
    val libRs = srcDir.resolve("lib.rs")
    if (!libRs.exists()) return
    if (libRs.readText().contains("socket-caller-clock")) return // marker written last → already fully patched

    // 1. Route every internal clock read through crate::now(). Idempotent: once rewritten there is nothing
    //    left to match. The lone `.elapsed()` on a stored Instant is `Instant::now() - self`, so it must be
    //    routed too (targeted replace — there is exactly one such site).
    val elapsedSite = "pkt_space.largest_rx_pkt_time.elapsed()"
    val elapsedRewrite = "crate::now().saturating_duration_since(pkt_space.largest_rx_pkt_time)"
    var rewrittenSites = 0
    srcDir.walkTopDown().filter { it.isFile && it.extension == "rs" }.forEach { f ->
        val before = f.readText()
        rewrittenSites += before.split("Instant::now()").size - 1 + before.split(elapsedSite).size - 1
        val after =
            before
                .replace("std::time::Instant::now()", "crate::now()")
                .replace("Instant::now()", "crate::now()")
                .replace(elapsedSite, elapsedRewrite)
        if (after != before) f.writeText(after)
    }

    // 2. Assert the rewrite was total BEFORE re-introducing a real read in the appended machinery — a bump
    //    that adds a clock site (or renames the `.elapsed()` receiver) trips this instead of drifting.
    val stray =
        srcDir
            .walkTopDown()
            .filter { it.isFile && it.extension == "rs" }
            .filter { it.readText().let { t -> t.contains("Instant::now()") || t.contains(".elapsed()") } }
            .map { it.relativeTo(srcDir).path }
            .toList()
    if (stray.isNotEmpty()) {
        throw GradleException(
            "socket-caller-clock: un-clocked time read(s) remain after rewrite in $stray — a quiche bump " +
                "added an Instant::now()/.elapsed() site. Extend patchQuicheForCallerClock before shipping.",
        )
    }

    // 3. C FFI entries (thread-local, no conn handle — quiche is single-threaded per connection). Appended
    //    at ffi.rs module scope; guarded so a partial re-run does not double-append.
    val ffiRs = srcDir.resolve("ffi.rs")
    if (ffiRs.exists() && !ffiRs.readText().contains("quiche_set_virtual_time_nanos")) {
        val ffiBlock =
            """
            |
            |// socket-caller-clock (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §6.1): drive the per-thread virtual
            |// clock read by crate::now(). Simulation-only; production never calls these.
            |#[no_mangle]
            |pub extern "C" fn quiche_set_virtual_time_nanos(nanos: u64) {
            |    crate::set_virtual_time_nanos(nanos);
            |}
            |
            |#[no_mangle]
            |pub extern "C" fn quiche_clear_virtual_time() {
            |    crate::clear_virtual_time();
            |}
            |
            |// socket-monotonic-pin: production. Pins this thread's clock to `nanos` of the platform monotonic
            |// clock, the instant a run-to-completion loop read once for its pass; 1 when pinned, 0 where an
            |// Instant is not a monotonic timespec (Apple, Windows) and nothing was pinned.
            |#[no_mangle]
            |pub extern "C" fn quiche_pin_monotonic_time_nanos(nanos: u64) -> i32 {
            |    crate::pin_monotonic_time_nanos(nanos)
            |}
            """.trimMargin()
        ffiRs.appendText("\n" + ffiBlock + "\n")
    }

    // 4. Declare in the public header so the K/N cinterop (Quiche.def → quiche.h) generates bindings.
    val header = sourceDir.resolve("quiche/include/quiche.h")
    if (header.exists() && !header.readText().contains("quiche_set_virtual_time_nanos")) {
        val anchor =
            """
            |#if defined(__cplusplus)
            |}  // extern C
            |#endif
            """.trimMargin()
        val headerDecls =
            """
            |// socket-caller-clock (RFC §6.1): pin/release this thread's virtual monotonic clock for
            |// deterministic simulation. Simulation-only; unset in production.
            |void quiche_set_virtual_time_nanos(uint64_t nanos);
            |void quiche_clear_virtual_time(void);
            |
            |// socket-monotonic-pin: pin this thread's clock to a CLOCK_MONOTONIC reading in nanoseconds;
            |// returns 1 when pinned, 0 where the platform's Instant is not that clock (nothing pinned).
            |// Released by quiche_clear_virtual_time.
            |int quiche_pin_monotonic_time_nanos(uint64_t nanos);
            |
            |#if defined(__cplusplus)
            |}  // extern C
            |#endif
            """.trimMargin()
        val headerText = header.readText()
        if (!headerText.contains(anchor)) {
            throw GradleException(
                "socket-caller-clock: could not find the closing extern-C guard in quiche.h to declare the " +
                    "virtual-clock FFI — quiche.h layout changed on a bump. Re-fit patchQuicheForCallerClock.",
            )
        }
        header.writeText(headerText.replaceFirst(anchor, headerDecls))
    }

    // 5. The crate::now() machinery — appended LAST so the `socket-caller-clock` marker (present in this
    //    block) guarantees, when seen on re-entry, that every step above completed. Crate-root items reachable
    //    as `crate::now()` / `crate::set_virtual_time_nanos()` from every leaf module.
    val clockModule =
        """
        |
        |// ---- socket-caller-clock (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §6.1) ----
        |// Every internal `Instant::now()` was rewritten to `crate::now()`. In production nothing sets the
        |// thread-local, so `now()` is a straight `Instant::now()` (one thread-local read; no behaviour
        |// change). A deterministic-simulation harness pins the clock per-thread via the FFI in ffi.rs.
        |thread_local! {
        |    static SOCKET_VIRTUAL_NOW: std::cell::Cell<Option<std::time::Instant>> =
        |        std::cell::Cell::new(None);
        |}
        |
        |// A fixed per-process monotonic anchor. Injected virtual nanos are measured relative to it; quiche
        |// only ever subtracts two `Instant`s, so the absolute anchor is irrelevant as long as it is stable.
        |fn socket_clock_anchor() -> std::time::Instant {
        |    static ANCHOR: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
        |    *ANCHOR.get_or_init(socket_real_now)
        |}
        |
        |// The one real clock read in the crate; the rewrite left this spelling untouched (appended after it ran).
        |fn socket_real_now() -> std::time::Instant {
        |    std::time::Instant::now()
        |}
        |
        |/// The clock every rewritten call site reads: the calling thread's pinned virtual instant when set,
        |/// else the real monotonic clock (production).
        |pub(crate) fn now() -> std::time::Instant {
        |    SOCKET_VIRTUAL_NOW.with(|c| c.get()).unwrap_or_else(socket_real_now)
        |}
        |
        |/// Pin the calling thread's clock to `nanos` from the anchor (driven by the C FFI).
        |pub(crate) fn set_virtual_time_nanos(nanos: u64) {
        |    let t = socket_clock_anchor() + std::time::Duration::from_nanos(nanos);
        |    SOCKET_VIRTUAL_NOW.with(|c| c.set(Some(t)));
        |}
        |
        |/// Release the calling thread's pin, restoring the real clock.
        |pub(crate) fn clear_virtual_time() {
        |    SOCKET_VIRTUAL_NOW.with(|c| c.set(None));
        |}
        |
        |/// Pin the calling thread's clock to `nanos` of CLOCK_MONOTONIC: an Instant here IS that timespec, as
        |/// ffi.rs's std_time_to_c relies on too. 1 when pinned.
        |#[cfg(not(any(target_os = "macos", target_os = "ios", target_os = "windows")))]
        |pub(crate) fn pin_monotonic_time_nanos(nanos: u64) -> i32 {
        |    const MONOTONIC_ZERO: std::time::Instant = unsafe { std::mem::transmute(std::time::UNIX_EPOCH) };
        |    let t = MONOTONIC_ZERO + std::time::Duration::from_nanos(nanos);
        |    SOCKET_VIRTUAL_NOW.with(|c| c.set(Some(t)));
        |    1
        |}
        |
        |/// Apple and Windows: an Instant is not a monotonic timespec, so nothing is pinned. 0.
        |#[cfg(any(target_os = "macos", target_os = "ios", target_os = "windows"))]
        |pub(crate) fn pin_monotonic_time_nanos(_nanos: u64) -> i32 {
        |    0
        |}
        |// ---- end socket-caller-clock ----
        """.trimMargin()
    libRs.appendText("\n" + clockModule + "\n")
    logger.lifecycle("Patched quiche source: caller-clock (crate::now() over $rewrittenSites sites + virtual-time FFI)")
}

/**
 * `Handshake::set_quic_transport_params` encodes the local transport parameters into a 128-byte array and fails with
 * `BufferTooShort` when they do not fit, which makes `quiche_accept` answer NULL. A server answering a Retry sends the
 * original and retry source connection ids, its own id, a stateless reset token and every limit; with datagrams and a 30 s
 * idle timeout that is more than 128 bytes, so no connection that redeemed a Retry token could be accepted. The array
 * is 512 bytes, above the most the encoder can write.
 */
fun patchQuicheTransportParamsFitTheirBuffer(sourceDir: File) {
    val marker = "socket-transport-params-fit-their-buffer"
    val tlsRs = sourceDir.resolve("quiche/src/tls/mod.rs")
    if (!tlsRs.exists()) return
    val text = tlsRs.readText()
    if (text.contains(marker)) return // already patched

    val anchor = "        let mut raw_params = [0; 128];\n"
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: `let mut raw_params = [0; 128];` was not found exactly once in quiche's tls/mod.rs. A quiche bump " +
                "moved the transport parameter buffer, or upstream enlarged it: delete patchQuicheTransportParamsFitTheirBuffer " +
                "and its call site, and keep CoreRetryDatagramsPublicTests, which proves a server with datagrams accepts a connection " +
                "that redeemed a Retry token.",
        )
    }
    tlsRs.writeText(
        text.replace(
            anchor,
            "        // $marker: every parameter at its widest is about 250 bytes.\n        let mut raw_params = [0; 512];\n",
        ),
    )
    logger.lifecycle("Patched quiche source: transport parameters are encoded into a 512-byte buffer")
}

/**
 * `send_single` limits every packet to the congestion window's room, so with the window full a closing connection could
 * not fit its CONNECTION_CLOSE frame: a client closed in the middle of a bulk write sent nothing until the peer's
 * acknowledgements opened the window, and sent no 1-RTT copy beside its Handshake close once the first took the room left.
 * A packet with a CONNECTION_CLOSE is not subject to congestion control (RFC 9002 section 7). A closing connection no
 * longer limits its packet by the window.
 */
fun patchQuicheCloseIgnoresCongestionWindow(sourceDir: File) {
    val marker = "socket-close-ignores-congestion-window"
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    if (!libRs.exists()) return
    val text = libRs.readText()
    if (text.contains(marker)) return // already patched

    val anchor =
        """
        |        left = cmp::min(
        |            left,
        |            // Bytes consumed by ACK frames.
        |            cwnd_available.saturating_sub(left_before_packing_ack_frame - left),
        |        );
        |
        """.trimMargin()
    if (text.split(anchor).size != 2) {
        throw GradleException(
            "$marker: the congestion window's limit of a packet was not found exactly once in quiche's lib.rs. A quiche " +
                "bump reshaped send_single. Re-fit the anchor, or delete this patch if quiche sends a CONNECTION_CLOSE " +
                "past the window, and keep QuicheCloseIgnoresCongestionWindowTests. Anchor:\n$anchor",
        )
    }
    val replacement =
        """
        |        // $marker: a CONNECTION_CLOSE is not subject to congestion control (RFC 9002 section 7).
        |        if !is_closing {
        |            left = cmp::min(
        |                left,
        |                // Bytes consumed by ACK frames.
        |                cwnd_available.saturating_sub(left_before_packing_ack_frame - left),
        |            );
        |        }
        |
        """.trimMargin()
    libRs.writeText(text.replace(anchor, replacement))
    logger.lifecycle("Patched quiche source: a closing connection's packet is not limited by the congestion window")
}

/**
 * Patch quiche's `ffi.rs` so `pub struct TransportParams` carries **`#[repr(C)]`**.
 *
 * **Upstream bug.** `TransportParams` is the out-parameter of `quiche_conn_peer_transport_params`, and
 * `quiche/include/quiche.h` declares it as a plain C struct — ten `uint64_t`, then `bool
 * peer_disable_active_migration`, then `uint64_t peer_active_conn_id_limit`, then `ssize_t
 * peer_max_datagram_frame_size`. But the Rust definition has **no `#[repr(C)]`**, while its immediate
 * neighbours `Stats` (ffi.rs ~1325) and `PathStats` (~1437) both do — in every release from 0.28.0 through 0.30.0.
 * Without the attribute rustc is free to reorder by alignment, and it does: the 1-byte `bool` sinks to the
 * end of the record. Measured, mutation-proven, on both K/N cinterop and JVM FFM:
 *
 * | offset | quiche.h claims                  | rustc actually emits             |
 * |--------|----------------------------------|----------------------------------|
 * | 0..72  | the ten `uint64_t`               | correct (all ten verified)       |
 * | 80     | `peer_disable_active_migration`  | `peer_active_conn_id_limit`      |
 * | 88     | `peer_active_conn_id_limit`      | `peer_max_datagram_frame_size`   |
 * | 96     | `peer_max_datagram_frame_size`   | `peer_disable_active_migration`  |
 *
 * `sizeof` is 104 either way — which is exactly why nothing caught it. Every caller that trusts the header
 * reads `peer_active_conn_id_limit` (a small non-zero count) where the `bool` should be, so
 * [QuicheApi.connPeerMigrationPermission] answered `Forbidden` on essentially every connection and active
 * migration silently vanished — a **silent kill switch**, no error anywhere.
 *
 * Fixing it here, at the source, is the only representable option: `repr(Rust)` field order carries no
 * stability guarantee across rustc versions, and the K/N cinterop generates its accessors from the header's
 * struct — it cannot address a hand-computed offset without abandoning the generated type entirely.
 *
 * **Tracked as DitchOoM/socket#388** (https://github.com/DitchOoM/socket/issues/388). The decision recorded
 * there: patch our builds now, track it in this repo, report upstream to cloudflare/quiche eventually but do
 * not block on it.
 *
 * **Idempotent and loud in both directions** (mirroring [patchQuicheForCallerClock]'s discipline):
 * an already-applied marker returns; an anchor that has moved throws; and an upstream that has *fixed*
 * this — `#[repr(C)]` already above the struct without our marker — also throws, so a quiche bump surfaces
 * as a build failure telling you to delete this patch, never as a silent double-attribute or a no-op.
 * When that day comes the correct move is to **delete this patch and keep `CoreBackendBindingTests`**:
 * the patch is the workaround, the neighbour-field guard is the thing that proves the ABI is right, and it
 * is still the only check that can catch a future regression (see #388).
 */
fun patchQuicheTransportParamsRepr(sourceDir: File) {
    val ffiRs = sourceDir.resolve("quiche/src/ffi.rs")
    if (!ffiRs.exists()) return
    val text = ffiRs.readText()
    if (text.contains("socket-transport-params-repr-c")) return // already patched

    val anchor = "\npub struct TransportParams {\n"
    if (!text.contains(anchor)) {
        throw GradleException(
            "socket-transport-params-repr-c (DitchOoM/socket#388): `pub struct TransportParams {` not found in " +
                "quiche/src/ffi.rs. Either a quiche bump moved/renamed the struct behind " +
                "quiche_conn_peer_transport_params, or upstream fixed the missing #[repr(C)] and reshaped this " +
                "code. If upstream fixed it: DELETE patchQuicheTransportParamsRepr and its call site, and KEEP " +
                "CoreBackendBindingTests — the guard is what proves the ABI, the patch was only the " +
                "workaround. Otherwise re-fit the patch and re-verify the field order against " +
                "quiche/include/quiche.h before shipping. See https://github.com/DitchOoM/socket/issues/388",
        )
    }
    if (text.contains("#[repr(C)]$anchor")) {
        throw GradleException(
            "socket-transport-params-repr-c (DitchOoM/socket#388): quiche's TransportParams already carries " +
                "#[repr(C)] — upstream has fixed the layout bug this patch works around. DELETE " +
                "patchQuicheTransportParamsRepr and its call site (do not double-apply the attribute), and KEEP " +
                "CoreBackendBindingTests, which is the regression guard and outlives the patch. " +
                "See https://github.com/DitchOoM/socket/issues/388",
        )
    }

    val replacement =
        """
        |
        |// socket-transport-params-repr-c: upstream omits #[repr(C)] here while its neighbours Stats and
        |// PathStats both have it, so rustc reorders the fields by alignment and sinks the 1-byte
        |// `disable_active_migration` past the two integers that follow it — silently disagreeing with the
        |// layout quiche/include/quiche.h declares (sizeof matches at 104 either way, so nothing catches it).
        |// Every reader of quiche_conn_peer_transport_params then reads active_conn_id_limit as the bool.
        |#[repr(C)]
        |pub struct TransportParams {
        |
        """.trimMargin()

    ffiRs.writeText(text.replaceFirst(anchor, replacement))
    logger.lifecycle("Patched quiche source: #[repr(C)] on ffi.rs TransportParams (peer transport-params ABI)")
}

/**
 * Patch quiche so a path the connection has migrated away from can actually be **released**: retiring
 * its DCID must stick, instead of quiche immediately handing the dead path a fresh one.
 *
 * **Why this is needed (DitchOoM/socket#395).** quiche caps its internal path table at
 * `max_concurrent_paths = active_conn_id_limit` (4 here), and `make_room_for_new_path` (path.rs) can
 * only evict a path that is `unused()` — not active AND `active_dcid_seq.is_none()`. `migrate()` never
 * clears the old path's DCID, and *two* separate mechanisms undo any attempt to clear it:
 *
 *  1. `retire_dcid` — the API RFC 9000 §9.5 says a client SHOULD call for the CID used on the path it
 *     migrated away from — re-links a spare DCID to the retired path's `pid` whenever one is available
 *     (the normal case, since the peer keeps the pool topped up).
 *  2. `recv()`'s frame-processing tail refills a spare DCID into ANY path whose `active_dcid_seq` is
 *     None, on **every received packet** — so even a successful clear is resurrected one packet later
 *     (measured via instrumented builds: `link_dcid seq=2 pid=0` on the packet after
 *     RETIRE_CONNECTION_ID(0)).
 *
 * Net effect: the table fills by one pinned path per migration, each pin burns a spare CID, and the
 * 4th migration fails — exactly when a flapping mobile network needs migration most.
 *
 * Three edits, one semantic delta: a **validated path that is no longer the designated-active one**
 * (i.e., a path the connection has finished with) no longer receives DCIDs. Every legitimate consumer
 * keeps its behaviour: the designated-active path stranded by a peer's `retire_prior_to` is still
 * re-linked/refilled, and not-yet-validated paths (a fresh server-side path created by an incoming
 * probe needs the refill to send PATH_RESPONSE at all) still refill. The `socket_designated_active`
 * accessor exists because `Path::active()` requires a linked DCID and so cannot answer "is this the
 * chosen path" at the one moment that question matters.
 *
 * Upstream-reportable like the TransportParams repr bug; carried here until then. **Idempotent per
 * edit and loud in both directions** (the [patchQuicheForCallerClock] discipline): each edit's marker
 * returns early, a moved anchor throws, and an upstream that has restructured these sites also throws —
 * a quiche bump surfaces as a build failure, never a silent no-op.
 */
fun patchQuicheRetireDcidNoRelink(sourceDir: File) {
    val libRs = sourceDir.resolve("quiche/src/lib.rs")
    val pathRs = sourceDir.resolve("quiche/src/path.rs")
    if (!libRs.exists() || !pathRs.exists()) return

    fun missingAnchor(what: String): Nothing =
        throw GradleException(
            "socket-retire-dcid-no-relink (DitchOoM/socket#395): $what was not found. A quiche bump moved or " +
                "reshaped it — possibly fixing the dead-path pinning this patch works around (retire_dcid " +
                "re-linking spares to non-active paths, and recv()'s indiscriminate DCID refill). If upstream " +
                "fixed it: DELETE this patch and its call site, and KEEP the multi-migration conformance test " +
                "(QuicActiveMigrationTestSuite.theConnectionCanKeepMigratingPastTheConnectionIdLimit), which is " +
                "the regression guard and outlives the patch. Otherwise re-fit the anchor and re-verify with " +
                "that test before shipping. See https://github.com/DitchOoM/socket/issues/395",
        )

    // ── Edit 1 (path.rs): expose the raw `active` designation. `Path::active()` requires a linked
    // DCID, so inside the DCID-refill loop (where the DCID is None by definition) it can never answer
    // "is this the connection's chosen path" — which is the exact question edit 3 must ask.
    var pathText = pathRs.readText()
    if (!pathText.contains("socket_designated_active")) {
        val anchor =
            """
            |    /// Returns whether the path is active.
            |    #[inline]
            |    pub fn active(&self) -> bool {
            |        self.active && self.working() && self.active_dcid_seq.is_some()
            """.trimMargin()
        if (!pathText.contains(anchor)) missingAnchor("Path::active() in quiche/src/path.rs")
        val replacement =
            """
            |    /// socket-retire-dcid-no-relink (DitchOoM/socket#395): the raw `active` designation,
            |    /// independent of whether a DCID is currently linked. `active()` conflates the two, and
            |    /// the DCID-refill loop in recv() needs "is this the connection's chosen path" at the
            |    /// one moment the chosen path can legitimately have no DCID (a peer-forced retirement
            |    /// just unlinked it).
            |    #[inline]
            |    pub fn socket_designated_active(&self) -> bool {
            |        self.active
            |    }
            |
            |    /// Returns whether the path is active.
            |    #[inline]
            |    pub fn active(&self) -> bool {
            |        self.active && self.working() && self.active_dcid_seq.is_some()
            """.trimMargin()
        pathRs.writeText(pathText.replaceFirst(anchor, replacement))
    }

    var libText = libRs.readText()

    // ── Edit 2 (lib.rs): stop `retire_dcid` from re-linking a spare DCID to a path that is no longer
    // active. quiche caps its path table at `max_concurrent_paths = active_conn_id_limit` (4 here), and
    // `make_room_for_new_path` can only evict a path that is not active AND has no DCID. `migrate()`
    // never clears the old path's DCID, and the one API that could — `retire_dcid`, which RFC 9000 §9.5
    // says a client SHOULD call for the CID used on the path it migrated away from — undoes itself:
    // whenever a spare DCID is available it re-links that spare to the retired path's pid, leaving the
    // path pinned forever. The re-link exists for the *active* path (retiring the CID in use must not
    // strand the connection); for any other path it only burns a spare and pins a dead slot.
    if (!libText.contains("socket-retire-dcid-no-relink: only the ACTIVE path")) {
        val anchor =
            """
            |        if let Some(pid) = self.ids.retire_dcid(dcid_seq)? {
            |            // The retired Destination CID was associated to a given path. Let's
            |            // find an available DCID to associate to that path.
            |            let path = self.paths.get_mut(pid)?;
            |            let dcid_seq = self.ids.lowest_available_dcid_seq();
            |
            |            if let Some(dcid_seq) = dcid_seq {
            |                self.ids.link_dcid_to_path_id(dcid_seq, pid)?;
            |            }
            |
            |            path.active_dcid_seq = dcid_seq;
            |        }
            """.trimMargin()
        if (!libText.contains(anchor)) missingAnchor("the relink block inside retire_dcid in quiche/src/lib.rs")
        val replacement =
            """
            |        if let Some(pid) = self.ids.retire_dcid(dcid_seq)? {
            |            let path = self.paths.get_mut(pid)?;
            |
            |            // socket-retire-dcid-no-relink: only the ACTIVE path needs a replacement DCID when
            |            // its CID is retired (stranding it would stall the connection). Re-linking a spare
            |            // to a non-active path pins it in the path table forever: make_room_for_new_path can
            |            // only evict a path whose active_dcid_seq is None, so after enough migrations
            |            // probe_path fails with Done. Clearing the seq instead is what makes the RFC 9000
            |            // §9.5 post-migration retirement actually release the old path's slot (#395).
            |            if path.socket_designated_active() {
            |                let dcid_seq = self.ids.lowest_available_dcid_seq();
            |
            |                if let Some(dcid_seq) = dcid_seq {
            |                    self.ids.link_dcid_to_path_id(dcid_seq, pid)?;
            |                }
            |
            |                path.active_dcid_seq = dcid_seq;
            |            } else {
            |                path.active_dcid_seq = None;
            |            }
            |        }
            """.trimMargin()
        libText = libText.replaceFirst(anchor, replacement)
    }

    // ── Edit 2b (path.rs): do not re-arm validation on a path that has no DCID to probe with.
    //
    // Edit 3 excludes an abandoned probe path from the refill by asking `probing_required()`, which is
    // `!received_challenges.is_empty() || validation_requested()`. That is only true of an abandoned
    // probe TEMPORARILY: `Path::on_loss_detection_timeout` drains the in-flight challenges on any loss
    // timer and, while `probing_lost < MAX_PROBING_TIMEOUTS` (3), calls `request_validation()` — which
    // sets the very flag edit 3 reads. quiche arms loss timers for EVERY path in the slab, including
    // one the driver has already torn down.
    //
    // So the two sides race, 75ms apart by construction: the driver abandons on its RFC 9000 §8.2.4
    // budget at 2997ms (3 x INITIAL_PTO), while quiche's second challenge-loss PTO lands at ~3072ms
    // (999ms base + the peer's max_ack_delay, doubling). Whichever wins decides whether the flag is
    // armed when the next datagram arrives. The ACK that would disarm it arrives at
    // 2997ms + RTT + peer ack delay — so on any path slower than ~75ms round trip, the PTO wins, the
    // flag is armed, and edit 3's exclusion evaporates.
    //
    // MEASURED (#459), spare DCIDs after each of four abandoned probes on a healthy path:
    //   RTT   0ms -> 7, 7, 7, 7      RTT  60ms -> 7, 7, 7, 7
    //   RTT  20ms -> 7, 7, 7, 7      RTT 120ms -> 6, 5, 4, 3   <-- one burned per probe, as if unpatched
    // i.e. edit 3 alone holds on loopback and in the simulator, and fails on exactly the real cellular
    // path #459 is about.
    //
    // The fix is structural rather than temporal: a path with no DCID linked cannot put a
    // PATH_CHALLENGE on the wire at all, so asking it to validate is meaningless whoever asks. The
    // state is deliberately left alone (still Validating, not Failed) — a path can legitimately be
    // DCID-less for a moment, and the NEW_CONNECTION_ID handler re-links one through its own path,
    // untouched by this.
    // Self-contained read/write: edit 1 above wrote path.rs directly and left `pathText` stale.
    var probeArmText = pathRs.readText()
    if (!probeArmText.contains("socket-retire-dcid-no-relink v2: cannot probe without a dcid")) {
        val anchor =
            """
            |            if self.probing_lost >= crate::MAX_PROBING_TIMEOUTS ||
            |                (is_server && self.max_send_bytes < crate::MIN_PROBING_SIZE)
            |            {
            |                self.on_failed_validation();
            |            } else {
            |                self.request_validation();
            |            }
            """.trimMargin()
        if (!probeArmText.contains(anchor)) {
            missingAnchor("the probe-loss validation re-arm in Path::on_loss_detection_timeout in quiche/src/path.rs")
        }
        val replacement =
            """
            |            if self.probing_lost >= crate::MAX_PROBING_TIMEOUTS ||
            |                (is_server && self.max_send_bytes < crate::MIN_PROBING_SIZE)
            |            {
            |                self.on_failed_validation();
            |            } else if self.active_dcid_seq.is_some() {
            |                // socket-retire-dcid-no-relink v2: cannot probe without a dcid
            |                // (DitchOoM/socket#459). Re-arming validation on a path whose DCID has been
            |                // retired cannot produce a PATH_CHALLENGE — there is no destination CID to
            |                // send it with — but it DOES set the flag recv()'s refill loop reads, which
            |                // relinks a fresh spare into a path the connection has abandoned and pins it
            |                // un-evictable forever. Leave the state as it is; a path may legitimately be
            |                // DCID-less for a moment.
            |                self.request_validation();
            |            }
            """.trimMargin()
        probeArmText = probeArmText.replaceFirst(anchor, replacement)
        pathRs.writeText(probeArmText)
    }

    // ── Edit 3 (lib.rs): scope recv()'s frame-processing-tail DCID refill. On every received packet it
    // re-links a spare DCID into ANY path whose active_dcid_seq is None, which resurrects the
    // migrated-from path the driver just retired per §9.5 (measured: `link_dcid seq=2 pid=0` on the
    // packet after RETIRE_CONNECTION_ID(0)) — pinning it and burning one spare CID per migration, so
    // edit 2 is a no-op without this one.
    //
    // The refill stays for every path that genuinely needs a DCID to put a probing packet on the wire:
    // the designated-active path (a peer-forced retirement can legitimately strand it) and any path
    // `probing_required()` is true for — `!received_challenges.is_empty() || validation_requested()`.
    // The first half is the case that must not break: a fresh server-side path created by an incoming
    // probe needs a DCID here to answer with PATH_RESPONSE. The second is a validation that still wants
    // to send a challenge, including a retransmit, since `request_validation()` re-arms the flag.
    //
    // This predicate used to be `!p.validated()`, which was too wide by exactly one class and cost a
    // spare CID per failed handoff, permanently, on a HEALTHY connection (#459). An ABANDONED client
    // probe sits in PathState::Validating — the driver gives up on its own RFC 9000 §8.2.4 timer while
    // quiche's path goes on waiting — so `!validated()` matched it, and the peer's replacement for the
    // id we had just retired was linked straight back into the dead path. `unused()` is
    // `!active() && active_dcid_seq.is_none()`, so that path was un-evictable again and holding a spare
    // for the rest of the connection. Measured before the fix: spares 7→6→5→4→3→2→1→0 across seven
    // abandoned probes, then NoSpareConnectionId forever, with every retirement acknowledged and
    // replaced by the peer. `probing_required()` excludes it because its challenge was already sent
    // (`on_challenge_sent` clears the flag) and it has no inbound challenge to answer.
    // ⚠️ MARKER MUST NOT BE A SUBSTRING OF ANY EARLIER VERSION'S REPLACEMENT TEXT. The first cut of
    // this edit was guarded on "socket-retire-dcid-no-relink: refill only", which its own replacement
    // text also contained — so on a warm build/quiche clone already patched by the previous version,
    // this edit was SKIPPED, cargo rebuilt the OLD predicate, and the resulting library was stamped
    // with the NEW quichePatchDigest: permanently wrong, self-certified fresh, and not recoverable by
    // `./gradlew clean` (the marker and the archive live under libs/, not build/). CI never saw it
    // because every run starts from a fresh workspace. Bump the version token whenever the predicate
    // changes (#392 is the general form of this hazard).
    if (!libText.contains("socket-retire-dcid-no-relink v2: refill only paths that can probe")) {
        val anchor =
            """
            |        let no_dcid = self
            |            .paths
            |            .iter_mut()
            |            .filter(|(_, p)| p.active_dcid_seq.is_none());
            """.trimMargin()
        if (!libText.contains(anchor)) missingAnchor("the no-DCID path refill loop in recv() in quiche/src/lib.rs")
        val replacement =
            """
            |        // socket-retire-dcid-no-relink v2: refill only paths that can probe — the
            |        // designated-active path (a peer-forced retirement
            |        // can legitimately strand it) and any path `probing_required()` holds for: one with
            |        // an inbound PATH_CHALLENGE to answer (a fresh server-side path created by an
            |        // incoming probe) or one that still wants to send a challenge of its own.
            |        //
            |        // A validated non-active path is one the connection migrated away from, and an
            |        // ABANDONED probe path is one it gave up on while quiche still has it in
            |        // PathState::Validating. Refilling either pins it in the path table — `unused()` is
            |        // `!active() && active_dcid_seq.is_none()` — and burns a spare CID that never comes
            |        // back (#395 for the first, #459 for the second).
            |        let no_dcid = self
            |            .paths
            |            .iter_mut()
            |            .filter(|(_, p)| {
            |                p.active_dcid_seq.is_none() &&
            |                    (p.socket_designated_active() || p.probing_required())
            |            });
            """.trimMargin()
        libText = libText.replaceFirst(anchor, replacement)
    }

    // ── Edit 4 (lib.rs): the server-side half of RFC 9000 §9.5. When the peer migrates,
    // `on_peer_migrated` switches the active path and keeps the old path's DCID linked forever — so the
    // CIDs the *client* issued (its SCIDs) stay pinned to dead server-side paths, the client's
    // `available_scids()` hits zero after activeConnectionIdLimit-1 migrations, and its next
    // `probe_path` fails with OutOfIdentifiers even though everything client-side was released.
    // Retiring the old path's DCID here sends RETIRE_CONNECTION_ID, which frees the peer's SCID (it
    // issues a replacement) and — with edits 2+3 — leaves the old server-side path evictable.
    // Skipped when the old DCID was just reused for the new path (the no-spare + dcid-reuse branch), and
    // when the new path is not validated yet: RFC 9000 §9.3.2/§9.3.3 fall back to the old path if that
    // validation fails, and quiche can only fall back to a path that still has a DCID. Retiring it there
    // leaves `find_candidate_path` nothing, and the server closes the connection — one packet from a
    // spoofed source address was enough (upstream's `resilience_against_migration_attack`).
    if (!libText.contains("socket-retire-dcid-no-relink: RFC 9000 Section 9.5 applies to both endpoints")) {
        val anchor =
            """
            |        let no_spare_dcid =
            |            self.paths.get_mut(new_pid)?.active_dcid_seq.is_none();
            |
            |        if no_spare_dcid && !disable_dcid_reuse {
            |            self.paths.get_mut(new_pid)?.active_dcid_seq =
            |                self.paths.get_mut(active_path_id)?.active_dcid_seq;
            |        }
            |
            |        Ok(())
            """.trimMargin()
        if (!libText.contains(anchor)) missingAnchor("the DCID handover block in on_peer_migrated in quiche/src/lib.rs")
        val replacement =
            """
            |        let no_spare_dcid =
            |            self.paths.get_mut(new_pid)?.active_dcid_seq.is_none();
            |
            |        if no_spare_dcid && !disable_dcid_reuse {
            |            self.paths.get_mut(new_pid)?.active_dcid_seq =
            |                self.paths.get_mut(active_path_id)?.active_dcid_seq;
            |        }
            |
            |        // socket-retire-dcid-no-relink: RFC 9000 Section 9.5 applies to both endpoints — retire the
            |        // CID used toward the peer's old address once the peer has moved, unless it was just
            |        // reused for the new path. This is what frees the peer's SCID (it issues a
            |        // replacement) and, with the retire/refill edits, lets the old path be evicted
            |        // instead of pinning the table. Best-effort: a refusal leaves one pinned slot, it
            |        // must not fail the migration that already happened. Only onto a VALIDATED path: an
            |        // unvalidated one may still fail validation, and the fallback (RFC 9000 Section 9.3.3)
            |        // needs the old path's DCID — without it the connection is closed.
            |        let old_seq = self.paths.get(active_path_id)?.active_dcid_seq;
            |        let new_path = self.paths.get(new_pid)?;
            |        let new_seq = new_path.active_dcid_seq;
            |        if let (Some(old_seq), true) = (old_seq, new_path.validated()) {
            |            if Some(old_seq) != new_seq {
            |                let _ = self.retire_dcid(old_seq);
            |            }
            |        }
            |
            |        Ok(())
            """.trimMargin()
        libText = libText.replaceFirst(anchor, replacement)
    }

    libRs.writeText(libText)
    logger.lifecycle(
        "Patched quiche source: retire_dcid no longer re-links a spare DCID to a non-active path, recv() " +
            "no longer refills DCIDs into validated non-active paths, and a server retires the DCID of the " +
            "path its peer migrated away from onto a validated path (#395)",
    )
}

/** A cargo build directory segment: `quiche-<major>.<minor>.<patch>`, and nothing else. */
val quicheBuildDirVersionRegex = Regex("""^\d+\.\d+\.\d+$""")

/**
 * The quiche version a prebuilt binary was **actually** compiled from, when it disagrees with [version];
 * `null` when it agrees or when the binary carries no recognisable build path.
 *
 * ## Why ask the binary instead of the marker beside it
 * Every cargo invocation in this file builds out of `build/quiche/quiche-<version>/`, and rustc bakes that
 * directory into the binary. So the artifact itself can be asked what it is, rather than trusting a
 * `.built-…` marker — which is only ever a *claim about* a file.
 *
 * ## The terminator is NOT always `/`
 * How that directory is spelled differs per host, and getting it wrong silently disables the whole check.
 * On Apple, rustc records ABSOLUTE `panic!` locations, so it appears as `quiche-<ver>/quiche/src/…` —
 * measured at 1304–2602 occurrences per archive, surviving `-C strip=symbols`. On **Linux** the same cargo
 * build records RELATIVE source paths (`quiche/src/ffi.rs`, 25 of them) and the absolute build directory
 * survives only 3 times, as a bare NUL-terminated directory with **no trailing slash**:
 *
 *     /…/quic-quiche/build/quiche/quiche-0.29.3<NUL>
 *
 * An earlier revision required `quiche-<ver>` to be followed by `/`. Run against a real linux `libquiche.a`
 * built from quiche 0.29.2 under a 0.29.3 project, that returned `null` — "no opinion" — i.e. it was
 * structurally blind on the one host where [createBuildQuicheSharedTask] is the sole archive producer.
 * So the version run is parsed on its own terms here and ANY byte may terminate it.
 *
 * That distinction was not academic. A working tree held **three quiche 0.28.0 Apple archives**
 * (`macos-x64`, `ios-arm64`, `ios-x64`) long after the project moved to 0.29.3, with no marker beside them
 * at all and — before the per-compilation `dependsOn` in `configureQuicheApple` — no task in any Apple
 * graph that could rebuild them. The cost of that is specifically **DitchOoM/socket#388**: a 0.28.0 archive
 * predates [patchQuicheTransportParamsRepr], so `TransportParams` keeps its `repr(Rust)` layout,
 * `peer_disable_active_migration` is read out of `active_conn_id_limit`, and active migration refuses
 * with no error anywhere. On `iosArm64` — a device lane nothing on a Mac can execute — that is invisible.
 *
 * ## Deliberately one-directional
 * Returns `null` for "no opinion" (binary absent, unreadable, or path-free), so the worst a future
 * `--remap-path-prefix` or a vendored prebuilt can do is make this check *silent*. It can never put a
 * build into a rebuild loop, which is why callers may use it as a plain `onlyIf` disjunct.
 */
fun quicheBinaryForeignVersion(
    binary: File,
    version: String,
): String? {
    if (!binary.isFile) return null
    val prefix = "quiche-"
    var foreign: String? = null
    runCatching {
        binary.inputStream().buffered().use { input ->
            val chunkSize = 1 shl 20
            // Longest thing we can straddle a chunk boundary: "quiche-" + a version + its terminator
            // (~20 bytes), so every occurrence is seen whole in at least one chunk.
            val overlap = 32
            val buf = ByteArray(chunkSize + overlap)
            var carry = 0
            while (true) {
                val read = input.read(buf, carry, chunkSize)
                if (read <= 0) break
                val len = carry + read
                // ISO_8859_1 is a byte->char identity map, so indexOf over this String is an exact byte
                // search for our pure-ASCII needles — no decoding surprises on binary input.
                val text = String(buf, 0, len, Charsets.ISO_8859_1)
                var idx = text.indexOf(prefix)
                while (idx >= 0) {
                    // Consume the version run itself and let ANY byte end it — on Linux that byte is the
                    // string's NUL, not '/'. See the KDoc: requiring '/' made this blind to every linux .a.
                    val start = idx + prefix.length
                    var end = start
                    while (end < len && (text[end].isDigit() || text[end] == '.')) end++
                    // end == len means the run may continue into the next chunk; the overlap re-scans it.
                    if (end < len) {
                        val segment = text.substring(start, end)
                        if (quicheBuildDirVersionRegex.matches(segment)) {
                            if (segment == version) return null // agrees with [version]
                            if (foreign == null) foreign = segment
                        }
                    }
                    idx = text.indexOf(prefix, idx + prefix.length)
                }
                carry = minOf(overlap, len)
                System.arraycopy(buf, len - carry, buf, 0, carry)
            }
        }
    }
    return foreign
}

/**
 * Fails when a thin 64-bit Mach-O image's symbol string pool (LC_SYMTAB `stroff`) is not 8-byte aligned.
 * Xcode 27's ld rejects such a dylib as a link input ("mis-aligned LINKEDIT string pool"); older linkers
 * accept it, so without this check the dylib builds green and breaks only a later link against it.
 */
fun requireAlignedMachOStringPool(image: File) {
    val header = ByteBuffer.wrap(image.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    val mhMagic64 = 0xFEEDFACF.toInt()
    val lcSymtab = 0x2
    if (header.getInt(0) != mhMagic64) throw GradleException("${image.absolutePath} is not a thin 64-bit Mach-O image")
    var command = 32
    repeat(header.getInt(16)) {
        if (header.getInt(command) == lcSymtab) {
            val stroff = header.getInt(command + 16).toUInt().toLong()
            if (stroff % 8 != 0L) {
                throw GradleException(
                    "${image.absolutePath}: LC_SYMTAB string pool at file offset 0x${stroff.toString(16)} is not " +
                        "8-byte aligned, so Xcode 27+ ld refuses to link against it. A non-Apple tool rewrote its " +
                        "LINKEDIT (rust-objcopy / llvm-strip); strip macOS dylibs with Apple's `strip`.",
                )
            }
            return
        }
        command += header.getInt(command + 4)
    }
}

/**
 * Build quiche as a shared library for JVM/Android (loaded via JNI or FFM).
 */
fun createBuildQuicheSharedTask(
    os: String,
    arch: String,
    flavour: QuicheFlavour = QuicheFlavour.Production,
): TaskProvider<Task> {
    val taskName =
        "buildQuiche${flavour.label()}Shared${os.replaceFirstChar { it.uppercase() }}${arch.replaceFirstChar { it.uppercase() }}"
    val outputDir = flavour.libsDir("$os-$arch")
    val libName = "lib${flavour.stem}"
    // Full cargo output is persisted here so a CI failure is diagnosable from an uploaded artifact
    // (`quiche-build-logs/`) instead of hunting through interleaved job logs. See the failure handler below.
    val buildLogFile = projectDir.resolve("build/quiche-build-logs/${flavour.stem}-$os-$arch.log")
    // `-qlog-jvm` marker suffix: the qlog feature was added to the cargo build, so a lib built before it
    // (a stale `.built-<ver>` marker with no suffix) must NOT satisfy this — bumping the marker forces a
    // rebuild with qlog on every host/CI runner that cached the old output. (The `-jvm` suffix is a
    // historical leftover from when a separate Linux static task shared this dir with its own marker;
    // that task is gone — this one cargo build now emits both the JVM .so and the K/Native .a.)
    val markerFile = outputDir.resolve("lib/.built-$quicheVersion-qlog-jvm-$quichePatchDigest${flavour.markerTag()}")

    val cargoTarget =
        when ("$os-$arch") {
            "linux-x64" -> "x86_64-unknown-linux-gnu"
            "linux-arm64" -> "aarch64-unknown-linux-gnu"
            "macos-x64" -> "x86_64-apple-darwin"
            "macos-arm64" -> "aarch64-apple-darwin"
            else -> throw GradleException("Unsupported target: $os-$arch")
        }

    val libExt = if (os == "macos") "dylib" else "so"

    return tasks.register(taskName) {
        group = "build"
        description = "Build the ${flavour.stem} shared library for $os-$arch"
        // Declare the real binaries (not just the marker) so Gradle's up-to-date check is coherent and a
        // partial cache restore (marker present, .so absent/truncated) still forces a rebuild.
        val destLib = outputDir.resolve("lib/$libName.$libExt")
        val destStatic = outputDir.resolve("lib/$libName.a")
        // Only the production archive has a consumer (the Kotlin/Native cinterop).
        val keepsStatic =
            when (flavour) {
                QuicheFlavour.Production -> true
                is QuicheFlavour.Sim -> false
                is QuicheFlavour.Diag -> false
            }
        inputs.property("quicheVersion", quicheVersion)
        outputs.files(listOf(markerFile, destLib) + listOf(destStatic).filter { keepsStatic })
        onlyIf {
            when {
                !markerFile.exists() -> true
                !destLib.exists() -> true
                // macOS: this .a is what the Apple K/Native cinterop embeds into its klib, and a Darwin
                // cdylib build always emits the staticlib crate-type alongside it — so its absence here is
                // a broken/partial output, not a legitimate state. Left out on Linux, where the copy above
                // is conditional and a missing .a must not spin the task forever.
                os == "macos" && keepsStatic && !destStatic.exists() -> true
                else -> {
                    // Last resort: the marker claims this is $quicheVersion — ask the binaries. See
                    // quicheBinaryForeignVersion; `null` means "no opinion", never a rebuild loop.
                    val foreign =
                        listOf(destStatic).filter { keepsStatic }.firstNotNullOfOrNull { quicheBinaryForeignVersion(it, quicheVersion) }
                            ?: quicheBinaryForeignVersion(destLib, quicheVersion)
                    if (foreign != null) {
                        logger.lifecycle(
                            "quiche $os-$arch: on-disk library was built from quiche $foreign, not $quicheVersion " +
                                "(marker ${markerFile.name} disagrees with the binary) — rebuilding.",
                        )
                    }
                    foreign != null
                }
            }
        }

        doLast {
            if (os == "macos") warnIfXcodeDiffers
            val sourceDir = downloadQuicheSource(flavour.cloneParent(), quicheVersion, quicheSha256, flavour)

            logger.lifecycle("Building ${flavour.stem} $quicheVersion (shared, $os-$arch)...")

            // Use pre-built BoringSSL if available. When present, quiche builds against external
            // BoringSSL (`ffi,qlog`) and we whole-archive those archives into the cdylib below; when
            // absent, quiche vendors its own via boring-crate (already self-contained).
            // The external-BoringSSL (canonical owner klib) path is LINUX-ONLY — the canonical klib is
            // linux-only (RFC D2), and on macOS/Apple quiche MUST stay self-contained via boring-crate.
            // Gate on os == "linux": otherwise boringssl.boringsslDir(...) provisions the LINUX bundle even
            // during an Apple build, usesExternalBssl flips true, the boringssl-boring-crate feature is
            // dropped (line below), and — the whole-archive bundling being linux-only — macOS libquiche.a
            // ends up with NO BoringSSL (undefined _SSL_/_EVP_/_CRYPTO_ at the Apple K/N link).
            val boringsslDir = if (os == "linux") boringssl.boringsslDir(if (arch == "x64") "linuxX64" else "linuxArm64") else null
            val usesExternalBssl = boringsslDir?.resolve("lib/libssl.a")?.exists() == true
            val env = mutableMapOf<String, String>()
            env.putAll(quicheCargoProfile)
            // Note: avoid -C lto=thin / -C embed-bitcode=yes — they conflict with
            // pre-built BoringSSL objects that lack LTO bitcode.
            // macOS takes no `-C strip`: on Apple targets rustc strips by rewriting the linked dylib with
            // rust-objcopy, which can leave the LINKEDIT string pool only 4-byte aligned, and Xcode 27's ld
            // refuses to link against such a dylib. The Apple `strip -x` below strips it instead.
            val baseRustflags =
                if (os == "macos") {
                    quicheRustcOpt
                } else {
                    "$quicheRustcOpt -C strip=symbols"
                } + flavour.rustCfg()
            if (os == "linux" && usesExternalBssl) {
                // External-BoringSSL path: whole-archive libssl.a + libcrypto.a INTO the cdylib so
                // libquiche.so is SELF-CONTAINED. quiche 0.29 removed the QUICHE_BSSL_PATH mechanism;
                // with `--features ffi,qlog` (no boringssl-boring-crate) quiche emits NO BoringSSL link
                // directives, and rustc does not pass --no-undefined for a cdylib — so without this the
                // .so links "successfully" with ~70 unresolved SSL_/EVP_/CRYPTO_ symbols and only dlopens
                // where a compatible BoringSSL is already globally loaded (broken on a clean box; verify
                // with `ldd -r libquiche.so` in a bare container). Passed as TARGET-specific rustflags —
                // NOT generic RUSTFLAGS, which would also hit host build-scripts/proc-macros and, in the
                // arm64 cross-build, feed an aarch64 archive to the x64 host linker. rustc's own
                // --exclude-libs,ALL keeps the BoringSSL symbols non-exported (no pollution); quiche_*
                // stay exported (crate objects, not a linked lib). The unversioned soname the shim
                // DT_NEEDEDs is set at the source via patchQuicheBuildRsForUnversionedSoname.
                val targetRustflagsVar = "CARGO_TARGET_${cargoTarget.uppercase().replace('-', '_')}_RUSTFLAGS"
                env[targetRustflagsVar] =
                    baseRustflags +
                    " -C link-arg=-Wl,--whole-archive" +
                    " -C link-arg=${boringsslDir!!.resolve("lib/libssl.a").absolutePath}" +
                    " -C link-arg=${boringsslDir.resolve("lib/libcrypto.a").absolutePath}" +
                    " -C link-arg=-Wl,--no-whole-archive"
                logger.lifecycle("Bundling pre-built BoringSSL into $libName.$libExt from ${boringsslDir.absolutePath}")
            } else {
                // Self-contained without injection: macOS and the linux boring-crate fallback both link
                // BoringSSL statically via boring-crate. No whole-archive needed; the linux soname is set
                // by the build.rs patch, and the macOS @rpath install_name via install_name_tool below.
                env["RUSTFLAGS"] = baseRustflags
            }
            if (os == "linux" && arch == "arm64" && System.getProperty("os.arch") != "aarch64") {
                env["CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER"] = "aarch64-linux-gnu-gcc"
            }

            // qlog: see the static-lib task — required for the QUIC_QLOG_DIR diagnostics binding.
            // See the static-lib task: quiche 0.29 dropped `boringssl-vendored`; the self-contained
            // fallback is now `boringssl-boring-crate` (needs libclang for boring-sys' bindgen).
            val quicheFeatures = quicheFeatureList(if (usesExternalBssl) "ffi" else "ffi,boringssl-boring-crate", flavour.qlog)

            rustToolchain.requireTarget(cargoTarget)
            env["PATH"] = rustToolchain.childPath()
            val process =
                ProcessBuilder(
                    rustToolchain.cargo,
                    "build",
                    "--locked",
                    "--release",
                    "--package",
                    "quiche",
                    "--target",
                    cargoTarget,
                    "--no-default-features",
                    "--features",
                    quicheFeatures,
                ).directory(sourceDir)
                    .also { pb -> pb.environment().putAll(env) }
                    .redirectErrorStream(true)
                    .start()
            // Stream cargo output through the Gradle logger (so it appears in CI logs) AND tee it to a
            // persistent log file, while keeping the last lines for an inline failure message. This makes a
            // quiche build failure self-diagnosing: the actual rustc error shows up right at the Gradle
            // failure point, and the full transcript is an uploadable artifact — no more hunting for the
            // real error buried in interleaved BoringSSL/cargo output.
            buildLogFile.parentFile.mkdirs()
            val tail = ArrayDeque<String>()
            buildLogFile.bufferedWriter().use { writer ->
                process.inputStream.bufferedReader().forEachLine { line ->
                    logger.lifecycle(line)
                    writer.write(line)
                    writer.newLine()
                    tail.addLast(line)
                    if (tail.size > 40) tail.removeFirst()
                }
            }
            val result = process.waitFor()

            if (result != 0) {
                throw GradleException(
                    buildString {
                        appendLine("quiche cargo build failed for $os-$arch (exit $result).")
                        appendLine("── last ${tail.size} lines of cargo output ──")
                        tail.forEach { appendLine(it) }
                        appendLine("── full transcript: ${buildLogFile.absolutePath} ──")
                    },
                )
            }

            outputDir.resolve("lib").mkdirs()
            val builtLib = sourceDir.resolve("target/$cargoTarget/release/libquiche.$libExt")
            builtLib.copyTo(destLib, overwrite = true)

            // Also copy libquiche.a alongside the shared lib. The JNI shim no longer links it (it now
            // dynamically links libquiche.$libExt), but the static archive is kept for other consumers
            // that need it (Linux K/Native cinterop / any static-linking downstream).
            val builtStatic = sourceDir.resolve("target/$cargoTarget/release/libquiche.a")
            if (keepsStatic && builtStatic.exists()) {
                builtStatic.copyTo(destStatic, overwrite = true)
            }
            // Copy quiche.h for the JNI shim compile (Android task reads from libs/quiche/include).
            val headerSrc = sourceDir.resolve("quiche/include/quiche.h")
            val headerDest = projectDir.resolve("libs/quiche/include/quiche.h")
            if (keepsStatic && headerSrc.exists() && !headerDest.exists()) {
                headerDest.parentFile.mkdirs()
                headerSrc.copyTo(headerDest, overwrite = true)
            }

            // macOS dylibs get cargo's default install_name (/usr/local/lib/...), which
            // breaks dyld once we extract from a JAR at runtime. Retarget to @rpath so
            // dependents resolve via the loader path.
            if (os == "macos") {
                ProcessBuilder(
                    "install_name_tool",
                    "-id",
                    "@rpath/$libName.$libExt",
                    destLib.absolutePath,
                ).inheritIO().start().waitFor()
            }

            // Strip the shared library
            val stripCmd =
                if (os == "macos") {
                    listOf("strip", "-x", destLib.absolutePath)
                } else if (arch == "arm64" && System.getProperty("os.arch") != "aarch64") {
                    listOf("aarch64-linux-gnu-strip", "--strip-all", destLib.absolutePath)
                } else {
                    listOf("strip", "--strip-all", destLib.absolutePath)
                }
            val stripExit = ProcessBuilder(stripCmd).inheritIO().start().waitFor()
            if (os == "macos") {
                // The only symbol strip a macOS dylib gets (see baseRustflags).
                if (stripExit != 0) throw GradleException("`${stripCmd.joinToString(" ")}` exited $stripExit")
                requireAlignedMachOStringPool(destLib)
            }
            requireFlavour(destLib, flavour)

            writeSoleBuildMarker(markerFile, "quiche $quicheVersion built on ${System.currentTimeMillis()}")

            val sizeKb = destLib.length() / 1024
            logger.lifecycle("${flavour.stem} $quicheVersion built successfully (shared, $os-$arch, ${sizeKb}KB)")
        }
    }
}

/**
 * Patch quiche's vendored-BoringSSL build.rs to handle the **arm64 iOS simulator** — ONLY relevant
 * to quiche ≤ 0.28, which built BoringSSL itself from a bundled cmake config.
 *
 * On ≤0.28 upstream `CMAKE_PARAMS_IOS` maps every `aarch64` iOS target to the `iphoneos` (device) SDK
 * and only sets a `-target …-simulator` ASM cflag for `x86_64`. So an `aarch64-apple-ios-sim` build
 * compiled BoringSSL's `.S` assembly with the DEVICE platform tag (`platform IOS`), and ld64 then
 * rejected the archive into an `iOS-simulator` test binary: "building for 'iOS-simulator', but linking
 * in object file built for 'iOS'". (Only the hand-written asm is mis-tagged; the `.cc` TUs are fine.)
 * The patch keyed off `CARGO_CFG_TARGET_ABI == "sim"` to give arm64-sim the `iphonesimulator` sysroot.
 *
 * quiche 0.29 REMOVED the `boringssl-vendored` feature and its whole cmake/`CMAKE_PARAMS_IOS` build.rs
 * machinery — BoringSSL is now built by the `boring-sys` crate (`boringssl-boring-crate`). The block
 * this function patched no longer exists, so on 0.29+ this is an intentional no-op: boring-sys owns
 * the simulator asm target-tagging. If the build-apple iosSimulatorArm64 lane regresses with the same
 * "built for 'iOS'" ld64 error, the fix belongs in boring-sys' cmake args, not here. Idempotent; inert
 * for macOS/Linux/Android.
 */
fun patchQuicheBuildRsForIosSim(sourceDir: File) {
    val buildRs = sourceDir.resolve("quiche/src/build.rs")
    if (!buildRs.exists()) return
    val text = buildRs.readText()
    if (text.contains("arm64-apple-ios-simulator")) return // already patched

    val original =
        """
        |            // Hack for Xcode 10.1.
        |            let target_cflag = if arch == "x86_64" {
        |                "-target x86_64-apple-ios-simulator"
        |            } else {
        |                ""
        |            };
        """.trimMargin()
    val replacement =
        """
        |            // Hack for Xcode 10.1 + arm64 iOS simulator (patched by socket build.gradle.kts —
        |            // see patchQuicheBuildRsForIosSim). Upstream only handles the x86_64 simulator.
        |            let is_ios_sim = std::env::var("CARGO_CFG_TARGET_ABI").map(|a| a == "sim").unwrap_or(false);
        |            if is_ios_sim && arch == "aarch64" {
        |                boringssl_cmake.define("CMAKE_OSX_SYSROOT", "iphonesimulator");
        |            }
        |            let target_cflag = if arch == "x86_64" {
        |                "-target x86_64-apple-ios-simulator"
        |            } else if is_ios_sim && arch == "aarch64" {
        |                "-target arm64-apple-ios-simulator"
        |            } else {
        |                ""
        |            };
        """.trimMargin()

    if (!text.contains(original)) {
        // quiche 0.29+ ships no vendored-BoringSSL build.rs block to patch (boring-sys builds it now).
        // Skip rather than fail the Apple build; see the KDoc for where the fix lives if sim asm regresses.
        logger.lifecycle(
            "quiche build.rs has no vendored-BoringSSL iOS block (0.29+ boring-sys path) — " +
                "skipping arm64 iOS-simulator patch.",
        )
        return
    }
    buildRs.writeText(text.replace(original, replacement))
    logger.lifecycle("Patched quiche build.rs for arm64 iOS-simulator BoringSSL asm")
}

/**
 * Write [marker] as the only `.built-…` marker beside the library it vouches for. The marker names the
 * [quichePatchDigest] the library was built from, and the build task is skipped when its marker exists —
 * so a marker from an earlier digest, left beside a library since rebuilt from another, vouches for a
 * binary it does not describe. Any patch edit that is later undone (a mutation check, a reverted
 * experiment) reaches that: the digest returns to one whose marker never left, the task is skipped, and
 * the tests run against the other build's library — a false green or a false red.
 */
fun writeSoleBuildMarker(
    marker: File,
    text: String,
) {
    marker.parentFile.listFiles { f -> f.name.startsWith(".built-") && f != marker }?.forEach { it.delete() }
    marker.writeText(text)
}

/**
 * Build quiche as a STATIC library (libquiche.a only) for a K/Native Apple target — the iOS QUIC
 * engine. macOS reuses [createBuildQuicheSharedTask] (it also copies the
 * .a alongside the dylib); iOS has no dylib step because the `cdylib`/dylib *link* fails on iOS while
 * K/N only needs the archive, so we use `cargo rustc --crate-type staticlib` (no dylib link attempted).
 */
fun createBuildQuicheAppleStaticTask(
    libSubdir: String,
    rustTarget: String,
): TaskProvider<Task> {
    val taskName = "buildQuicheStatic${libSubdir.split('-').joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }}"
    val outputDir = projectDir.resolve("libs/quiche/$libSubdir")
    val markerFile = outputDir.resolve("lib/.built-$quicheVersion-qlog-$quichePatchDigest${QuicheFlavour.Production.markerTag()}")

    return tasks.register(taskName) {
        group = "build"
        description = "Build quiche static library (libquiche.a) for Apple $libSubdir ($rustTarget)"
        // Declare the real archive (not just the marker) so a partial cache restore still forces a rebuild.
        val destStatic = outputDir.resolve("lib/libquiche.a")
        inputs.property("quicheVersion", quicheVersion)
        outputs.files(markerFile, destStatic)
        onlyIf {
            when {
                !markerFile.exists() -> true
                !destStatic.exists() -> true
                else -> {
                    // The marker claims this is $quicheVersion — ask the archive itself. This is the check
                    // that catches a 0.28.0 libquiche.a sitting under a 0.29.3 build: it predates
                    // patchQuicheTransportParamsRepr and silently reinstates DitchOoM/socket#388.
                    val foreign = quicheBinaryForeignVersion(destStatic, quicheVersion)
                    if (foreign != null) {
                        logger.lifecycle(
                            "quiche $libSubdir: libquiche.a was built from quiche $foreign, not $quicheVersion " +
                                "(marker ${markerFile.name} disagrees with the binary) — rebuilding.",
                        )
                    }
                    foreign != null
                }
            }
        }

        doLast {
            warnIfXcodeDiffers
            val buildDir = quicheBuildDir.get().asFile
            val sourceDir = downloadQuicheSource(buildDir, quicheVersion, quicheSha256)
            patchQuicheBuildRsForIosSim(sourceDir)

            logger.lifecycle("Building quiche $quicheVersion (static, $libSubdir / $rustTarget)...")

            val env = mutableMapOf<String, String>()
            env.putAll(quicheCargoProfile)
            env["RUSTFLAGS"] = "$quicheRustcOpt -C strip=symbols"
            rustToolchain.requireTarget(rustTarget)
            env["PATH"] = rustToolchain.childPath()

            // `cargo rustc --crate-type staticlib`: build ONLY the .a. A plain `cargo build` would also
            // try to link the dylib, which fails for iOS targets — and K/N never needs it.
            val process =
                ProcessBuilder(
                    rustToolchain.cargo,
                    "rustc",
                    "--locked",
                    "--release",
                    "--package",
                    "quiche",
                    "--target",
                    rustTarget,
                    "--crate-type",
                    "staticlib",
                    "--no-default-features",
                    "--features",
                    // Apple has no external prebuilt BoringSSL, so it needs a self-contained libquiche.
                    // quiche 0.29 removed `boringssl-vendored`; boring-sys (via boringssl-boring-crate)
                    // now builds BoringSSL and runs bindgen (macOS Xcode toolchain supplies libclang).
                    quicheFeatureList("ffi,boringssl-boring-crate", quicheQlogOptIn),
                ).directory(sourceDir)
                    .also { pb -> pb.environment().putAll(env) }
                    .redirectErrorStream(true)
                    .start()
            process.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
            val result = process.waitFor()
            if (result != 0) throw GradleException("quiche cargo build failed for $libSubdir (exit $result)")

            outputDir.resolve("lib").mkdirs()
            outputDir.resolve("include").mkdirs()
            sourceDir.resolve("target/$rustTarget/release/libquiche.a").copyTo(
                outputDir.resolve("lib/libquiche.a"),
                overwrite = true,
            )
            sourceDir.resolve("quiche/include/quiche.h").copyTo(
                outputDir.resolve("include/quiche.h"),
                overwrite = true,
            )
            // Keep the shared module-level header in sync for the cinterop includeDirs.
            val headerDest = projectDir.resolve("libs/quiche/include/quiche.h")
            if (!headerDest.exists()) {
                headerDest.parentFile.mkdirs()
                sourceDir.resolve("quiche/include/quiche.h").copyTo(headerDest, overwrite = true)
            }

            writeSoleBuildMarker(markerFile, "quiche $quicheVersion built on ${System.currentTimeMillis()}")
            logger.lifecycle("quiche $quicheVersion built successfully (static, $libSubdir)")
        }
    }
}

// Register build tasks for the current host
// Linux K/Native cinterop consumes libquiche.a from the SAME shared-task output below — a cdylib cargo
// build already emits the staticlib crate-type, and the shared task copies it (the .so's whole-archive
// link-arg doesn't touch the .a). So there is no separate static task: one cargo build per Linux triple
// produces both the K/Native .a and the JVM .so.
val buildQuicheSharedLinuxX64 = if (isLinux) createBuildQuicheSharedTask("linux", "x64") else null
val buildQuicheSharedLinuxArm64 = if (isLinux) createBuildQuicheSharedTask("linux", "arm64") else null
val buildQuicheSharedMacosX64 = if (isMacOS) createBuildQuicheSharedTask("macos", "x64") else null
val buildQuicheSharedMacosArm64 = if (isMacOS) createBuildQuicheSharedTask("macos", "arm64") else null

// iOS static libs for the Apple quiche engine (macOS .a comes from the shared tasks above). Device
// (aarch64-apple-ios) and simulator-arm64 (…-ios-sim).
val buildQuicheStaticIosArm64 = if (isMacOS) createBuildQuicheAppleStaticTask("ios-arm64", "aarch64-apple-ios") else null
val buildQuicheStaticIosSimulatorArm64 =
    if (isMacOS) createBuildQuicheAppleStaticTask("ios-simulator-arm64", "aarch64-apple-ios-sim") else null

// Convenience task: build all quiche libraries for the current host
tasks.register("buildQuicheAll") {
    group = "build"
    description = "Build all quiche libraries for the current host OS"
    if (isLinux) {
        // Each shared task emits both the JVM .so and the K/Native .a for its triple.
        dependsOn(buildQuicheSharedLinuxX64!!, buildQuicheSharedLinuxArm64!!)
    }
    if (isMacOS) {
        dependsOn(buildQuicheSharedMacosX64!!, buildQuicheSharedMacosArm64!!)
        dependsOn(buildQuicheStaticIosArm64!!, buildQuicheStaticIosSimulatorArm64!!)
    }
}

// Convenience task: build every Apple K/Native static lib (macOS .a from the shared tasks + the two
// iOS static libs). Referenced by build-apple.yaml so a CI runner prepares all three before the K/N
// link/test tasks (which gate their -force_load on the .a existing at configuration time).
if (isMacOS) {
    tasks.register("buildQuicheAppleStaticLibs") {
        group = "build"
        description = "Build all Apple K/Native quiche static libs (macOS + iOS)"
        dependsOn(buildQuicheSharedMacosArm64!!)
        dependsOn(buildQuicheStaticIosArm64!!, buildQuicheStaticIosSimulatorArm64!!)
    }
}

// --- JVM JNI shim build (desktop macOS / Linux) ---
// Compiles src/jni/quiche_jni.c into a THIN libquiche_jni.{dylib,so} that dynamically links the
// sibling self-contained libquiche.{dylib,so} (via -lquiche) rather than re-bundling quiche +
// BoringSSL a second time — so those ship exactly once. NativeLibLoader extracts libquiche.* next to
// the shim so its DT_NEEDED / @rpath resolves via $ORIGIN / @loader_path. FFM on JDK 21+ loads
// libquiche.{dylib,so} directly; this shim is only the JDK 17–20 JNI fallback path.

fun createBuildJvmJniShimTask(
    os: String,
    arch: String,
    buildShared: TaskProvider<Task>,
    flavour: QuicheFlavour = QuicheFlavour.Production,
): TaskProvider<Task> {
    val taskName =
        "buildJvm${flavour.label()}JniShim${os.replaceFirstChar { it.uppercase() }}${arch.replaceFirstChar { it.uppercase() }}"
    val outputDir = flavour.libsDir("$os-$arch").resolve("lib")
    val libExt = if (os == "macos") "dylib" else "so"
    val stem = flavour.stem
    val outputLib = outputDir.resolve("lib${stem}_jni.$libExt")
    // The simulation's entropy pin is a library of its own beside the shim, from its owner's C source.
    val pinLibs =
        when (flavour) {
            QuicheFlavour.Production -> emptyMap()
            is QuicheFlavour.Sim ->
                mapOf(outputDir.resolve("lib${stem}_pin.$libExt") to flavour.owner.projectDir.resolve("src/jni/quiche_sim_pin.c"))
            is QuicheFlavour.Diag -> emptyMap()
        }
    val markerFile = outputDir.resolve(".jni-built-$quicheVersion")

    return tasks.register(taskName) {
        group = "build"
        description = "Build the $stem JNI shim for $os-$arch (JDK 17–20 fallback path)"
        dependsOn(buildShared)
        inputs.property("quicheVersion", quicheVersion)
        // quiche_jni.c includes qj_win_rwlock.c from the same directory; qnet is a library of its own (:udp-natives).
        val jniSources = fileTree(projectDir.resolve("src/jni")) { exclude("test/**") }
        inputs.files(jniSources)
        inputs.files(pinLibs.values)
        outputs.files(listOf(outputLib, markerFile) + pinLibs.keys)
        // The shim dynamically links the sibling self-contained libquiche.$libExt (built by the
        // shared task we dependsOn) rather than static-bundling libquiche.a — so quiche + BoringSSL
        // ship exactly once, in libquiche.$libExt, and the shim is a thin JNI forwarder.
        val quicheShared = outputDir.resolve("lib$stem.$libExt")
        inputs.files(quicheShared)
        // The marker is keyed only on quiche's version, so relink when either link input — quiche_jni.c
        // or the libquiche it links against — is newer than the marker. CI's native cache is keyed on
        // hashFiles(quiche_jni.c) as well.
        onlyIf {
            !markerFile.exists() ||
                !outputLib.exists() ||
                pinLibs.any { (lib, source) -> !lib.exists() || source.lastModified() > markerFile.lastModified() } ||
                jniSources.files.any { it.lastModified() > markerFile.lastModified() } ||
                quicheShared.lastModified() > markerFile.lastModified()
        }

        doLast {
            if (!quicheShared.exists()) {
                throw GradleException(
                    "lib$stem.$libExt missing at ${quicheShared.absolutePath} — " +
                        "the shared build should have produced it before the JNI shim links against it",
                )
            }
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath
            val jdkIncludeOs = if (os == "macos") "darwin" else "linux"
            val quicheInclude = projectDir.resolve("libs/quiche/include")
            val jniSource = projectDir.resolve("src/jni/quiche_jni.c")

            fun linkCommand(
                output: File,
                source: File,
            ): List<String> =
                if (os == "macos") {
                    listOf(
                        "clang",
                        "-dynamiclib",
                        // Explicit, so the shim for either arch builds on either host: the release's
                        // macOS natives come from one arm64 runner, and without -arch an "x64" shim
                        // there is an arm64 binary that cannot link the x86_64 libquiche.dylib.
                        "-arch",
                        if (arch == "x64") "x86_64" else "arm64",
                        "-O2",
                        // Keep the frame pointer so a JVM hs_err / core backtrace can unwind through
                        // the JNI shim reliably (the JVM's native stack walker doesn't use DWARF CFI).
                        // No codegen-meaningful effect on these tiny forwarders; buys traceable crashes.
                        "-fno-omit-frame-pointer",
                        "-Wall",
                        "-o",
                        output.absolutePath,
                        source.absolutePath,
                        "-I$javaHome/include",
                        "-I$javaHome/include/$jdkIncludeOs",
                        "-I${quicheInclude.absolutePath}",
                        // Dynamically link the sibling libquiche.dylib (self-contained: boring-crate
                        // statically links BoringSSL into it) instead of force_load'ing a second copy.
                        // quiche_jni.c calls only quiche_* (never BoringSSL), so -lquiche resolves every
                        // reference. The dylib's install_name is @rpath/libquiche.dylib, so give the shim
                        // an @loader_path rpath to find it beside itself (NativeLibLoader extracts both
                        // into one temp dir). ld fails the link on an unresolved symbol by default, so a gap
                        // surfaces here rather than at a runtime dlopen.
                        "-L${outputDir.absolutePath}",
                        "-l$stem",
                        "-Wl,-rpath,@loader_path",
                        "-Wl,-install_name,@rpath/${output.name}",
                    )
                } else {
                    // Pick the host or cross compiler based on the target arch.
                    // Cross-build is needed when `-PquicEchoAllArches=true` is
                    // set and the requested arch differs from the host — e.g.
                    // building linux-arm64 on a linux-x64 CI runner. The
                    // multi-arch quic-echo Docker image consumes the resulting
                    // jar with both arches' natives inside.
                    val hostArch =
                        if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
                    val cc =
                        if (arch == hostArch) {
                            "cc"
                        } else if (arch == "arm64") {
                            "aarch64-linux-gnu-gcc"
                        } else {
                            "x86_64-linux-gnu-gcc"
                        }
                    listOf(
                        cc,
                        "-shared",
                        "-fPIC",
                        "-O2",
                        // See the macOS branch: keep frame pointers so a native crash (the intermittent
                        // JNI SIGABRT) unwinds cleanly through the shim in hs_err / a core dump.
                        "-fno-omit-frame-pointer",
                        "-Wall",
                        "-o",
                        output.absolutePath,
                        source.absolutePath,
                        "-I$javaHome/include",
                        "-I$javaHome/include/$jdkIncludeOs",
                        "-I${quicheInclude.absolutePath}",
                        // Dynamically link the sibling self-contained libquiche.so (which bundles quiche +
                        // BoringSSL) via -lquiche instead of static-bundling a second copy. The shared
                        // build gives libquiche.so soname=libquiche.so, so this records DT_NEEDED=libquiche.so,
                        // resolved at load through RUNPATH $ORIGIN (NativeLibLoader extracts both into one
                        // temp dir). quiche_jni.c calls only quiche_*, never BoringSSL directly, so -lquiche
                        // satisfies every reference; --no-undefined turns any gap into a link error here
                        // rather than a runtime dlopen failure.
                        "-L${outputDir.absolutePath}",
                        "-l$stem",
                        "-lm",
                        "-ldl",
                        "-lpthread",
                        "-Wl,-rpath,\$ORIGIN",
                        "-Wl,--no-undefined",
                    )
                }

            for ((output, source) in mapOf(outputLib to jniSource) + pinLibs) {
                logger.lifecycle("Compiling ${output.name} for $os-$arch...")
                val process =
                    ProcessBuilder(linkCommand(output, source))
                        .redirectErrorStream(true)
                        .start()
                process.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
                val result = process.waitFor()
                if (result != 0) throw GradleException("${output.name} compilation failed for $os-$arch (exit $result)")
            }

            // `--strip-debug` (NOT `--strip-all`): drop DWARF debug sections to keep the shipped lib
            // small, but RETAIN the `.symtab` function-name symbols. Those are what turn a native
            // crash backtrace from `libquiche_jni.so+0x3f21` into `...(Java_..._nConnStreamSend+0x..)`
            // — the difference between diagnosing the intermittent JNI SIGABRT and guessing. The shim's
            // symbol table is a handful of nConn* entries (negligible size). macOS `strip -x` already
            // keeps global symbols.
            for (output in listOf(outputLib) + pinLibs.keys) {
                val stripCmd =
                    if (os == "macos") {
                        listOf("strip", "-x", output.absolutePath)
                    } else {
                        listOf("strip", "--strip-debug", output.absolutePath)
                    }
                ProcessBuilder(stripCmd).inheritIO().start().waitFor()
            }
            when (flavour) {
                QuicheFlavour.Production -> requireFlavour(outputLib, flavour, engine = false)
                is QuicheFlavour.Sim -> Unit
                is QuicheFlavour.Diag -> Unit
            }

            markerFile.writeText("quiche $quicheVersion JNI shim built on ${System.currentTimeMillis()}")
            val sizeKb = outputLib.length() / 1024
            logger.lifecycle("JNI shim built successfully ($os-$arch, ${sizeKb}KB)")
        }
    }
}

// libditchoom_qnet, the network I/O library, is built by :udp-natives (its sources, its host and Android tasks, its artifacts).

val jvmJniShimMacosX64 =
    if (isMacOS) createBuildJvmJniShimTask("macos", "x64", buildQuicheSharedMacosX64!!) else null
val jvmJniShimMacosArm64 =
    if (isMacOS) createBuildJvmJniShimTask("macos", "arm64", buildQuicheSharedMacosArm64!!) else null
val jvmJniShimLinuxX64 =
    if (isLinux) createBuildJvmJniShimTask("linux", "x64", buildQuicheSharedLinuxX64!!) else null
val jvmJniShimLinuxArm64 =
    if (isLinux) createBuildJvmJniShimTask("linux", "arm64", buildQuicheSharedLinuxArm64!!) else null

/**
 * Registers the tasks that build [owner]'s simulation natives for this host (`libquiche_sim`, its JNI shim and
 * the entropy pin library) and returns the last of them, or nothing on a host with no JVM natives of its own.
 * They are registered in this project, so no two cargo builds of this script run at once, and write only under
 * [owner]. The recipe stays here so that both flavours are one source, one patch list and one cargo invocation.
 */
fun registerQuicheSimNatives(owner: Project): List<TaskProvider<Task>> {
    val os =
        when {
            isMacOS -> "macos"
            isLinux -> "linux"
            else -> return emptyList()
        }
    val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
    val flavour = QuicheFlavour.Sim(owner)
    val shared = createBuildQuicheSharedTask(os, arch, flavour)
    // One clone is reset and patched per cargo task, and the JNI shims read the vendored header the
    // production build may be writing: the simulation build goes after this host's production natives.
    shared.configure { mustRunAfter("prepareQuicheNativeLib") }
    return listOf(createBuildJvmJniShimTask(os, arch, shared, flavour))
}

extra["registerQuicheSimNatives"] = ::registerQuicheSimNatives

/**
 * Registers the tasks that build [owner]'s diagnostic natives for this host (`libquiche_diag` and its JNI shim), the
 * production source and patches built WITH qlog, and returns the last of them (nothing on a host with no JVM natives of its
 * own). Registered in this project for the reason [registerQuicheSimNatives] is, and run after the simulation build, since
 * one clone of this script is reset and patched at a time.
 */
fun registerQuicheDiagNatives(owner: Project): List<TaskProvider<Task>> {
    // The platforms the staged production natives cover: the host's arch, or both arches of the host OS under
    // -PquicEchoAllArches (the multi-arch quic-echo image runs the diagnostic library on both).
    val os =
        when {
            isMacOS -> "macos"
            isLinux -> "linux"
            else -> return emptyList()
        }
    val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
    val arches = if (providers.gradleProperty("quicEchoAllArches").orNull == "true") listOf("x64", "arm64") else listOf(hostArch)
    val flavour = QuicheFlavour.Diag(owner)
    return arches.map { arch ->
        val shared = createBuildQuicheSharedTask(os, arch, flavour)
        shared.configure { mustRunAfter("prepareQuicheNativeLib") }
        createBuildJvmJniShimTask(os, arch, shared, flavour)
    }
}

extra["registerQuicheDiagNatives"] = ::registerQuicheDiagNatives

// qnet's own red tests (its C selftest) run in :udp-natives; the JVM suites here keep depending on them, so each Linux and
// macOS lane proves its kernel's batching before any Kotlin runs on it.
tasks.matching { it.name == "jvmTest" }.configureEach { dependsOn(":udp-natives:qnetSelftest") }

// Every macOS native the JVM jar publishes — libquiche + JNI shim for BOTH arches, whatever the host.
// The release injects build-apple's macos-*/lib dirs into the jar, so building only the host arch's
// shim there shipped macos-x64 without libquiche_jni.dylib (4.19.0-4.21.0), and JDK 17-20 on an Intel
// Mac could not load quiche. .github/scripts/verify-quiche-jvm-natives.sh gates the result.
if (isMacOS) {
    tasks.register("buildPublishedMacosQuicheNatives") {
        group = "build"
        description = "Build libquiche and the JNI shim for macos-arm64 and macos-x64 (the published macOS natives)"
        dependsOn(jvmJniShimMacosArm64!!, jvmJniShimMacosX64!!)
    }
}

// Unified entry point referenced by the handoff doc — builds every native lib
// needed to exercise quic on the current host's JVM (shared + JNI shim).
tasks.register("prepareQuicheNativeLib") {
    group = "build"
    description = "Build quiche shared lib and JNI shim for the current host OS/arch"
    if (isMacOS) {
        val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
        dependsOn(if (hostArch == "arm64") jvmJniShimMacosArm64!! else jvmJniShimMacosX64!!)
    }
    if (isLinux) {
        val hostArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
        dependsOn(if (hostArch == "arm64") jvmJniShimLinuxArm64!! else jvmJniShimLinuxX64!!)
    }
}

// Reset and patch the quiche checkout under build/quiche, unconditionally, for a build that compiles
// it outside the tasks above — CI's MinGW cross-build of the Windows JNI shim. The build tasks only
// prepare the tree when they run, and a warm cache skips them, which left the cross-build compiling
// whatever tree the cache restored: on PR #710 that was the tree patched for the commit before #709,
// so the Windows DLL shipped without either FIN patch. Writes build/quiche-source.properties (outside
// the cached directory, so it can only come from this run) naming the tree and its patch digest.
tasks.register("prepareQuicheSource") {
    group = "build"
    description = "Reset and patch the quiche checkout under build/quiche; record its path and patch digest"
    val buildDirProvider = quicheBuildDir
    val record = layout.buildDirectory.file("quiche-source.properties")
    outputs.upToDateWhen { false }
    doLast {
        val sourceDir = downloadQuicheSource(buildDirProvider.get().asFile, quicheVersion, quicheSha256)
        record.get().asFile.writeText("dir=${sourceDir.absolutePath}\ndigest=$quichePatchDigest\n")
        logger.lifecycle("Prepared quiche source ${sourceDir.absolutePath} (patch digest $quichePatchDigest)")
    }
}

// endregion quiche-native-inputs

// Stage built native libs into a directory added to the jvmTest runtime
// classpath (not to main resources — we don't want them in the base jvmJar).
// NativeLibLoader.getResourceAsStream("META-INF/native/...") picks them up
// from the classpath at test time; they publish as :quic-quiche-natives' artifacts, one per host.
val stagedNativeResourcesDir = layout.buildDirectory.dir("generated-native-resources/jvmMain")
val nativeLibsByPlatform =
    mapOf(
        "linux-x64" to listOf("libquiche.so", "libquiche_jni.so"),
        "linux-arm64" to listOf("libquiche.so", "libquiche_jni.so"),
        "macos-x64" to listOf("libquiche.dylib", "libquiche_jni.dylib"),
        "macos-arm64" to listOf("libquiche.dylib", "libquiche_jni.dylib"),
        // Windows ships one self-contained DLL:
        // quiche and BoringSSL are linked into quiche_jni.dll
        // (--whole-archive libquiche.a in build-linux.yaml's MinGW cross-compile), which exports both the
        // JNI entry points (JDK < 21, NativeLibLoader) and quiche's C API (JDK 21+, the FFM loader).
        "windows-x64" to listOf("quiche_jni.dll"),
    )

// `-PquicEchoAllArches=true` gates building the non-host-arch JNI shim
// during `stageQuicheNativeResources`. Off by default so local dev (which
// generally needs only the host arch) stays fast. CI sets it to true so
// the resulting `quicEchoJar` fat jar contains both linux-x64 AND
// linux-arm64 (or both macos arches) natives — required for the multi-arch
// `quic-echo` Docker image to run on both Linux x64 and Linux ARM64 CI
// jobs out of the same artifact.
val quicEchoAllArches =
    providers.gradleProperty("quicEchoAllArches").orNull == "true"

// The platforms whose natives this build produces and stages: the host's arch, or both of the host OS's
// arches under -PquicEchoAllArches. `libs/quiche/<platform>/lib` is the OUTPUT directory of that
// platform's build tasks, so the Copy reads exactly the platforms it declares a dependency on (below) and
// never one another task in the same build writes without it: a Linux build that compiles the linuxArm64
// Kotlin/Native target runs buildQuicheSharedLinuxArm64, and staging that directory without depending on
// it failed Gradle's validation. Windows has no Gradle producer (CI cross-builds it into the directory).
val hostQuicheArch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x64"
val stagedQuichePlatforms =
    (listOf("linux").filter { isLinux } + listOf("macos").filter { isMacOS })
        .flatMap { os -> if (quicEchoAllArches) listOf("$os-x64", "$os-arm64") else listOf("$os-$hostQuicheArch") }

tasks.register<Copy>("stageQuicheNativeResources") {
    group = "build"
    description = "Copy built quiche native libs into jvmTest classpath (META-INF/native/<platform>/...)"
    into(stagedNativeResourcesDir)
    for ((platform, libs) in nativeLibsByPlatform) {
        if (platform != "windows-x64" && platform !in stagedQuichePlatforms) continue
        val libDir = projectDir.resolve("libs/quiche/$platform/lib")
        into("META-INF/native/$platform") {
            from(libDir) { include(*libs.toTypedArray()) }
        }
    }
    // libditchoom_qnet is :udp-natives' (staged there under the same layout): a classpath that loads quiche loads qnet from it too.
    dependsOn(":udp-natives:stageQnetNativeResources")
    from(project(":udp-natives").layout.buildDirectory.dir("generated-native-resources/jvmMain"))
    // A jar built on this host loads this host's natives: staging without them is a build failure here,
    // not an UnsatisfiedLinkError in whoever runs the jar. (A Windows host stages what CI cross-built.)
    val hostArch = hostQuicheArch
    val required = stagedQuichePlatforms
    val stagedDir = stagedNativeResourcesDir
    val expected = required.associateWith { nativeLibsByPlatform.getValue(it) }
    doLast {
        val missing =
            expected.flatMap { (platform, libs) ->
                libs.map { "META-INF/native/$platform/$it" }.filterNot {
                    stagedDir
                        .get()
                        .file(it)
                        .asFile.isFile
                }
            }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "stageQuicheNativeResources staged no ${missing.joinToString()} on a ${System.getProperty("os.name")} " +
                    "$hostArch host: the " +
                    "native build for this host did not run or produced nothing, and a jar built from this " +
                    "directory could not load quiche.",
            )
        }
    }

    // Single-arch (default) path: this Copy reads each JNI shim's output dir
    // (libs/quiche/<platform>/lib), so it must declare a dependency on the
    // host-arch shim build — `prepareQuicheNativeLib` builds exactly that.
    // Without it, Gradle flags an undeclared task-output dependency and fails
    // validation on local non-allArches runs (CI always sets quicEchoAllArches,
    // whose branch below already declares the deps, so CI never hit this).
    dependsOn("prepareQuicheNativeLib")

    // Multi-arch path: depend on both x64 + arm64 JNI shim builds so the
    // staged dir has natives for both arches by the time `Copy` runs. We
    // attach to `stageQuicheNativeResources` rather than `quicEchoJar`
    // directly so any task depending on staging (including jvmTest itself)
    // sees the same multi-arch set when the flag is on.
    if (quicEchoAllArches) {
        if (isLinux) {
            jvmJniShimLinuxX64?.let { dependsOn(it) }
            jvmJniShimLinuxArm64?.let { dependsOn(it) }
        }
        if (isMacOS) {
            jvmJniShimMacosX64?.let { dependsOn(it) }
            jvmJniShimMacosArm64?.let { dependsOn(it) }
        }
    }
}

/** The `libquiche` binding `:quic-quiche:jvmTest` runs: `-PquicheJvmBackend`'s values. */
enum class QuicheJvmBackend(
    val id: String,
) {
    JNI("jni"),
    FFM("ffm"),
}

// buffer-pool's jar as `scripts/PoolTapPatch.java` writes it: its `IoBufferPool` tells `PoolTap` (test code) about every run it hands
// out and takes back, so a run still out is named by the stack, thread and time of its take. The patched jar goes first on the test
// classpath of this module's `jvmTest` only; the published library and every other task keep the stock jar. The writer uses the
// classfile API of a JDK 25 toolchain (the build's own, whichever JDK launches Gradle).
val poolTapToolchains = project.extensions.getByType<JavaToolchainService>()
val compilePoolTapPatch =
    tasks.register<JavaCompile>("compilePoolTapPatch") {
        source(rootProject.file("scripts/PoolTapPatch.java"))
        classpath = files()
        destinationDirectory.set(layout.buildDirectory.dir("pool-tap/patcher"))
        javaCompiler.set(poolTapToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(25)) })
        options.release.set(25)
    }
val buildPoolTapJar =
    tasks.register<JavaExec>("buildPoolTapJar") {
        val stock =
            provider {
                configurations
                    .getByName("jvmTestRuntimeClasspath")
                    .files
                    .filter { it.name.startsWith("buffer-pool-jvm-") }
            }
        val tapped = layout.buildDirectory.file("pool-tap/buffer-pool-tapped.jar")
        inputs.files(stock)
        outputs.file(tapped)
        classpath(compilePoolTapPatch.map { it.destinationDirectory })
        mainClass.set("PoolTapPatch")
        javaLauncher.set(poolTapToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
        // Gradle makes the output file's directory before the task runs.
        argumentProviders.add(CommandLineArgumentProvider { listOf(stock.get().single().absolutePath, tapped.get().asFile.absolutePath) })
    }

afterEvaluate {
    // The root build gives these tasks jvmTest's own classpath, but a Callable of files carries no task dependency: each one waits
    // for what builds that classpath itself, so it also runs without jvmTest, or beside it, on a fresh checkout.
    listOf(
        "coreAllocationTest",
        "jvmAllocationC1Test",
        "timingSensitiveTest",
        "jvmSimTest",
        "handshakeSweepTest",
        "releaseMeasureTest",
        "jvmDiagTest",
        "mainThreadSafetyTest",
        "retainedMemoryTest",
        "pendingTest",
        "lincheckTest",
    ).forEach { sharesJvmTestClasspath ->
        tasks.named(sharesJvmTestClasspath).configure {
            dependsOn("prepareQuicheNativeLib", "stageQuicheNativeResources", buildPoolTapJar)
        }
    }
    val tapeProperties = listOf("quic.tape", "quic.tape.stats", "quic.tape.keep", "quic.tape.replay", "quic.overlapCheck")
    tasks.named<Test>("jvmSimTest").configure {
        tapeProperties.forEach { name -> providers.gradleProperty(name).orNull?.let { systemProperty(name, it) } }
    }
    tasks.named<Test>("jvmTest").configure {
        dependsOn("prepareQuicheNativeLib", "stageQuicheNativeResources", buildPoolTapJar)
        classpath = files(layout.buildDirectory.file("pool-tap/buffer-pool-tapped.jar")) + classpath
        // libditchoom_qnet is built for Linux and macOS (QnetHost); on Windows the JDK engine is the stack, and NativeLinksJvmTests, which
        // is about the qnet engine's links, has no engine to open (the same exclusion :udp makes for its Qnet*EngineTests).
        if (org.gradle.internal.os.OperatingSystem
                .current()
                .isWindows
        ) {
            filter.excludeTestsMatching("com.ditchoom.quic.quiche.core.edge.NativeLinksJvmTests")
        }
        // Put staged natives on the test runtime classpath so NativeLibLoader
        // can extract them as classloader resources.
        classpath += files(stagedNativeResourcesDir)
        // `-PpoolTapJar=<jar>`: buffer-pool's jar as scripts/PoolTapPatch.java wrote it, first on the classpath, so each pool run's take is recorded with its stack.
        providers.gradleProperty("poolTapJar").orNull?.let {
            classpath = files(it) + classpath
            systemProperty("quiche.poolOut.tap", "true")
        }
        // The tape of the core's calls (src/coreTest/.../tape): `-Pquic.tape=off` keeps none, `-Pquic.tape.stats=<file>` appends each test's size,
        // `-Pquic.tape.keep=<folder>` writes every test's tape there, `-Pquic.tape.replay=<folder>` replays them all (EveryTapeReplaysTests),
        // `-Pquic.overlapCheck=<file>` names the threads the api loader's local patch (never committed) finds inside one connection together.
        tapeProperties.forEach { name -> providers.gradleProperty(name).orNull?.let { systemProperty(name, it) } }
        // The h3spec files H3SpecFilesTests holds the Kotlin case list, ledger and rows to: the pinned case list, the cases our server is known to fail, and the http3 tests the ledger names.
        systemProperty("h3spec.expectedFailures", rootProject.file("http3/h3spec/expected-failures.txt").absolutePath)
        systemProperty("h3spec.cases", rootProject.file("http3/h3spec/cases.txt").absolutePath)
        systemProperty("h3spec.http3Tests", rootProject.file("http3/src/commonTest/kotlin").absolutePath)

        // --- Pool-out gate -------------------------------------------------------
        // PoolOutListener (src/jvmTest) reads the I/O pool's runs out at the start and end of every test class; a class that
        // ends with more out than the limit above where it began, or a run that ends over its total, is written to the violations file, and the run fails by class name and count
        // when the tests are done. `-PpoolOutSites` also names the test methods that left runs out and the threads then alive.
        val poolOutDir =
            layout.buildDirectory
                .dir("reports/pool-out")
                .get()
                .asFile
        val poolOutReport = File(poolOutDir, "report.txt")
        val poolOutViolations = File(poolOutDir, "violations.txt")
        systemProperty("quiche.poolOut.report", poolOutReport.absolutePath)
        systemProperty("quiche.poolOut.violations", poolOutViolations.absolutePath)
        if (providers.gradleProperty("poolOutSites").isPresent) systemProperty("quiche.poolOut.sites", "true")
        // `-PpoolOutSettleSeconds=N` lets a class wait up to N seconds for its runs to come back (60 by default), to tell a slow return from a hold.
        providers.gradleProperty("poolOutSettleSeconds").orNull?.let { systemProperty("quiche.poolOut.settle.seconds", it) }
        // `-PpoolOutSitesSeconds=N`: with `-PpoolOutSites` or `-PpoolTapJar`, how long a class that left runs is waited for to give them back (5 by default).
        providers.gradleProperty("poolOutSitesSeconds").orNull?.let { systemProperty("quiche.poolOut.sites.seconds", it) }
        // `-PpoolOutPlant` makes PoolOutPlantedLeakTests leak more runs than the class limit: the proof the gate fails a leaking class by its name.
        if (providers.gradleProperty("poolOutPlant").isPresent) systemProperty("quiche.poolOut.plant", "true")
        // `-PpoolOutPlant=<n>` keeps n runs (under the class limit): the proof that the end-of-run count is checked and not only printed.
        val plantedText = providers.gradleProperty("poolOutPlant").getOrElse("")
        if (plantedText.toIntOrNull() != null) systemProperty("quiche.poolOut.plant.runs", plantedText)
        doFirst {
            poolOutDir.mkdirs()
            poolOutReport.delete()
            poolOutViolations.delete()
        }
        doLast {
            if (poolOutViolations.exists()) {
                val lines = poolOutViolations.readLines().filter { it.isNotBlank() }
                throw GradleException(
                    "${lines.size} pool-out violation(s): a class left more I/O pool runs out than the limit, " +
                        "or the run ended with runs out above the resident ones " +
                        "(rerun with -PpoolOutSites for the methods):\n" + lines.joinToString("\n") { "  $it" },
                )
            }
        }

        // --- Heap-corruption / UAF guard ---------------------------------------
        // `-PquicMallocCheck` runs the forked test workers under glibc's malloc
        // consistency checks. The worst QUIC bug class (the 3.2.12 JNI stream-
        // command use-after-free) reproduces under these, NOT ASAN — libquiche.a
        // is non-instrumented. MALLOC_CHECK_=3 aborts on the first detected heap
        // inconsistency (double-free, overflow); MALLOC_PERTURB_ poisons freed
        // memory so a UAF reads garbage and is more likely to trip a check. Set
        // here (on the Test task) rather than via shell env so the *worker* JVM
        // gets it regardless of Gradle daemon reuse. CI pairs this with a filter
        // to the recv-path + soak suites (see build-linux.yaml).
        if (providers.gradleProperty("quicMallocCheck").isPresent) {
            environment("MALLOC_CHECK_", "3")
            environment("MALLOC_PERTURB_", "165")
            environment("GLIBC_TUNABLES", "glibc.malloc.check=3")
            // macOS has no glibc, so the vars above are no-ops on Darwin (where local
            // repros run). Apple's libmalloc gives us the same class of guard: scribble
            // poisons freed memory (0x55) so a UAF read trips, pre-scribble (0xaa) catches
            // read-before-init, guard-edges traps overflow, and a double-free aborts
            // natively. Pair with MallocStackLogging + `malloc_history <pid> <addr>` to get
            // the freeing stack for whatever the next recv_info UAF reads.
            environment("MallocScribble", "1")
            environment("MallocPreScribble", "1")
            environment("MallocGuardEdges", "1")
        }

        // --- Native-crash diagnostics ------------------------------------------
        // When hunting the intermittent JNI SIGABRT, mirror the JVM fatal-error log
        // (hs_err: the crashing thread's native + Java/Kotlin stack, the signal, the
        // glibc abort reason) straight to stderr so it lands in the LIVE CI job log —
        // the one output that survives even when a killed/timed-out job fails to
        // upload artifacts. `-XX:+ErrorFileToStderr` and a file path are mutually
        // exclusive, so we choose the log; the core dump (workflow-enabled) is the
        // artifact for deep inspection. CI sets ORG_GRADLE_PROJECT_quicCrashDiag=1 so
        // every jvmTest worker in the job gets this; local runs are unaffected.
        // RUST_BACKTRACE is set on every run, local or CI: a panic in quiche (panic = abort) kills the JVM, and the backtrace is
        // all there is to read afterwards. `quiche.currentTest` makes the listener write the running test's name straight to the
        // process's stderr (and to jvm-logs/current-test-<pid>.txt) the moment it starts, which Gradle's own batched output cannot.
        environment("RUST_BACKTRACE", "1")
        systemProperty("quiche.currentTest", File(layout.buildDirectory.get().asFile, "jvm-logs").absolutePath)
        if (providers.gradleProperty("quicCrashDiag").isPresent) {
            jvmArgs("-XX:+ErrorFileToStderr")
            // Same signal CI sets job-wide (ORG_GRADLE_PROJECT_quicCrashDiag=1) → turn on the
            // recv_info lifecycle guard (RecvInfoLifecycleGuard) on every jvmTest worker. It
            // intercepts the intermittent recv_info use-after-free at the connRecv use site and
            // aborts with the captured *freeing* stack, so the next occurrence names the racing
            // free path instead of an opaque native SIGSEGV with no other-thread context.
            environment("QUIC_RECVINFO_GUARD", "1")
        }

        // --- Launcher selector --------------------------------------------------
        // The test JVM is the build's JDK 25 unless `-PjvmTestLauncher=<n>` names another: CI keeps
        // 21 (both backends) and 17 (JNI, the runtime Android / legacy-JVM consumers use) as
        // compatibility lanes. The java21/FFM classes are only on the FFM classpath, so a JNI lane on
        // 17 sees no UnsupportedClassVersionError.
        providers.gradleProperty("jvmTestLauncher").orNull?.let { version ->
            javaLauncher.set(
                project.extensions.getByType<JavaToolchainService>().launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(version.toInt()))
                },
            )
        }
        val launcherFeature =
            javaLauncher
                .get()
                .metadata
                .languageVersion
                .asInt()

        // --- Backend selector ---------------------------------------------------
        // The backend defaults to the one the published multi-release jar selects on this launcher:
        // FFM on JDK 21+, JNI below. `-PquicheJvmBackend=jni|ffm` overrides it; `jni` on 21+ is the JNI
        // lane CI keeps on JDK 21, and `ffm` below 21 is refused (the FFM bindings are JDK 21 bytecode).
        //
        // FFM prepends the java21 compilation output ahead of the base output, so its
        // `QuicheApiLoaderKt` shadows the base JNI one — the class shadowing a JDK 21+ consumer of the
        // multi-release jar gets, reproduced by classpath order. JNI leaves the java21 output off the
        // Test runtime classpath, so the base loader (→ JniQuicheApi) is the only one present.
        val backend =
            when (val requested = providers.gradleProperty("quicheJvmBackend").orNull) {
                null -> if (launcherFeature >= 21) QuicheJvmBackend.FFM else QuicheJvmBackend.JNI
                else ->
                    QuicheJvmBackend.entries.singleOrNull { it.id == requested }
                        ?: error("-PquicheJvmBackend must be one of ${QuicheJvmBackend.entries.map { it.id }}, got '$requested'")
            }
        require(backend == QuicheJvmBackend.JNI || launcherFeature >= 21) {
            "A JDK $launcherFeature test launcher cannot run -PquicheJvmBackend=ffm: the FFM bindings need JDK 21 or newer"
        }
        // #399: declare the INTENDED backend to the test JVM so a test can assert intent against
        // reality. Selection is pure classpath ordering, which leaves no trace; without this a lane
        // could silently run the other backend and still report green.
        systemProperty("quiche.expectedJvmBackend", backend.id)
        when (backend) {
            QuicheJvmBackend.FFM -> {
                dependsOn("compileJava21KotlinJvm")
                dependsOn(":udp-natives:compileJava21KotlinJvm")
                val ffmOutput =
                    kotlin
                        .jvm()
                        .compilations["java21"]
                        .output.allOutputs
                classpath = files(ffmOutput, udpNativesJava21Classes) + classpath
            }
            QuicheJvmBackend.JNI -> Unit
        }
        if (launcherFeature < 21) {
            // `--enable-native-access` (added globally above for FFM/Panama) is
            // pointless for the JNI backend and some older JVMs reject the
            // unknown flag outright, which would kill the test worker at startup.
            // Strip it; --add-opens java.base/java.nio stays (valid + harmless).
            jvmArgs = jvmArgs.orEmpty().filterNot { it.contains("enable-native-access") }
        }
    }
}

// --- Coverage-guided fuzzing (Jazzer) ----------------------------------------
// `quicHeaderFuzz` drives HeaderInfoFuzzer (src/jvmTest) — the quiche_header_info
// parse that runs on every received datagram before any connection exists — under
// Jazzer/libFuzzer. Jazzer is runtime-only here: the target uses the `byte[]`
// entry-point form so nothing in jvmTest compiles against Jazzer; the driver is
// pulled into a dedicated, non-test configuration resolved only by this task.
//
// NOTE on coverage signal: the real parser is native quiche, which JVM Jazzer
// cannot instrument, so libFuzzer's coverage feedback only sees the thin Kotlin
// forwarder. This is primarily a *crash/robustness* fuzzer — libFuzzer's signal
// handlers turn a native SIGSEGV/SIGABRT into a saved `crash-*` repro — and pairs
// with the MALLOC_CHECK_ CI lane that catches the heap-corruption class. Deeper
// coverage-guided fuzzing of the parser itself would need an ASAN libFuzzer build
// of quiche (a separate, larger effort).
val jazzerConfig =
    configurations.create("jazzer") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies { add("jazzer", libs.jazzer) }

// Seed corpus + crash/interesting-input output live under the module (corpus is
// committed so CI starts warm; the work dir is build/ and git-ignored).
val quicFuzzCorpusDir = projectDir.resolve("fuzz/corpus/header-info")
val quicFuzzWorkDir = layout.buildDirectory.dir("fuzz/header-info")

// Capture -> replay test: turns one captured connection (replay trace, qlog, the two captures of a lossy
// link) into a schedule fixture under sharedQuicheTestSuites/.../replay/fixtures and prints the test
// that replays it against a fresh quiche pair. The options are CaptureToReplayCli's:
//   ./gradlew :quic-quiche:captureToReplay -Pcapture="--name interop-peer-test --cell <logs/peer_ditchoom/test>"
tasks.register<JavaExec>("captureToReplay") {
    group = "trace"
    description = "Write the replay schedule of a captured QUIC connection and print its replay test."
    dependsOn("jvmTestClasses")
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.ditchoom.quic.quiche.replay.CaptureToReplayCliKt")
    workingDir = projectDir
    val capture = providers.gradleProperty("capture").orElse("")
    argumentProviders.add { capture.get().split(Regex("\\s+")).filter { it.isNotEmpty() } }
}

// Walk failure -> permanent test: converts one connection's walk recording (and the peer's, when there is one) into
// the network conditions it lived through, replays them against a core client and server on virtual time, and writes
// the anonymised conditions fixture and a test holding the core to the outcome it gives today:
//   ./gradlew :quic-quiche:conditionsFromTrace -Ptrace=<file> -Pname=<TestName> [-Ppeer=<file>] [-PfromMs=<n> -PtoMs=<n>]
tasks.register<JavaExec>("conditionsFromTrace") {
    group = "trace"
    description = "Write the conditions fixture and replay test of a walk recording."
    dependsOn("jvmTestClasses", "prepareQuicheNativeLib", "stageQuicheNativeResources")
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles, stagedNativeResourcesDir)
    mainClass.set("com.ditchoom.quic.quiche.replay.conditions.ConditionsFromTraceCliKt")
    workingDir = projectDir
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-opens", "java.base/java.nio=ALL-UNNAMED")
    val given =
        mapOf(
            "trace" to providers.gradleProperty("trace"),
            "name" to providers.gradleProperty("name"),
            "peer" to providers.gradleProperty("peer"),
            "from-ms" to providers.gradleProperty("fromMs"),
            "to-ms" to providers.gradleProperty("toMs"),
            "source" to providers.gradleProperty("source"),
        )
    argumentProviders.add {
        given.flatMap { (option, value) -> if (value.isPresent) listOf("--$option", value.get()) else emptyList() }
    }
}

tasks.register<JavaExec>("quicHeaderFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of quiche_header_info (HeaderInfoFuzzer). " +
        "Configure runtime with -PquicFuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses", "prepareQuicheNativeLib", "stageQuicheNativeResources")

    // Build the classpath from the jvm *test compilation* (compiled main+test output +
    // all runtime deps) plus the staged native libs NativeLibLoader extracts — i.e.
    // exactly what jvmTest runs with, but WITHOUT referencing the jvmTest *task*, so
    // launching the fuzzer doesn't first execute the entire jvmTest suite. The Jazzer
    // driver itself comes from the dedicated `jazzer` configuration.
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
            stagedNativeResourcesDir,
        ) + jazzerConfig

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("quicFuzzSeconds").orElse("60")
    val corpusDir = quicFuzzCorpusDir
    val workDir = quicFuzzWorkDir

    doFirst {
        corpusDir.mkdirs()
        val work = workDir.get().asFile
        work.resolve("corpus").mkdirs()
    }

    // libFuzzer writes crash-*/oom-*/timeout-* repro files to artifact_prefix, and
    // new interesting inputs only to the FIRST positional corpus dir. We make that a
    // gitignored build/ dir so the committed seed corpus (passed second, read-only in
    // practice) stays pristine across local runs.
    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.quic.quiche.fuzz.HeaderInfoFuzzer",
            "--instrumentation_includes=com.ditchoom.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// --- Native ASAN + coverage-guided fuzzing (cargo-fuzz) ----------------------
// The counterpart the Jazzer task above (and fuzz/README.md) call for: cargo-fuzz builds quiche itself
// with SanitizerCoverage + AddressSanitizer, so libFuzzer gets REAL edge coverage of the Rust parser and
// ASAN catches the heap-overflow / use-after-free class. Locally: cov climbed to ~162 and the corpus grew
// from 12 seeds to 47 in 30s — the coverage feedback the JVM lane can't produce.
//
// Prereqs (NOT auto-installed — this is opt-in, like the Android NDK tasks): a nightly Rust toolchain and
// `cargo install cargo-fuzz`. Reuses the SAME committed seed corpus as the Jazzer target; new inputs and
// crash repros go under build/ (gitignored). quiche is pinned to the shipped version via fuzz/native/Cargo.toml.
//
// Targets (fuzz/native/fuzz_targets/):
//   - header_info — quiche::Header::from_slice (public-header parse on every datagram)
//   - conn_recv   — quiche::accept + Connection::recv (the full server recv state machine; pre-auth surface)
//
// By default both ASAN+SanCov-instrument quiche's RUST. `-PquicFuzzBoringSslAsan` additionally ASAN-builds
// the vendored BoringSSL C so a memory bug in the crypto path is caught too — it needs a clang toolchain
// whose LLVM matches the Rust toolchain's ASAN runtime (gcc's libasan won't coexist with cargo-fuzz's
// LLVM ASAN). That path is opt-in and deliberately kept OUT of the gating CI lane until verified on a
// clang host. Local verification of THIS change covered the Rust-ASAN path only (no clang available).
fun registerNativeFuzz(
    taskName: String,
    target: String,
    workSubdir: String,
) = tasks.register<Exec>(taskName) {
    group = "verification"
    description = "ASAN + coverage-guided cargo-fuzz of quiche ($target). Requires nightly Rust + cargo-fuzz. " +
        "-PquicFuzzSeconds=<n> (default 60); -PquicFuzzBoringSslAsan to also ASAN-build BoringSSL (needs clang)."
    workingDir = projectDir
    environment("ASAN_OPTIONS", "detect_leaks=0") // recv/parse keep no long-lived state; LSAN noise only
    if (providers.gradleProperty("quicFuzzBoringSslAsan").isPresent) {
        // clang (not gcc) so BoringSSL's ASAN runtime is the same LLVM one cargo-fuzz links for the Rust
        // side; fuzzer-no-link adds the SanitizerCoverage libFuzzer consumes without its own main.
        environment("CC", "clang")
        environment("CXX", "clang++")
        environment("CFLAGS", "-fsanitize=address,fuzzer-no-link -g1")
        environment("CXXFLAGS", "-fsanitize=address,fuzzer-no-link -g1")
    }
    doFirst {
        val maxSeconds = providers.gradleProperty("quicFuzzSeconds").orElse("60").get()
        val seedCorpus = projectDir.resolve("fuzz/corpus/header-info")
        val workCorpus =
            layout.buildDirectory
                .dir("fuzz-native/$workSubdir")
                .get()
                .asFile
        workCorpus.mkdirs()
        // First positional corpus dir receives new inputs (gitignored build/); the committed seed is
        // passed second so coverage starts warm without mutating the checked-in vectors.
        commandLine(
            "cargo",
            "+nightly",
            "fuzz",
            "run",
            "--fuzz-dir",
            "fuzz/native",
            target,
            workCorpus.absolutePath,
            seedCorpus.absolutePath,
            "--",
            "-print_final_stats=1",
            "-max_total_time=$maxSeconds",
        )
    }
}

registerNativeFuzz("quicHeaderFuzzNative", "header_info", "header-info-corpus")
registerNativeFuzz("quicConnRecvFuzzNative", "conn_recv", "conn-recv-corpus")

// region quiche-native-inputs
// --- Android JNI native library build ---
// Builds quiche via cargo-ndk and compiles the JNI shim with NDK clang.
// Requires: rustup, cargo-ndk, Android NDK, Rust Android targets
//   rustup target add x86_64-linux-android aarch64-linux-android armv7-linux-androideabi
//   cargo install cargo-ndk

// The one pinned NDK (native-toolchains.properties); see gradle/native-toolchains.gradle.kts
apply(from = rootProject.file("gradle/native-toolchains.gradle.kts"))
val androidNdkPin: String = extra["androidNdkPin"] as String
val androidNdkDir: File? = extra["androidNdkDir"] as File?
val androidNdkProblem: String? = extra["androidNdkProblem"] as String?

/**
 * CI builds the published Apple binaries with exactly the Xcode of native-toolchains.properties (`xcode=`); a developer Mac may carry
 * another one, so here it is a warning (once per build), not a failure. The Xcode is part of the native cache keys.
 */
val warnIfXcodeDiffers: Unit by lazy {
    val pinned = extra["xcodePin"] as String
    val actual =
        commandOutput("xcodebuild", "-version")
            .map {
                it
                    .lineSequence()
                    .first()
                    .removePrefix("Xcode ")
                    .trim()
            }.getOrNull()
    if (actual != pinned) {
        logger.warn(
            "Xcode ${actual ?: "(none found)"} builds these Apple natives; CI and the published binaries use Xcode $pinned " +
                "(native-toolchains.properties). Fine for local work, but a result from this machine is not what CI will produce.",
        )
    }
}

/**
 * Linker flags that make a 64-bit Android library loadable on a device with 16 KB memory pages (required by Google Play for apps targeting
 * Android 15+). NDK r27 links with a 4 KB max-page-size unless told otherwise, and such a library cannot be mapped on a 16 KB-page device:
 * System.loadLibrary throws. 32-bit ABIs are exempt and keep the NDK default. Checked on every shipped AAR by
 * .github/scripts/check-android-page-alignment.py.
 */
fun androidPageSizeLinkFlags(abi: String): List<String> =
    if (abi == "arm64-v8a" || abi == "x86_64") listOf("-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384") else emptyList()

data class AndroidAbi(
    val abi: String,
    val rustTarget: String,
    val ndkClangPrefix: String,
)

val allAndroidAbis =
    listOf(
        AndroidAbi("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android24"),
        AndroidAbi("armeabi-v7a", "armv7-linux-androideabi", "armv7a-linux-androideabi24"),
        AndroidAbi("x86_64", "x86_64-linux-android", "x86_64-linux-android24"),
    )

// `-PquicheAndroidAbis=x86_64` (comma-separated) builds, and so packages, only the named ABIs. An emulator
// lane runs one ABI, but every connected* and merge*JniLibFolders task depends on every ABI task, so it
// used to compile the other two through cargo-ndk as well (~2.5 minutes). Unset builds all of them, which
// is what a release and the default local build want.
val androidAbis =
    providers
        .gradleProperty("quicheAndroidAbis")
        .map { requested ->
            val names = requested.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val unknown = names - allAndroidAbis.map { it.abi }.toSet()
            require(names.isNotEmpty() && unknown.isEmpty()) {
                "quicheAndroidAbis=$requested: unknown ABI $unknown; choose from ${allAndroidAbis.map { it.abi }}"
            }
            allAndroidAbis.filter { it.abi in names }
        }.getOrElse(allAndroidAbis)

// `-PquicheAndroidNativesPrebuilt=true`: CI restored the Android natives from a cache keyed on exactly the
// inputs of this region, so the tasks only check that their outputs are there. A fresh runner has no Gradle
// history, so without this every restored library would be compiled again. Unset, the tasks build.
val androidNativesPrebuilt =
    providers.gradleProperty("quicheAndroidNativesPrebuilt").map(String::toBooleanStrict).getOrElse(false)

fun createBuildAndroidJniTask(abi: AndroidAbi): TaskProvider<Task>? {
    val resolvedNdk = androidNdkDir
    if (resolvedNdk == null && androidNdkProblem == null) return null
    val outputDir = projectDir.resolve("src/androidMain/jniLibs/${abi.abi}")
    val outputLib = outputDir.resolve("libquiche_jni.so")

    return tasks.register("buildAndroidJni${abi.abi.replace("-", "").replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Build quiche + JNI shim for Android ${abi.abi}"
        // Track the C source + quiche version as inputs and the .so itself as the
        // output. Gradle's content-hashed up-to-date check then rebuilds whenever
        // quiche_jni.c changes — NOT a version-keyed `.built-<ver>` marker, which
        // (the old bug) survived every C-source edit at the same quiche version and
        // shipped a stale .so missing newly-added JNI symbols (e.g.
        // nConnDgramMaxWritableLen) → UnsatisfiedLinkError at runtime. This mirrors
        // the host JNI-shim task. Do NOT reintroduce a marker + onlyIf gate.
        inputs.property("quicheVersion", quicheVersion)
        inputs.property("quichePatchDigest", quichePatchDigest)
        inputs.property("quicheQlog", quicheQlogOptIn)
        inputs.files(fileTree(projectDir.resolve("src/jni")) { exclude("test/**") })
        // Both natives are outputs: the thin JNI shim and the self-contained cdylib it DT_NEEDEDs.
        outputs.files(outputLib, outputDir.resolve("libquiche.so"))

        doLast {
            if (androidNativesPrebuilt) {
                val missing = listOf(outputLib, outputDir.resolve("libquiche.so")).filterNot { it.isFile && it.length() > 0 }
                if (missing.isNotEmpty()) {
                    throw GradleException(
                        "quicheAndroidNativesPrebuilt=true but ${abi.abi} natives are missing: $missing. " +
                            "The cache restore did not produce them; build without the property.",
                    )
                }
                logger.lifecycle("Android ${abi.abi} natives restored from cache: ${outputLib.absolutePath}")
                return@doLast
            }
            val ndk = resolvedNdk ?: throw GradleException(androidNdkProblem ?: "Android NDK is not available")
            // 1. Get quiche source (reuses shared clone)
            val buildDir = quicheBuildDir.get().asFile
            val sourceDir = downloadQuicheSource(buildDir, quicheVersion, quicheSha256)

            // 2. Build quiche for Android via cargo ndk
            logger.lifecycle("Building quiche for Android ${abi.abi}...")
            val env = mutableMapOf<String, String>()
            env.putAll(quicheCargoProfile)
            env["ANDROID_NDK_HOME"] = ndk.absolutePath
            env["RUSTFLAGS"] = "$quicheRustcOpt -C strip=symbols"
            rustToolchain.requireTarget(abi.rustTarget)
            env["PATH"] = rustToolchain.childPath()

            val cargoResult =
                ProcessBuilder(
                    rustToolchain.cargo,
                    "ndk",
                    "--target",
                    abi.abi,
                    "--platform",
                    "24",
                    "--",
                    "build",
                    "--locked",
                    "--release",
                    "--package",
                    "quiche",
                    "--no-default-features",
                    "--features",
                    // qlog: see the static-lib task — required for the QUIC_QLOG_DIR diagnostics binding.
                    // Android has no external prebuilt BoringSSL: quiche 0.29 removed `boringssl-vendored`,
                    // so boring-sys (boringssl-boring-crate) builds BoringSSL + runs bindgen — the host
                    // needs libclang (the CI job installs libclang-dev; NDK clang covers the target).
                    quicheFeatureList("ffi,boringssl-boring-crate", quicheQlogOptIn),
                ).directory(sourceDir)
                    .also { pb -> pb.environment().putAll(env) }
                    .redirectErrorStream(true)
                    .start()
                    .also { it.inputStream.bufferedReader().forEachLine { line -> logger.lifecycle(line) } }
                    .waitFor()
            if (cargoResult != 0) throw GradleException("cargo ndk build failed for ${abi.abi}")

            // 3. Ship the self-contained cdylib in jniLibs; the shim links against it (dedup — quiche +
            // BoringSSL live once in libquiche.so, not re-bundled into the shim). boring-crate statically
            // links BoringSSL into libquiche.so; Android resolves the shim's DT_NEEDED=libquiche.so from
            // the same APK nativeLibraryDir.
            outputDir.mkdirs()
            val quicheShared = sourceDir.resolve("target/${abi.rustTarget}/release/libquiche.so")
            if (!quicheShared.exists()) throw GradleException("libquiche.so not found at ${quicheShared.absolutePath}")
            // Android's cdylib-link-lines branch already emits an unversioned soname (libquiche.so), which
            // is the only form Android's APK packaging keeps and the shim can DT_NEEDED from the
            // nativeLibraryDir — no soname fix-up needed here (unlike linux, patched in build.rs).
            quicheShared.copyTo(outputDir.resolve("libquiche.so"), overwrite = true)

            // 4. Compile JNI shim with NDK clang
            val ndkHost = if (org.jetbrains.kotlin.konan.target.HostManager.hostIsMac) "darwin-x86_64" else "linux-x86_64"
            val ndkToolchain = ndk.resolve("toolchains/llvm/prebuilt/$ndkHost")
            val ndkClang = ndkToolchain.resolve("bin/${abi.ndkClangPrefix}-clang")
            val llvmStrip = ndkToolchain.resolve("bin/llvm-strip")
            val javaHome =
                System.getenv("JAVA_HOME") ?: org.gradle.internal.jvm.Jvm
                    .current()
                    .javaHome.absolutePath

            logger.lifecycle("Compiling JNI shim for ${abi.abi}...")
            val clangResult =
                ProcessBuilder(
                    ndkClang.absolutePath,
                    "-shared",
                    "-fPIC",
                    "-Wall",
                    "-o",
                    outputLib.absolutePath,
                    projectDir.resolve("src/jni/quiche_jni.c").absolutePath,
                    "-I$javaHome/include",
                    // jni_md.h lives in a host-platform-specific subdir of $JAVA_HOME/include.
                    // Android NDK's toolchain doesn't provide jni.h, so we source it from the
                    // host JDK running Gradle.
                    "-I$javaHome/include/${if (org.gradle.internal.os.OperatingSystem
                            .current()
                            .isMacOsX
                    ) {
                        "darwin"
                    } else {
                        "linux"
                    }}",
                    "-I${projectDir.resolve("libs/quiche/include").absolutePath}",
                    // Dynamically link the sibling libquiche.so via -lquiche (quiche_jni.c calls only
                    // quiche_*, never BoringSSL); --no-undefined fails the link here rather than at a
                    // runtime dlopen if anything is unresolved.
                    "-L${outputDir.absolutePath}",
                    "-lquiche",
                    "-lm",
                    "-ldl",
                    "-llog",
                    "-Wl,--no-undefined",
                    // 16 KB pages: see androidPageSizeLinkFlags.
                    *androidPageSizeLinkFlags(abi.abi).toTypedArray(),
                ).redirectErrorStream(true)
                    .start()
                    .also { it.inputStream.bufferedReader().forEachLine { line -> logger.lifecycle(line) } }
                    .waitFor()
            if (clangResult != 0) throw GradleException("JNI shim compilation failed for ${abi.abi}")

            ProcessBuilder(llvmStrip.absolutePath, "--strip-all", outputLib.absolutePath).start().waitFor()

            logger.lifecycle("Built: ${outputLib.absolutePath} (${outputLib.length() / 1024}KB)")
        }
    }
}

val androidJniTasks = androidAbis.mapNotNull { createBuildAndroidJniTask(it) }
// endregion quiche-native-inputs

if (androidJniTasks.isNotEmpty()) {
    tasks.register("buildAndroidNativeLibs") {
        group = "build"
        description = "Build quiche JNI shims for all Android ABIs"
        dependsOn(androidJniTasks)
    }

    // Ensure JNI shims are built before any connected Android test and
    // before Gradle's own jniLib-folder merge (Gradle 8.14 strict mode
    // flags mergeJniLibFolders as having an implicit dependency on the
    // buildAndroidJni* task outputs via src/androidMain/jniLibs/<abi>/).
    afterEvaluate {
        tasks
            .matching {
                (it.name.startsWith("connected") && it.name.contains("AndroidTest")) ||
                    (it.name.startsWith("merge") && it.name.endsWith("JniLibFolders"))
            }.configureEach {
                dependsOn(androidJniTasks)
            }
    }
}

// --- Measurement tests are not lane tests ---
//
// DecodeRateMeasureTests and LoopTurnBudgetMeasureTests print tables and assert nothing about them: the numbers are the
// machine's, and a Kotlin/Native debug test binary is about 100 times slower than the release one, so its numbers are not
// the policy's source. Run 49446333893 (alpha07) spent 2 and 7.4 minutes of the macOS integration job on them, which then
// hit its time limit. No lane runs them: the native test tasks and jvmTest leave them out (unless -PrunMeasureTests, for jvmTest),
// a test.kexe run directly takes scripts/measure-test-filter.sh, and the non-gating job .github/workflows/measure-tests.yaml runs them on the optimized binaries
// (macosArm64MeasureTest, linuxX64MeasureTest) and on the JVM, and uploads what they print.
// The classes are listed in measure-test-classes.txt, which scripts/measure-test-filter.sh also reads for the lanes that run a
// test.kexe directly. DecodeInflateMeasureTests is JVM only (java.util.zip); it asserts the policy's rates against this
// machine's, so a shared runner's rate is a red it cannot fix.
val measureTestClasses = file("measure-test-classes.txt").readLines().filter { it.isNotBlank() }

/** The core's allocation gates: src/allocationGateTest, counted by each platform's own platformAllocationGate. */
val allocationGateClass = "com.ditchoom.quic.quiche.core.edge.CoreAllocationGates"

// --- Build stamp: the commit a walk binary was built from ---
//
// Stamped into what a walk runs — the quic-echo jar (as a resource) and the Android probe (as a
// constant) — so every START line names the build it came from. Runs on every build, because the
// answer moves with every commit and every edit, but rewrites a file only when the stamp changed, so a
// build whose stamp did not move recompiles nothing. An empty stamp means git had no answer; the
// binary reports that as `build=unknown(NotStamped)` rather than leaving the field out.
val scopedIoModel = rootProject.layout.projectDirectory.dir("src/scopedIoModel/kotlin")
val buildStampDir = layout.buildDirectory.dir("generated/buildStamp")
val generateBuildStamp =
    tasks.register("generateBuildStamp") {
        group = "build"
        description = "Stamp the git commit into the quic-echo jar and the Android probe"
        val repo = rootProject.projectDir
        val out = buildStampDir
        outputs.dir(out)
        outputs.upToDateWhen { false }
        doLast {
            fun git(vararg args: String): String? =
                runCatching {
                    val process = ProcessBuilder(listOf("git", *args)).directory(repo).start()
                    val text =
                        process.inputStream
                            .bufferedReader()
                            .readText()
                            .trim()
                    text.takeIf { process.waitFor() == 0 }
                }.getOrNull()
            val sha = git("rev-parse", "HEAD").orEmpty()
            val dirty = sha.isNotEmpty() && git("status", "--porcelain", "--untracked-files=no").orEmpty().isNotEmpty()
            val stamp = if (dirty) "$sha+dirty" else sha

            fun writeIfChanged(
                file: File,
                text: String,
            ) {
                if (!file.exists() || file.readText() != text) {
                    file.parentFile.mkdirs()
                    file.writeText(text)
                }
            }
            val dir = out.get().asFile
            writeIfChanged(dir.resolve("resources/build-revision.txt"), stamp + "\n")
            writeIfChanged(
                dir.resolve("kotlin/com/ditchoom/quic/quiche/ProbeBuildStamp.kt"),
                "// Generated by :quic-quiche:generateBuildStamp — DO NOT EDIT.\n" +
                    "package com.ditchoom.quic.quiche\n\n" +
                    "/** The commit this probe was built from: `<sha>`, `<sha>+dirty`, or empty when git had no answer. */\n" +
                    "internal const val PROBE_BUILD_STAMP: String = \"$stamp\"\n",
            )
        }
    }

// --- Host-side harness servers for the Android instrumented tests ---
//
// Three independent facts decide how a device reaches a host-side harness server, and collapsing
// them into one constant is what made this path answer all three wrong on real hardware:
//
//   * transport   — `adb reverse` forwards TCP only, so the TCP control channel can ride the
//                   device's own loopback and the UDP quic-echo harness can never;
//   * device kind — an emulator has a built-in `10.0.2.2` alias for the host's loopback, a physical
//                   device has nothing of the kind and must traverse the real network;
//   * liveness    — whether anything is actually listening on the port.
//
// Only the host can answer the first two, so it answers them here and CARRIES the result down as
// instrumentation arguments, exactly as it already did for the OS-assigned ports. The device half is
// HarnessEndpoints.kt in src/androidInstrumentedTest.

afterEvaluate {
    /**
     * Which device every adb call below talks to.
     *
     * Bare `adb` fails with "more than one device/emulator" the moment a developer has an emulator
     * and a handset attached — and the call that fails is `adb reverse`, which turns the control
     * channel into a skipped suite rather than an error. A Gradle property takes precedence over
     * ANDROID_SERIAL because it is the channel that reliably reaches the build: a long-lived Gradle
     * daemon's environment comes from whichever client first started it, not from this invocation.
     */
    val androidSerial: String? =
        (project.findProperty("androidSerial") as String?)?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SERIAL")?.takeIf { it.isNotBlank() }

    /** `adb`, pinned with `-s` whenever a serial is known. */
    fun adbCommand(vararg args: String): List<String> =
        buildList {
            add("adb")
            if (androidSerial != null) {
                add("-s")
                add(androidSerial)
            }
            addAll(args)
        }

    fun adbOutput(vararg args: String): String {
        val process =
            ProcessBuilder(adbCommand(*args))
                .redirectErrorStream(true)
                .start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return text.trim()
    }

    /**
     * Emulator or physical device, read off the target itself.
     *
     * `getprop`, not a pattern match on the serial string: "emulator-5554" is a convention of the
     * adb server's local-transport naming, not a property of the device, and it says nothing about a
     * remote or Cuttlefish target. `ro.kernel.qemu` is the classic flag; `ro.boot.qemu` is what newer
     * images set. Measured: `1`/`1` on the local API-36 AVD, `0`/absent on an SM-F956U1.
     */
    fun deviceIsEmulator(): Boolean =
        adbOutput("shell", "getprop", "ro.kernel.qemu") == "1" ||
            adbOutput("shell", "getprop", "ro.boot.qemu") == "1"

    /** The device's own global IPv4 addresses, used to find which host interface shares its segment. */
    fun deviceIpv4Addresses(): List<String> =
        Regex("""inet (\d+\.\d+\.\d+\.\d+)""")
            .findAll(adbOutput("shell", "ip", "-4", "-o", "addr", "show", "scope", "global"))
            .map { it.groupValues[1] }
            .toList()

    fun sameIpv4Subnet(
        host: InetAddress,
        device: InetAddress,
        prefixLength: Int,
    ): Boolean {
        val a = host.address
        val b = device.address
        if (a.size != 4 || b.size != 4) return false
        for (i in 0 until 4) {
            val bitsHere = minOf(8, maxOf(0, prefixLength - i * 8))
            val mask = if (bitsHere == 0) 0 else (0xFF shl (8 - bitsHere)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
        }
        return true
    }

    /**
     * Host IPv4 addresses this device might be able to reach, best first.
     *
     * The ordering is a **routing** fact and never an address-range guess. On this developer's
     * machine the Wi-Fi LAN and the VPN both sit inside 100.64.0.0/10, so a rule of the form "100.x
     * means VPN" (or "means LAN") picks the wrong one about half the time; "the interface whose own
     * subnet contains the device's address" is measured from both ends and cannot. Point-to-point
     * interfaces are dropped outright: a /32 tunnel endpoint has no subnet for a device to be on.
     *
     * This is still only an ordering. The probe below is what decides.
     */
    fun hostIpv4Candidates(deviceAddresses: List<String>): List<String> {
        val deviceInets =
            deviceAddresses.mapNotNull { raw ->
                runCatching { InetAddress.getByName(raw) }.getOrNull() as? Inet4Address
            }
        val ranked = mutableListOf<Pair<Int, String>>()
        for (nif in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
            for (ifAddr in nif.interfaceAddresses) {
                val addr = ifAddr.address as? Inet4Address ?: continue
                val prefix = ifAddr.networkPrefixLength.toInt()
                val sharesSegment = deviceInets.any { sameIpv4Subnet(addr, it, prefix) }
                ranked += (if (sharesSegment) 0 else 1) to addr.hostAddress
            }
        }
        return ranked
            .sortedBy { it.first }
            .map { it.second }
            .distinct()
    }

    /**
     * Prove a UDP datagram round-trips device → host → device on [hostAddress], before the run.
     *
     * Detect-and-verify, never detect-and-hope: auto-detection on a multi-homed host is exactly the
     * guess this wiring exists to remove, so the chosen address has to be demonstrated rather than
     * argued for. An explicit override skips detection but not this.
     *
     * Deliberately bound to an **ephemeral** socket, not the harness port: this answers "can these
     * two machines exchange UDP at all", which is a different question from "is the harness alive".
     * Keeping them separate is what lets a dead harness port stay a loud failure instead of being
     * downgraded to a routing skip.
     */
    fun probeUdpRoundTrip(hostAddress: String): Boolean {
        val token = "socket-harness-probe-${System.nanoTime()}"
        DatagramSocket(0).use { socket ->
            socket.soTimeout = 6_000
            // `timeout` bounds the whole thing because toybox nc lingers after stdin EOF; `-w`
            // bounds nc's own wait for the echo it prints back to stdout.
            val sender =
                ProcessBuilder(
                    adbCommand("shell", "echo -n $token | timeout 8 nc -u -w 4 $hostAddress ${socket.localPort}"),
                ).redirectErrorStream(true)
                    .start()
            try {
                // @Suppress("NoByteArrayInProd") — java.net.DatagramPacket's only constructor takes
                // one; this is a build script, not a production source set.
                val inbound = DatagramPacket(ByteArray(256), 256)
                socket.receive(inbound)
                val received = String(inbound.data, 0, inbound.length)
                if (received != token) {
                    logger.lifecycle("[harness-probe] $hostAddress: unexpected datagram '$received'")
                    return false
                }
                socket.send(DatagramPacket(inbound.data, inbound.length, inbound.address, inbound.port))
                val echoed = sender.inputStream.bufferedReader().readText()
                return echoed.contains(token)
            } catch (e: Exception) {
                logger.lifecycle("[harness-probe] $hostAddress: ${e.javaClass.simpleName}: ${e.message}")
                return false
            } finally {
                sender.destroy()
            }
        }
    }

    val quicTestServerPidFile =
        layout.buildDirectory
            .file("quic-test-server.pid")
            .get()
            .asFile

    // Where the started servers record the port the OS actually gave them, so
    // androidQuicIntegrationTest can hand it to the instrumented run. A file rather than a Gradle
    // property because the servers are separate processes started in a doLast.
    val quicTestServerPortFile =
        layout.buildDirectory
            .file("quic-test-server.port")
            .get()
            .asFile

    tasks.register("startQuicTestServer") {
        group = "verification"
        description = "Start a QUIC echo server on an OS-assigned port for Android instrumented tests"
        // prepareQuicheNativeLib + stageQuicheNativeResources build and stage the *host* quiche
        // natives. Without them this task starts a JVM whose classpath has no
        // META-INF/native/<os>-<arch>/libquiche.dylib, and NativeLibLoader fails at
        // JniQuicheApi.<clinit> — which is not a missing build so much as a missing dependency:
        // the file exists in the staged dir, it simply was never put on this classpath.
        dependsOn(
            "compileTestKotlinJvm",
            "jvmTestProcessResources",
            "prepareQuicheNativeLib",
            "stageQuicheNativeResources",
        )

        doLast {
            if (quicTestServerPidFile.exists()) {
                val oldPid = quicTestServerPidFile.readText().trim()
                ProcessBuilder("kill", oldPid).start().waitFor()
                quicTestServerPidFile.delete()
            }

            val testClasspath =
                kotlin
                    .jvm()
                    .compilations["test"]
                    .runtimeDependencyFiles.files +
                    kotlin
                        .jvm()
                        .compilations["test"]
                        .output.allOutputs.files +
                    kotlin
                        .jvm()
                        .compilations["main"]
                        .output.allOutputs.files +
                    kotlin
                        .jvm()
                        .compilations["java21"]
                        .output.allOutputs.files +
                    // The staged host natives (META-INF/native/<os>-<arch>/). Deliberately not in the
                    // base jvmJar (see the comment at stagedNativeResourcesDir), so they have to be
                    // added to *this* classpath explicitly — NativeLibLoader reads them as classpath
                    // resources.
                    files(stagedNativeResourcesDir)

            val classpathStr = testClasspath.joinToString(File.pathSeparator)
            val javaExec =
                org.gradle.internal.jvm.Jvm
                    .current()
                    .javaExecutable.absolutePath
            val certDir = projectDir.resolve("testcerts")

            val process =
                ProcessBuilder(
                    javaExec,
                    "--enable-native-access=ALL-UNNAMED",
                    "--add-opens",
                    "java.base/java.nio=ALL-UNNAMED",
                    "-cp",
                    classpathStr,
                    "com.ditchoom.quic.quiche.QuicEchoTestServerKt",
                    certDir.resolve("cert.crt").absolutePath,
                    certDir.resolve("cert.key").absolutePath,
                    // 0 → the OS assigns. The bound port comes back on the READY line below.
                    "0",
                ).redirectErrorStream(true)
                    .start()

            quicTestServerPidFile.parentFile.mkdirs()
            quicTestServerPidFile.writeText(process.pid().toString())

            // Wait for readiness AND capture the port the OS assigned. The port is only knowable
            // from this line — that is the whole point of not pinning one.
            val reader = process.inputStream.bufferedReader()
            val deadline = System.currentTimeMillis() + 30_000
            var boundPort = -1
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    logger.lifecycle("[quic-server] $line")
                    if (line.contains("READY")) {
                        boundPort =
                            Regex("port=(\\d+)")
                                .find(line)
                                ?.groupValues
                                ?.get(1)
                                ?.toIntOrNull()
                                ?: throw GradleException("QUIC test server READY line had no parsable port: $line")
                        break
                    }
                }
                if (!process.isAlive) break
                Thread.sleep(100)
            }
            if (!process.isAlive) throw GradleException("QUIC test server failed to start")
            if (boundPort <= 0) throw GradleException("QUIC test server never reported a bound port")

            quicTestServerPortFile.writeText(boundPort.toString())

            // NO `adb reverse` here, deliberately. This server is UDP and `adb reverse` forwards TCP
            // only, so the mapping that used to be set up here forwarded a TCP port nothing listened
            // on — dead wiring that implied a device-side route which has never existed. The device
            // reaches this server by address instead: the emulator's 10.0.2.2 host alias, or a probed
            // host LAN address on real hardware. androidQuicIntegrationTest works out which.
            logger.lifecycle("QUIC test server running (PID ${process.pid()}) on UDP port $boundPort")
        }
    }

    tasks.register("stopQuicTestServer") {
        group = "verification"
        description = "Stop the QUIC echo test server"
        doLast {
            // No `adb reverse --remove` counterpart: startQuicTestServer no longer creates one,
            // because adb reverse is TCP-only and this server is UDP. See the note there.
            quicTestServerPortFile.delete()
            if (quicTestServerPidFile.exists()) {
                val pid = quicTestServerPidFile.readText().trim()
                ProcessBuilder("kill", pid).start().waitFor()
                quicTestServerPidFile.delete()
                logger.lifecycle("Stopped QUIC test server (PID $pid)")
            }
        }
    }

    // --- QUIC echo fat-jar for the test-harness Docker container ---
    // Produces a single self-contained jar (Main-Class = QuicEchoTestServerKt)
    // that wraps every JVM test runtime dep + the compiled test classes + the
    // host quiche JNI natives, then copies it to test-harness/quic-echo/quic-echo.jar
    // so the Dockerfile's COPY picks it up.
    //
    // The harness orchestrator wires this as a `dependsOn` of `harnessUp`
    // (see root build.gradle.kts) so `docker compose up` always sees a fresh
    // jar that matches the current source.
    //
    // Why a fat jar and not a thin jar + Gradle classpath script: Docker can
    // run a single `java -jar` with zero host knowledge; the alternative
    // (mounting Gradle's classpath cache into the container) would couple
    // the image to the build environment.
    tasks.register<Jar>("quicEchoJar") {
        group = "build"
        description =
            "Build a runnable fat jar of QuicEchoTestServer for test-harness/quic-echo. " +
            "Output: test-harness/quic-echo/quic-echo.jar"
        dependsOn("compileTestKotlinJvm", "jvmTestProcessResources", "prepareQuicheNativeLib", "stageQuicheNativeResources")
        // This jar is the interop endpoint, the walk server and the device-probe peer: tools that read qlog. It runs the
        // DIAGNOSTIC library (libquiche_diag, the production source built with qlog), never the shipped one: the diagnostic
        // `QuicheNativeNames` class is laid down first (duplicates keep the first) and the shipped quiche natives are left
        // out, so the jar cannot fall back to a library with no qlog. It is never published.
        // Windows has no diagnostic library (:quic-quiche-diag is JVM hosts macOS and Linux): a jar built there keeps the
        // shipped names and the shipped quiche_jni.dll CI staged (the abort-reporter variant), since the diagnostic names
        // class would point the loader at a quiche_diag_jni.dll that does not exist (NativesMissing on every pair).
        val hasDiagnosticNatives = isMacOS || isLinux
        if (hasDiagnosticNatives) {
            dependsOn(":quic-quiche-diag:stageQuicheDiagNatives", ":quic-quiche-diag:compileImageKotlin")
            from(project(":quic-quiche-diag").layout.buildDirectory.dir("classes/kotlin/image"))
            from(project(":quic-quiche-diag").layout.buildDirectory.dir("generated-native-resources/image"))
        }

        archiveBaseName.set("quic-echo")
        archiveVersion.set("")
        destinationDirectory.set(rootProject.projectDir.resolve("test-harness/quic-echo"))

        manifest {
            attributes(
                "Main-Class" to "com.ditchoom.quic.quiche.QuicEchoTestServerKt",
                "Multi-Release" to "true",
            )
        }

        // Bundle every dep: kotlin stdlib, kotlinx-coroutines, ditchoom-buffer,
        // the quic jvmMain + commonJvmMain + commonMain classes, plus
        // the compiled jvmTest classes (where QuicEchoTestServer lives). Then
        // overlay the staged quiche natives (META-INF/native/<os>-<arch>/).
        val jvm = kotlin.jvm()
        val testCompilation = jvm.compilations["test"]
        val mainCompilation = jvm.compilations["main"]
        val java21Compilation = jvm.compilations["java21"]

        from(testCompilation.output.allOutputs)
        from(mainCompilation.output.allOutputs)
        // Multi-release: ship the JDK-21 FFM bindings under META-INF/versions/21
        into("META-INF/versions/21") {
            from(java21Compilation.output.allOutputs)
        }
        // The staged-natives task drops files under stagedNativeResourcesDir
        // already prefixed with META-INF/native/<os>-<arch>/, so a plain `from`
        // preserves that layout inside the jar.
        from(stagedNativeResourcesDir) {
            if (hasDiagnosticNatives) exclude("**/libquiche.*", "**/libquiche_jni.*", "**/quiche_jni.dll")
        }
        // The commit this jar was built from, read by QuicEchoTestServer for its START line.
        from(generateBuildStamp.map { buildStampDir.get().dir("resources") })

        // Unpack every dep jar so the resulting fat jar is `java -jar`-able.
        // Duplicate META-INF entries (manifests, signatures, services) would
        // otherwise break the jar; EXCLUDE picks the first occurrence.
        // Netty is on the test classpath only as the foreign server of CoreNettyServerMoveTests; the
        // echo server never uses it, so it stays out of this jar and the interop jar built from it.
        from({
            testCompilation.runtimeDependencyFiles.files
                .filter { it.isFile && it.name.endsWith(".jar") && !it.name.startsWith("netty-") }
                .map { zipTree(it) }
        })

        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        // Drop signing metadata from upstream jars — fat-jar invalidates signatures.
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST", "module-info.class")

        // Side effect: also stage the self-signed cert/key alongside the jar so
        // the Dockerfile's COPY picks them up. Kept next to the jar so the
        // Dockerfile context is a single, self-contained directory.
        doLast {
            val certDir = projectDir.resolve("testcerts")
            val outDir = rootProject.projectDir.resolve("test-harness/quic-echo/testcerts")
            outDir.mkdirs()
            certDir.resolve("cert.crt").copyTo(outDir.resolve("cert.crt"), overwrite = true)
            certDir.resolve("cert.key").copyTo(outDir.resolve("cert.key"), overwrite = true)
        }
    }

    // --- quic-interop-runner endpoint (test-harness/quic-interop, .github/workflows/quic-interop.yaml) ---
    // The echo fat jar already carries every class and native the endpoint needs (QuicInteropEndpoint
    // lives in jvmTest beside QuicEchoTestServer), so this repackages it with the endpoint as Main-Class
    // rather than restating the fat-jar recipe.
    val quicEchoJar = tasks.named<Jar>("quicEchoJar")
    tasks.register<Jar>("quicInteropJar") {
        group = "build"
        description =
            "Runnable jar of QuicInteropEndpoint for the quic-interop-runner image. Output: test-harness/quic-interop/quic-interop.jar"
        dependsOn(quicEchoJar)
        archiveBaseName.set("quic-interop")
        archiveVersion.set("")
        destinationDirectory.set(rootProject.projectDir.resolve("test-harness/quic-interop"))
        manifest {
            attributes(
                "Main-Class" to "com.ditchoom.quic.quiche.QuicInteropEndpointKt",
                "Multi-Release" to "true",
            )
        }
        from(quicEchoJar.flatMap { it.archiveFile }.map { zipTree(it) }) { exclude("META-INF/MANIFEST.MF") }
    }

    // --- Network control server for migration tests ---
    val netCtrlPidFile =
        layout.buildDirectory
            .file("network-control-server.pid")
            .get()
            .asFile

    val netCtrlPortFile =
        layout.buildDirectory
            .file("network-control-server.port")
            .get()
            .asFile

    tasks.register("startNetworkControlServer") {
        group = "verification"
        description = "Start the network control server on an OS-assigned port for migration tests"
        dependsOn("compileTestKotlinJvm", "jvmTestProcessResources")

        doLast {
            if (netCtrlPidFile.exists()) {
                val oldPid = netCtrlPidFile.readText().trim()
                ProcessBuilder("kill", oldPid).start().waitFor()
                netCtrlPidFile.delete()
            }

            val testClasspath =
                kotlin
                    .jvm()
                    .compilations["test"]
                    .runtimeDependencyFiles.files +
                    kotlin
                        .jvm()
                        .compilations["test"]
                        .output.allOutputs.files +
                    kotlin
                        .jvm()
                        .compilations["main"]
                        .output.allOutputs.files +
                    kotlin
                        .jvm()
                        .compilations["java21"]
                        .output.allOutputs.files

            val classpathStr = testClasspath.joinToString(File.pathSeparator)
            val javaExec =
                org.gradle.internal.jvm.Jvm
                    .current()
                    .javaExecutable.absolutePath

            val process =
                ProcessBuilder(
                    javaExec,
                    "--enable-native-access=ALL-UNNAMED",
                    "--add-opens",
                    "java.base/java.nio=ALL-UNNAMED",
                    "-cp",
                    classpathStr,
                    "com.ditchoom.quic.quiche.netctrl.NetworkControlServerKt",
                    // 0 → OS-assigned; the bound port is parsed off the READY line below.
                    "0",
                    // The server runs `adb shell su 0 …` itself and re-establishes its own reverse
                    // mapping after airplane mode, so it needs the same device pin this build uses —
                    // it is a separate process and cannot see a Gradle property.
                    "--serial=${androidSerial ?: ""}",
                ).redirectErrorStream(true)
                    .start()

            netCtrlPidFile.parentFile.mkdirs()
            netCtrlPidFile.writeText(process.pid().toString())

            val reader = process.inputStream.bufferedReader()
            val deadline = System.currentTimeMillis() + 30_000
            var boundPort = -1
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    logger.lifecycle("[net-ctrl] $line")
                    if (line.contains("READY")) {
                        boundPort =
                            Regex("port=(\\d+)")
                                .find(line)
                                ?.groupValues
                                ?.get(1)
                                ?.toIntOrNull()
                                ?: throw GradleException("Network control server READY line had no parsable port: $line")
                        break
                    }
                }
                if (!process.isAlive) break
                Thread.sleep(100)
            }
            if (!process.isAlive) throw GradleException("Network control server failed to start")
            if (boundPort <= 0) throw GradleException("Network control server never reported a bound port")

            netCtrlPortFile.writeText(boundPort.toString())

            // TCP, so `adb reverse` genuinely applies here — this is the one harness channel it can
            // carry, and it works identically on an emulator and on a physical device. Same number on
            // both sides keeps one value to reason about; it is discovered, not chosen.
            ProcessBuilder(adbCommand("reverse", "tcp:$boundPort", "tcp:$boundPort"))
                .redirectErrorStream(true)
                .start()
                .waitFor()

            logger.lifecycle("Network control server running (PID ${process.pid()}) on port $boundPort, adb reverse configured")
        }
    }

    tasks.register("stopNetworkControlServer") {
        group = "verification"
        description = "Stop the network control server"
        doLast {
            if (netCtrlPortFile.exists()) {
                val p = netCtrlPortFile.readText().trim()
                ProcessBuilder(adbCommand("reverse", "--remove", "tcp:$p"))
                    .redirectErrorStream(true)
                    .start()
                    .waitFor()
                netCtrlPortFile.delete()
            }
            if (netCtrlPidFile.exists()) {
                val pid = netCtrlPidFile.readText().trim()
                ProcessBuilder("kill", pid).start().waitFor()
                netCtrlPidFile.delete()
                logger.lifecycle("Stopped network control server (PID $pid)")
            }
        }
    }

    tasks.register("androidQuicIntegrationTest") {
        group = "verification"
        description = "Build native libs, start servers, run Android instrumented tests, stop servers"
        // The Android ABI shims are what the instrumented tests load; the host natives are what the
        // servers this task starts need. Only the first set was wired, so the task could not
        // bootstrap on a clean machine — it failed inside startQuicTestServer before reaching Android.
        if (androidJniTasks.isNotEmpty()) dependsOn("buildAndroidNativeLibs")
        dependsOn("startQuicTestServer", "startNetworkControlServer")
        finalizedBy("stopQuicTestServer", "stopNetworkControlServer")
        doLast {
            // The instrumented tests live in THIS module. The task previously ran
            // `:quic-quiche:connectedDebugAndroidTest`, and :quic-quiche has no androidInstrumentedTest
            // source set at all — so it reported success having executed zero instrumented tests, the
            // exact green-but-ran-nothing shape this repo already guards against elsewhere.
            val quicPort = quicTestServerPortFile.takeIf { it.exists() }?.readText()?.trim()
            val ctrlPort = netCtrlPortFile.takeIf { it.exists() }?.readText()?.trim()
            require(!quicPort.isNullOrEmpty() && !ctrlPort.isNullOrEmpty()) {
                "server ports were not recorded — startQuicTestServer/startNetworkControlServer must run first"
            }

            val emulator = deviceIsEmulator()
            val deviceKind = if (emulator) "emulator" else "physical-device"

            // An explicit override for hosts where detection cannot win (many interfaces, an
            // asymmetric route, a device on a different segment reached through a router). It skips
            // detection — it does NOT skip the probe, because an address nobody verified is the same
            // guess whether a human or a heuristic wrote it down.
            val overrideHost =
                (project.findProperty("androidHarnessHost") as String?)?.takeIf { it.isNotBlank() }
                    ?: System.getenv("SOCKET_ANDROID_HARNESS_HOST")?.takeIf { it.isNotBlank() }

            val candidates =
                when {
                    overrideHost != null -> listOf(overrideHost)
                    // The emulator's built-in alias for the host's loopback. This is the one address
                    // that is a property of the emulator rather than of this machine's network.
                    emulator -> listOf("10.0.2.2")
                    else -> hostIpv4Candidates(deviceIpv4Addresses())
                }
            logger.lifecycle("Android harness: device=${androidSerial ?: "<unpinned>"} kind=$deviceKind candidates=$candidates")

            val reachable = candidates.firstOrNull { probeUdpRoundTrip(it) }
            if (reachable == null) {
                logger.lifecycle(
                    "Android harness: NO host address round-tripped UDP from this $deviceKind " +
                        "(tried ${candidates.ifEmpty { listOf("<no non-loopback IPv4 interface>") }}). " +
                        "The quic-echo suites will record a typed skip naming the address tried; pass " +
                        "-PandroidHarnessHost=<addr> if this host's reachable address cannot be detected.",
                )
            } else {
                logger.lifecycle("Android harness: quic-echo reachable at $reachable:$quicPort (UDP round-trip verified)")
            }

            // Carry every discovered fact to the device. Instrumentation arguments are the mechanism
            // that lets the device side learn things it cannot otherwise know — an OS-assigned port,
            // and now also which host ADDRESS this particular device can reach that port on, which
            // differs by transport and by device kind and was previously hardcoded to the emulator's.
            val args =
                mutableListOf(
                    "${rootProject.projectDir}/gradlew",
                    ":quic-quiche:connectedDebugAndroidTest",
                    "-PandroidSerial=${androidSerial ?: ""}",
                    "-Pandroid.testInstrumentationRunnerArguments.deviceKind=$deviceKind",
                    // adb reverse is TCP-only, which is precisely why the control channel gets the
                    // device's own loopback and the UDP harness above cannot.
                    "-Pandroid.testInstrumentationRunnerArguments.netCtrlHost=127.0.0.1",
                    "-Pandroid.testInstrumentationRunnerArguments.netCtrlPort=$ctrlPort",
                )
            val chosenHost = reachable ?: candidates.firstOrNull()
            if (chosenHost != null) {
                args += "-Pandroid.testInstrumentationRunnerArguments.quicEchoHost=$chosenHost"
                args += "-Pandroid.testInstrumentationRunnerArguments.quicEchoPort=$quicPort"
                args +=
                    "-Pandroid.testInstrumentationRunnerArguments.quicEchoProbe=" +
                    (if (reachable != null) "round-tripped" else "no-route")
            }
            // An instrumented test process is forked from zygote, so it inherits the DEVICE's
            // environment: SOCKET_REQUIRE_ALL_TESTS set beside this build never reached it, which is
            // why the skip gate was inert on Android. Forward it as an argument, the one channel that
            // does cross. (testkit's androidMain testkitEnv reads it back under this name.)
            val requireAllTests =
                (project.findProperty("requireAllTests") as String?)?.takeIf { it.isNotBlank() }
                    ?: System.getenv("SOCKET_REQUIRE_ALL_TESTS")?.takeIf { it.isNotBlank() }
            if (requireAllTests != null) {
                args += "-Pandroid.testInstrumentationRunnerArguments.SOCKET_REQUIRE_ALL_TESTS=$requireAllTests"
            }

            val builder =
                ProcessBuilder(args)
                    .directory(rootProject.projectDir)
                    .inheritIO()
            // Belt and braces with -PandroidSerial: AGP picks the connected device from
            // ANDROID_SERIAL, and this nested build is a fresh process whose environment we control.
            if (androidSerial != null) builder.environment()["ANDROID_SERIAL"] = androidSerial
            val result = builder.start().waitFor()
            if (result != 0) throw GradleException("Android instrumented tests failed")
        }
    }
}

// --- Mozilla CA roots codegen (iOS verifyPeer=true system trust) ---
// iOS (unlike macOS) ships no filesystem CA store, and quiche/BoringSSL's compiled-in default verify
// paths resolve nothing there, so verifyPeer=true fails every public-CA handshake. Embed the
// curl.se-maintained Mozilla NSS root bundle (vendored at mozilla-ca/cacert.pem, integrity-checked
// against its published sha256) into the Apple klib as a generated Kotlin constant;
// WithQuicConnection.apple loads it as the anchor set on the iOS family. macOS keeps using its system
// store (BoringSSL defaults). Refresh: replace mozilla-ca/cacert.pem (+ .sha256) and rebuild — the
// task fails if the bundle has fewer than 100 certs (a truncated/garbage download). DO NOT EDIT the
// generated MozillaCaRoots.kt; it lives in build/ and is regenerated from the vendored PEM.
val mozillaCaPemFile = projectDir.resolve("mozilla-ca/cacert.pem")
val mozillaCaGeneratedDir = layout.buildDirectory.dir("generated/mozilla-ca/quicheAppleMain")
val generateMozillaCaRoots =
    tasks.register("generateMozillaCaRoots") {
        group = "build"
        description = "Generate MozillaCaRoots.kt (embedded CA bundle) from mozilla-ca/cacert.pem"
        inputs.file(mozillaCaPemFile)
        outputs.dir(mozillaCaGeneratedDir)
        doLast {
            val blocks =
                Regex(
                    "-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----",
                    RegexOption.DOT_MATCHES_ALL,
                ).findAll(mozillaCaPemFile.readText())
                    .map { it.value.trim() }
                    .toList()
            require(blocks.size >= 100) {
                "mozilla-ca/cacert.pem has only ${blocks.size} certificate blocks (expected >=100); " +
                    "the bundle looks truncated or corrupt."
            }
            val pkgDir =
                mozillaCaGeneratedDir
                    .get()
                    .asFile
                    .resolve("com/ditchoom/quic/quiche")
            pkgDir.mkdirs()
            pkgDir.resolve("MozillaCaRoots.kt").writeText(
                buildString {
                    append("// GENERATED by :quic-quiche:generateMozillaCaRoots — DO NOT EDIT.\n")
                    append("// Source: mozilla-ca/cacert.pem (Mozilla NSS roots via curl.se caextract), ")
                    append("${blocks.size} certificates.\n")
                    append("@file:Suppress(\"ktlint\")\n\n")
                    append("package com.ditchoom.quic.quiche\n\n")
                    append("/** PEM bundle of the Mozilla root CAs, embedded for iOS verifyPeer=true trust. */\n")
                    append("internal val MOZILLA_CA_ROOTS_PEM: String =\n")
                    append("    listOf(\n")
                    // Each cert is its own triple-quoted literal: the PEM body is base64 + dashes +
                    // newlines only (no `"""`, `$`, or `\`), so raw strings embed it without escaping.
                    for (b in blocks) {
                        append("        \"\"\"").append(b).append("\"\"\",\n")
                    }
                    append("    ).joinToString(\"\\n\")\n")
                },
            )
        }
    }

// --- Third-party notices of the native code inside this module's artifacts ---
// libquiche (quiche, BoringSSL, the Rust crates) is in the aar's libquiche.so and in the klibs' libquiche.a, and the Apple klibs embed the
// Mozilla CA bundle. Their licences ask for the notice to travel with the binary: it ships as META-INF/third-party/quic-quiche/<file> in the jvm jar and
// the aar, and in the klibs as the klib resources (the same META-INF/third-party/quic-quiche path). The text is THIRD_PARTY_NOTICES/<file>; the
// natives' own jars (quic-quiche-natives-<host>) carry the same files.
val thirdPartyNoticesDir = layout.buildDirectory.dir("generated/third-party-notices")
val syncThirdPartyNotices by tasks.registering(Sync::class) {
    from(rootProject.file("THIRD_PARTY_NOTICES")) {
        include("quiche.md", "boringssl.md", "quiche-rust-crates.md", "mozilla-ca.md")
        into("META-INF/third-party/quic-quiche")
    }
    into(thirdPartyNoticesDir)
}
val thirdPartyNoticeFiles = files(thirdPartyNoticesDir).builtBy(syncThirdPartyNotices)
// AGP's source set does not carry a file collection's task dependency, nor accept a Provider: the tasks that read Java resources wait for it.
tasks.configureEach { if (name.contains("JavaRes")) dependsOn(syncThirdPartyNotices) }

// A klib has no place for loose files (see GenerateThirdPartyNoticeHolder), so the klibs carry the same text as `ThirdPartyNotices.TEXTS`.
val thirdPartyNoticeHolderDir = layout.buildDirectory.dir("generated/third-party-notice-holder/quicheNativeMain")
val generateThirdPartyNoticeHolder by tasks.registering(com.ditchoom.conventions.GenerateThirdPartyNoticeHolder::class) {
    notices.from(
        rootProject.fileTree("THIRD_PARTY_NOTICES") {
            include("quiche.md", "boringssl.md", "quiche-rust-crates.md", "mozilla-ca.md")
        },
    )
    artifactId.set("quic-quiche")
    packageName.set("com.ditchoom.quic.quiche")
    about.set("The licences of the native code inside this klib (libquiche.a: quiche, BoringSSL, the Rust crates; the Mozilla CA bundle).")
    outputDir.set(thirdPartyNoticeHolderDir)
}

// --- QuicHarnessConfig codegen ---
// quic's quicheTest is a separate source set from the root project's
// commonTest (so the root's generated HarnessConfig isn't visible here).
// Mirror just the values we need by reading the root's harness.env, then
// emitting a tiny `QuicHarnessConfig` object into a generated quicheTest
// source dir. Single source of truth stays at test-harness/harness.env.
val quicHarnessEnvFile = rootProject.projectDir.resolve("test-harness/harness.env")
val quicHarnessGeneratedDir = layout.buildDirectory.dir("generated/harness/quicheTest")
val generateQuicHarnessConfig =
    tasks.register("generateQuicHarnessConfig") {
        group = "verification"
        description = "Generate QuicHarnessConfig.kt from test-harness/harness.env"
        inputs.file(quicHarnessEnvFile)
        outputs.dir(quicHarnessGeneratedDir)
        doLast {
            val env =
                quicHarnessEnvFile
                    .readLines()
                    .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
                    .associate { line ->
                        val i = line.indexOf('=')
                        require(i > 0) { "Malformed harness.env line: '$line'" }
                        line.substring(0, i).trim() to line.substring(i + 1).trim()
                    }
            val host = env["HARNESS_HOST"] ?: error("Missing HARNESS_HOST in $quicHarnessEnvFile")
            // QUIC_ECHO_PORT may be commented out until the orchestrator merges the
            // Phase-4 env snippet — fall back to 14433 (the value from the spec) so
            // the codegen doesn't fail standalone. Tests use isHarnessAvailable() to
            // skip if the harness isn't actually up.
            val port = env["QUIC_ECHO_PORT"] ?: "14433"
            val pkgDir =
                quicHarnessGeneratedDir
                    .get()
                    .asFile
                    .resolve("com/ditchoom/quic/quiche/harness")
            pkgDir.mkdirs()
            pkgDir.resolve("QuicHarnessConfig.kt").writeText(
                buildString {
                    append("// Generated from test-harness/harness.env — DO NOT EDIT.\n")
                    append("@file:Suppress(\"ktlint:standard:property-naming\")\n\n")
                    append("package com.ditchoom.quic.quiche.harness\n\n")
                    append("import com.ditchoom.testsuite.quic.readHarnessCaCertPem\n\n")
                    append("/**\n")
                    append(" * QUIC echo endpoint exposed by the local docker-compose harness.\n")
                    append(" * Single source of truth: edit test-harness/harness.env and re-run\n")
                    append(" * `:quic-quiche:generateQuicHarnessConfig` (auto-fired by every test task).\n")
                    append(" */\n")
                    append("internal object QuicHarnessConfig {\n")
                    append("    const val host: String = \"$host\"\n")
                    append("    const val quicEchoPort: Int = $port\n")
                    append("    /** ALPN advertised by the harness QUIC echo server (QuicEchoTestServer). */\n")
                    append("    const val alpn: String = \"test\"\n")
                    append("    /**\n")
                    append("     * Harness CA in PEM, read when a test asks, for pinning as a trust anchor where the platform's\n")
                    append("     * default trust rejects the private CA (Apple QUIC - issue #81). Null when the cert matrix\n")
                    append("     * hasn't been generated (test-harness/tls/gen-certs.sh) or the file is not readable here.\n")
                    append("     * Found by walking up from the working directory, not through an absolute path: that path was a\n")
                    append("     * compile input, so a checkout elsewhere (another runner, another OS) could not reuse the build cache.\n")
                    append("     */\n")
                    append("    val caCertPem: String? get() =\n")
                    append("        (0..4).firstNotNullOfOrNull { up ->\n")
                    append("            readHarnessCaCertPem(\"../\".repeat(up) + \"test-harness/tls/certs/ca.crt\")\n")
                    append("        }\n")
                    append("}\n")
                },
            )
        }
    }

kotlin {
    jvmToolchain(25)

    // QuicConnection.connect and QuicListener.bind answer an Outcome a caller must read (QuicConnect.kt is @MustUseReturnValues).
    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

    androidTarget {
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
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // Java 21 compilation for FFM (Foreign Function & Memory) quiche bindings
        compilations.create("java21") {
            compilerOptions.configure {
                jvmTarget.set(JvmTarget.JVM_21)
                // The FFM backend is part of this module, so it may see main's `internal` declarations —
                // which is what keeps the clock pins out of the public API. A friend path, not associateWith: that would depend on the jvm jar, which
                // packs this compilation's own output (the multi-release jar) — a task cycle.
            }
            // The friend paths go through the task's own property, not freeCompilerArgs: an argument is a build-cache
            // input, and these are absolute paths, so a checkout elsewhere (another runner, another OS) never matched.
            compileTaskProvider.configure {
                (this as org.jetbrains.kotlin.gradle.tasks.KotlinCompile).friendPaths.from(
                    this@jvm
                        .compilations
                        .getByName("main")
                        .output
                        .classesDirs,
                )
            }
            defaultSourceSet {
                kotlin.srcDir("src/jvm21Main/kotlin")
                dependencies {
                    implementation(
                        this@jvm
                            .compilations
                            .getByName("main")
                            .output
                            .classesDirs,
                    )
                    // This compilation inherits main's output, not its dependencies: the public types main's API names.
                    implementation(project(":quic"))
                    implementation(project(":network-monitor"))
                    implementation(project(":transport-network"))
                    implementation(project(":trace"))
                    implementation(project(":"))
                    implementation(project(":udp"))
                    implementation(project(":udp-natives"))
                    // The FFM binding of libditchoom_qnet: the multi-release tier of :udp-natives, which a Kotlin compile of a jar
                    // does not read.
                    implementation(udpNativesJava21Classes)
                    implementation(libs.kotlinx.coroutines.core)
                }
            }
        }
    }

    // The native stack (`qnet`) on Kotlin/Native: its binding (src/qnetMain) on every Kotlin/Native target: the core's loops wait in its
    // poller, and servers use its sockets. The C is compiled once, into :udp's Qnet cinterop klib (com.ditchoom.udp.qnet), which this
    // module imports through its :udp dependency; a klib of its own would put a second copy of the same C symbols into every binary.
    // On iOS qnet is compiled without Darwin's batched calls (TARGET_OS_IPHONE: not in the public SDK, so not even looked up), and a
    // client's datagrams ride Network.framework.
    val configureQNet: org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget.() -> Unit = {
        compilations["main"].defaultSourceSet.kotlin.srcDir("src/qnetMain/kotlin")
        compilations["test"].defaultSourceSet.kotlin.srcDir("src/qnetTest/kotlin")
    }

    if (linuxTargets) {
        // Embed libquiche.a into the Quiche cinterop klib so a downstream K/N consumer that links the
        // published klib gets the archive (Gap A's fix), exactly like the base :socket: module's
        // generateLinuxSocketsDef embeds libssl/libcrypto/liburing. We REPLACE the base def's
        // `linkerOpts.linux` line (rather than append a duplicate key) with libraryPaths/staticLibraries
        // + the linker flags the consumer's final link needs: -lstdc++ for quiche's BoringSSL C++ TUs;
        // --allow-multiple-definition + --unresolved-symbols=ignore-in-object-files to tolerate overlap
        // with / deferral to the base :socket: module's BoringSSL archives (the linux libquiche.a links
        // against EXTERNAL BoringSSL, contributed transitively by that module's cinterop). Both flags
        // already ride every linux K/N link via that base manifest; carrying them here keeps the Quiche
        // klib self-describing. The old repo-absolute `-L … --whole-archive -lquiche` in binaries.all
        // only reached the producer's own test binaries and never propagated to consumers (Gap A).
        val genLinuxQuicheDef: (java.io.File, java.io.File, String) -> TaskProvider<Task> = { quicheLibDir, generatedDef, taskSuffix ->
            val baseQuicheDef = file("src/nativeInterop/cinterop/Quiche.def")
            val quicheStatic = quicheLibDir.resolve("libquiche.a")
            tasks.register("generateQuicheEmbedDef$taskSuffix") {
                // Evaluating embedStatic at CONFIGURATION time was a clean-checkout bug: on a fresh tree
                // (and after a quiche version bump invalidates the archive cache) the .a doesn't exist yet,
                // embedStatic resolved false, the def dropped `staticLibraries.linux`, and the K/N link
                // SILENTLY succeeded (--unresolved-symbols=ignore-in-object-files) with quiche_* dangling →
                // runtime `symbol lookup error`. Fix: read existence in doLast + declare the archive as an
                // input so UP-TO-DATE regenerates once it appears. Ordering after the build (mustRunAfter,
                // applied at the call site — see below) is what makes the archive present by doLast time.
                inputs.file(baseQuicheDef)
                inputs.files(quicheStatic) // FileCollection tolerates absence; re-runs when the archive appears
                outputs.file(generatedDef)
                doLast {
                    val embedStatic = quicheStatic.exists()
                    val base = baseQuicheDef.readText()
                    val content =
                        if (embedStatic) {
                            base.replace(
                                "linkerOpts.linux = -lpthread -ldl -lm",
                                "libraryPaths.linux = ${quicheLibDir.absolutePath}\n" +
                                    "staticLibraries.linux = libquiche.a\n" +
                                    "linkerOpts.linux = -lpthread -ldl -lm -lstdc++ " +
                                    "--allow-multiple-definition --unresolved-symbols=ignore-in-object-files",
                            )
                        } else {
                            base
                        }
                    generatedDef.parentFile.mkdirs()
                    generatedDef.writeText(content)
                }
            }
        }
        linuxX64 {
            configureQNet()
            // An optimized test binary for the measurement tests: linuxX64MeasureTest (the non-gating measure-tests job).
            binaries { test(listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)) }
            testRuns.create("measure") {
                setExecutionSourceFrom(binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
                filter { measureTestClasses.forEach(::includeTestsMatching) }
            }
            val quicheLibDir = projectDir.resolve("libs/quiche/linux-x64/lib")
            val quicheStatic = quicheLibDir.resolve("libquiche.a")
            val generatedDef = projectDir.resolve("build/generated/cinterop/Quiche-linux-x64.def")
            val genDefTask = genLinuxQuicheDef(quicheLibDir, generatedDef, "LinuxX64")
            // Order the def-gen after the cargo build (NOT dependsOn): the def-gen is reachable from the
            // metadata cinterop-commonization graph that the host-arch-only JVM quicEchoJar also pulls, so a
            // dependsOn would force an arm64 cargo CROSS-compile there (E0463 on a runner without the rustup
            // target). mustRunAfter is a no-op unless the build is already scheduled — i.e. a real K/N compile.
            buildQuicheSharedLinuxX64?.let { bt -> genDefTask.configure { mustRunAfter(bt) } }
            // ── The real build dependency, and the one place it can safely live ────────────────────────
            // A K/Native COMPILATION of this Linux target is the only node in the graph specific to actually
            // building this target, so this is where "…and its libquiche.a must be current" belongs.
            // Measured task graphs on a linux-x64 host, `./gradlew :quic-quiche:<task> --dry-run`:
            //
            //   jvmTest                  → cinteropQuiche{LinuxX64,LinuxArm64} ARE present (commonizeCInterop
            //                              pulls every K/N cinterop) but NO compileKotlinLinuxArm64 is.
            //   quicEchoJar              → buildQuicheSharedLinuxX64 + buildJvmJniShimLinuxX64 only; the
            //                              arm64 JNI shim rides the `quicEchoAllArches` CI flag, not this.
            //   compileKotlinLinuxArm64  → cinteropQuicheLinuxArm64 and compileKotlinLinuxArm64, and — before
            //                              this line — NO buildQuicheSharedLinuxArm64 ANYWHERE.
            //
            // So a dependsOn on the CINTEROP would drag the aarch64 cargo CROSS-build into an ordinary
            // host-only `:jvmTest` (E0463 on a runner without the rustup target) — precisely the leak the
            // genLinuxQuicheDef comment above records, and why that one is `mustRunAfter`. Hanging it off the
            // compilations instead keeps the cross-build attached to the target that needs it, and nothing
            // else.
            //
            // Before this existed, `buildQuicheSharedLinuxArm64` was reachable from NOTHING a Linux build
            // runs: only `mustRunAfter` referenced it, and that is inert unless the task is already
            // scheduled. A working tree therefore carried a quiche 0.29.2 linux-arm64 libquiche.a (no
            // caller-clock export) plus a 0.28.0 libquiche_jni.so under a 0.29.3 project — see
            // quicheBinaryForeignVersion for what that costs (DitchOoM/socket#388). linuxX64 escaped only
            // because prepareQuicheNativeLib → the host-arch JNI shim happens to schedule
            // buildQuicheSharedLinuxX64; that is luck, not a declared dependency.
            buildQuicheSharedLinuxX64?.let { bt ->
                compilations.configureEach { compileTaskProvider.configure { dependsOn(bt) } }
            }
            compilations["main"].cinterops {
                create("Quiche") {
                    defFile(generatedDef)
                    includeDirs("libs/quiche/include")
                    tasks.named(interopProcessingTaskName) {
                        dependsOn(genDefTask)
                        // libquiche.a is COPIED INTO this klib (staticLibraries.linux + libraryPaths.linux in
                        // the generated def), so it is a real input. Without it a rebuilt archive leaves the
                        // def text byte-identical, the cinterop stays UP-TO-DATE, and the klib keeps serving
                        // the OLD archive out of its included/ directory. FileCollection tolerates absence,
                        // so a fresh tree still configures.
                        inputs.files(quicheStatic).withPropertyName("quicheStaticArchive")
                        // Ordering only — inert unless the build task is already scheduled, i.e. a real
                        // compile of this target (see above). Guarantees the klib embeds the FRESH archive
                        // rather than racing the cargo build that is about to overwrite it.
                        buildQuicheSharedLinuxX64?.let { mustRunAfter(it) }
                    }
                }
                // BoringSSL X.509 bindings for the W3C serverCertificateHashes cert-constraint parser
                // (PinnedLeafFields.linux.kt). Headers come from the base :socket: module's BoringSSL
                // build; the symbols are already linked into this binary via that module's cinterop
                // (staticLibraries.linux = libcrypto.a), so no extra linkerOpts are added here.
                create("BoringSslX509") {
                    defFile("src/nativeInterop/cinterop/BoringSslX509.def")
                    // Headers from the canonical bundle. The X509/EVP/EC symbols resolve at final link
                    // from the single :boringssl-canonical owner klib (transitive via project(":")).
                    includeDirs(
                        boringssl.boringsslDir("linuxX64").resolve("include").absolutePath,
                        "/usr/include",
                        "/usr/include/x86_64-linux-gnu",
                    )
                }
            }
        }
        linuxArm64 {
            configureQNet()
            val quicheLibDir = projectDir.resolve("libs/quiche/linux-arm64/lib")
            val quicheStatic = quicheLibDir.resolve("libquiche.a")
            val generatedDef = projectDir.resolve("build/generated/cinterop/Quiche-linux-arm64.def")
            val genDefTask = genLinuxQuicheDef(quicheLibDir, generatedDef, "LinuxArm64")
            // See linuxX64: mustRunAfter (not dependsOn) so the arm64 cross-build is never dragged into a
            // graph that doesn't actually compile the linuxArm64 K/N target.
            buildQuicheSharedLinuxArm64?.let { bt -> genDefTask.configure { mustRunAfter(bt) } }
            // ── The real build dependency, and the one place it can safely live ────────────────────────
            // See linuxX64 for the measured task graphs and the full reasoning. Short version: hanging this
            // off the CINTEROP would drag this aarch64 cargo CROSS-build into every host-only `:jvmTest`
            // (commonizeCInterop pulls cinteropQuicheLinuxArm64 there), while `mustRunAfter` alone left
            // buildQuicheSharedLinuxArm64 reachable from NOTHING — so linuxArm64 silently linked whatever
            // libquiche.a was on disk, measured here as quiche 0.29.2 under a 0.29.3 project
            // (DitchOoM/socket#388). The compilation is the one node specific to building this target.
            buildQuicheSharedLinuxArm64?.let { bt ->
                compilations.configureEach { compileTaskProvider.configure { dependsOn(bt) } }
            }
            compilations["main"].cinterops {
                create("Quiche") {
                    defFile(generatedDef)
                    includeDirs("libs/quiche/include")
                    tasks.named(interopProcessingTaskName) {
                        dependsOn(genDefTask)
                        // libquiche.a is COPIED INTO this klib (staticLibraries.linux + libraryPaths.linux in
                        // the generated def), so it is a real input. Without it a rebuilt archive leaves the
                        // def text byte-identical, the cinterop stays UP-TO-DATE, and the klib keeps serving
                        // the OLD archive out of its included/ directory. FileCollection tolerates absence,
                        // so a fresh tree still configures.
                        inputs.files(quicheStatic).withPropertyName("quicheStaticArchive")
                        // Ordering only — inert unless the build task is already scheduled, i.e. a real
                        // compile of this target (see above). Guarantees the klib embeds the FRESH archive
                        // rather than racing the cargo build that is about to overwrite it.
                        buildQuicheSharedLinuxArm64?.let { mustRunAfter(it) }
                    }
                }
                // See linuxX64: BoringSSL X.509 bindings for the cert-constraint parser. Symbols are
                // contributed transitively by the base :socket: module's arm64 cinterop.
                create("BoringSslX509") {
                    defFile("src/nativeInterop/cinterop/BoringSslX509.def")
                    // See linuxX64: headers from the canonical bundle; symbols from the owner klib.
                    includeDirs(
                        boringssl.boringsslDir("linuxArm64").resolve("include").absolutePath,
                        "/usr/aarch64-linux-gnu/include",
                        "/usr/include/aarch64-linux-gnu",
                    )
                }
            }
        }
    }

    // The Apple QUIC engine is Cloudflare quiche (K/N cinterop into a self-contained libquiche.a with
    // vendored BoringSSL). The client's UDP datagrams ride an NWConnection; the server binds a
    // dual-stack POSIX UDP socket. macOS .a comes from the shared cargo tasks; iOS .a from
    // createBuildQuicheAppleStaticTask.
    if (appleTargets) {
        // One configurator for every Apple target. Each target's self-contained libquiche.a (boring-crate
        // vendors BoringSSL into it) is EMBEDDED into the Quiche cinterop
        // klib via staticLibraries/libraryPaths def directives, so the published klib is self-contained:
        // a downstream K/N consumer that links it gets the archive (copied into the klib's included/)
        // and the Apple frameworks (carried in the def's linkerOpts, which K/N replays at the consumer's
        // final binary link) WITHOUT any repo-local path. This is Gap A's fix and mirrors the base
        // :socket: module's generateLinuxSocketsDef, which embeds libssl/libcrypto/liburing the same way.
        // The old repo-absolute `-force_load` lived only in binaries.all → it reached the producer's own
        // test binaries but never propagated to consumers (Gap A). ld64 demand-links the archive members
        // quiche references (force_load's pull-everything is not needed — validated by a full
        // real-handshake suite + a direct quiche_version() call on macosArm64, 0 undefined symbols).
        val configureQuicheApple: org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget.(String) -> Unit = { libSubdir ->
            val quicheLibDir = projectDir.resolve("libs/quiche/$libSubdir/lib")
            val quicheStatic = quicheLibDir.resolve("libquiche.a")
            // K/N def target suffix = the konan target name (underscores), e.g. macos-arm64 → macos_arm64,
            // ios-simulator-arm64 → ios_simulator_arm64. The embedding directives are per-target-keyed.
            val konanSuffix = libSubdir.replace('-', '_')
            val libCamel = libSubdir.split('-').joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }
            val baseQuicheDef = file("src/nativeInterop/cinterop/Quiche.def")
            val generatedQuicheDef = projectDir.resolve("build/generated/cinterop/Quiche-$libSubdir.def")
            // The cargo/static task that produces THIS target's libquiche.a. Reading the archive's
            // existence in doLast rather than at configuration time is the clean-checkout fix — see the
            // Linux genLinuxQuicheDef comment. On a fresh tree the archive doesn't exist at config time, so
            // the old `embedStatic = quicheStatic.exists()` gate resolved false and the def dropped
            // `staticLibraries`, producing a dangling K/N link.
            val buildTask: TaskProvider<Task>? =
                when (libSubdir) {
                    "macos-arm64" -> buildQuicheSharedMacosArm64
                    "ios-arm64" -> buildQuicheStaticIosArm64
                    "ios-simulator-arm64" -> buildQuicheStaticIosSimulatorArm64
                    else -> null
                }
            val genDefTask =
                tasks.register("generateQuicheEmbedDef$libCamel") {
                    // mustRunAfter, not dependsOn — see the Linux genLinuxQuicheDef comment: the def-gen must
                    // not pull the (cross-)build into graphs that don't compile this K/N target. The real
                    // build dependency hangs off this target's COMPILATIONS (below), which is the only place
                    // in the graph that is specific to actually compiling this target.
                    buildTask?.let { mustRunAfter(it) }
                    inputs.file(baseQuicheDef)
                    inputs.files(quicheStatic) // tolerates absence; re-runs when the archive appears
                    outputs.file(generatedQuicheDef)
                    doLast {
                        val embedStatic = quicheStatic.exists()
                        val embed =
                            if (embedStatic) {
                                // libraryPaths/staticLibraries copy libquiche.a INTO the klib; linkerOpts
                                // carry the frameworks Rust std + BoringSSL reference on Darwin (Security/
                                // CoreFoundation), libc++ for BoringSSL's C++ TUs, and Network/Foundation
                                // for the NWConnection-UDP datapath — all replayed at the consumer's link.
                                "\nlibraryPaths.$konanSuffix = ${quicheLibDir.absolutePath}\n" +
                                    "staticLibraries.$konanSuffix = libquiche.a\n" +
                                    "linkerOpts.$konanSuffix = -framework Security -framework CoreFoundation " +
                                    "-framework Network -framework Foundation -lc++\n"
                            } else {
                                ""
                            }
                        generatedQuicheDef.parentFile.mkdirs()
                        generatedQuicheDef.writeText(baseQuicheDef.readText() + embed)
                    }
                }
            // ── The real build dependency, and the one place it can safely live ────────────────────────
            // A K/Native COMPILATION of this Apple target is the only node in the graph that is specific
            // to actually building this target, so this is where "…and its libquiche.a must be current"
            // belongs. Measured task graphs, `./gradlew :quic-quiche:<task> --dry-run`:
            //
            //   jvmTest / quicEchoJar  → cinteropQuiche{IosArm64,IosSimulatorArm64} ARE
            //                            present (commonizeCInterop pulls every Apple cinterop), but NO
            //                            compileKotlin<AppleTarget> is.
            //   macosArm64Test         → compileKotlinMacosArm64 / compileTestKotlinMacosArm64 only.
            //
            // So a dependsOn on the CINTEROP would drag two iOS cargo cross-builds
            // into an ordinary host-only `:jvmTest` — precisely the leak the Linux genLinuxQuicheDef
            // comment records and the reason that one is `mustRunAfter`. Hanging it off the compilations
            // instead keeps the cross-build attached to the target that needs it and to nothing else.
            //
            // Before this existed, `buildQuicheStaticIosArm64` was reachable from NOTHING an Apple build
            // runs: only `mustRunAfter` referenced it, which is inert unless the task is already scheduled.
            // A working tree therefore carried three quiche 0.28.0 archives under a 0.29.3 project — see
            // quicheBinaryForeignVersion for what that costs (DitchOoM/socket#388).
            buildTask?.let { bt -> compilations.configureEach { compileTaskProvider.configure { dependsOn(bt) } } }
            compilations["main"].cinterops {
                create("Quiche") {
                    defFile(generatedQuicheDef)
                    includeDirs("libs/quiche/include")
                    tasks.named(interopProcessingTaskName) {
                        dependsOn(genDefTask)
                        // libquiche.a is COPIED INTO this klib (staticLibraries/libraryPaths above), so it
                        // is a real input — without it a rebuilt archive leaves the def text byte-identical,
                        // the cinterop stays UP-TO-DATE, and the klib keeps serving the OLD archive out of
                        // its included/ directory. Tolerates absence, so a fresh tree still configures.
                        inputs.files(quicheStatic).withPropertyName("quicheStaticArchive")
                        // Ordering only — inert unless buildTask is already scheduled, i.e. a real compile
                        // of this target (see above). Guarantees the klib embeds the FRESH archive rather
                        // than racing the cargo build that is about to overwrite it.
                        buildTask?.let { mustRunAfter(it) }
                    }
                }
                // SHA-256 for the W3C serverCertificateHashes leaf-cert pin. Binds BoringSSL's SHA256
                // now embedded in (not force-loaded from) the Quiche klib's libquiche.a — collision-free
                // on Apple since quiche's BoringSSL is the only crypto lib present. Inline C prototype, no
                // header (the Apple cinterop path resolved no system include). See BoringSslSha256.def.
                create("BoringSslSha256") {
                    defFile("src/nativeInterop/cinterop/BoringSslSha256.def")
                }
                // The Apple QUIC client's UDP datapath now rides :udp's NwUdp cinterop (Phase 6
                // cutover); quiche's own copy was deleted — keeping both linked one binary hit
                // "nw_udp_create: symbol multiply defined" (the C symbols are module-agnostic).
            }
        }
        macosArm64 {
            configureQuicheApple("macos-arm64")
            configureQNet()
            // An optimized (-opt) test binary for profiling the native data path: a debug K/N binary is not
            // representative. scripts/native-perf/ records it. (-g cannot combine with -opt; the dSYM still symbolicates.)
            binaries { test(listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)) }
            // The core's allocation gates (src/allocationGateTest) on that -opt binary, the code that ships:
            // macosArm64AllocationGateTest. Every other native test task leaves them out.
            testRuns.create("allocationGate") {
                setExecutionSourceFrom(binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
                filter { includeTestsMatching(allocationGateClass) }
            }
            // The measurement tests, on the same optimized binary: macosArm64MeasureTest (the non-gating measure-tests job).
            testRuns.create("measure") {
                setExecutionSourceFrom(binaries.getTest(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE))
                filter { measureTestClasses.forEach(::includeTestsMatching) }
            }
        }
        iosArm64 {
            configureQuicheApple("ios-arm64")
            configureQNet()
        }
        iosSimulatorArm64 {
            configureQuicheApple("ios-simulator-arm64")
            configureQNet()
        }
        // No engine: no Rust target for quiche is built here.
        tvosArm64()
        tvosSimulatorArm64()
        watchosDeviceArm64()
        watchosSimulatorArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        // @InternalQuicApi marks what the sibling modules use of this one; here it is used freely.
        all {
            languageSettings.optIn("com.ditchoom.quic.InternalQuicApi")
            // The read and send verbs every link shares, over this module's streams.
            languageSettings.optIn("com.ditchoom.transport.InternalSocketApi")
            // The owned-loop parts this module shares with the other transports (:io-loop).
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
            languageSettings.optIn("com.ditchoom.io.datagram.InternalLinkLoopApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            // The JVM and Android pieces :udp shares with this module (hostOsSockAddrLayout, jvmSendErrorOf, DatagramSocketPin).
            languageSettings.optIn("com.ditchoom.udp.InternalDatagramLoopApi")
            // The observer seam (Watch, ObserverLane) its connections tell their events through.
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            // The platform's entropy source (SystemEntropy), the one the library shares.
            languageSettings.optIn("com.ditchoom.sansio.InternalSansIoApi")
        }

        // The source sets, beside the default template's. The engine's, below the API's of every target:
        //
        //   commonMain ── quicheMain ─┬─ commonJvmMain ── jvmMain, androidMain
        //                             └─ quicheNativeMain ─┬─ linuxMain
        //                                                  └─ quicheAppleMain ── macosArm64Main, iosMain
        //   appleMain ── unsupportedAppleMain ── tvosMain, watchosMain
        //
        // and the same for the tests (quicheTest, quicheNativeTest, quicheAppleTest).
        commonMain.dependencies {
            // api: this is the engine of :quic; its API names the contract's types, and Quiche is a QuicEngine.
            api(project(":quic"))
            api(project(":"))
            // api: MigrationPolicy, QuicOptions and NetworkAtClose carry NetworkMonitor, NetworkState and NetworkId.
            api(project(":transport-network"))
            // TraceSink / TraceEvent live in the small :trace module (NOT :testkit, the
            // test/field-walk harness, which must never reach a production consumer's classpath).
            // QuicTraceCapture's public surface exposes TraceSink, so re-export it via api.
            api(project(":trace"))
            // api: the shared-port connect and serve take an AnyPeerDatagramChannel, and QuicError is a
            // DatagramCloseReason. The engine's UDP datapath is its UdpSocket; the API is @ExperimentalDatagramApi.
            api(project(":udp"))
            implementation(libs.kotlinx.coroutines.core)
            // secure(): buffers that wipe their whole backing on free, for the minted private key, the session ticket
            // key and the Linux P-256 scalar.
            implementation(libs.buffer.crypto)
        }
        val quicheMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                // The owned loop's shared parts: poller seam, port, inbox, deadlines (no native code, no quiche).
                implementation(project(":io-loop"))
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
            // The test/field-walk harness (fault vocabulary, skip reporting, trace fixtures, recordedTest). Test scope
            // only: production consumers never get it.
            implementation(project(":testkit"))
            // The conformance kit (ConformanceTable, Case, Ledger) the h3spec transport rows are written on.
            implementation(project(":sans-io-testkit"))
            // The io stream contracts (O2), which the quiche engine answers through QuicStreamContractTests.
            implementation(project(":io-testkit"))
            implementation(libs.kotlinx.coroutines.test)
        }
        val quicheTest by creating {
            dependsOn(commonTest.get())
            kotlin.srcDir(generateQuicHarnessConfig.map { quicHarnessGeneratedDir })
            // Every test in this module that can run on EVERY backend, including Android's JNI one.
            // Two kinds live here:
            //   * cross-backend suites that need this module's INTERNAL seams (QuicheBackedConnection,
            //     QuicheDriver.peerTransportParams) and therefore cannot live in :testsuite;
            //   * the driver-level suites and their test doubles (StubQuicheApi/StubUdpChannel/
            //     ManualDriverClock), which touch no socket and no native lib, so a device runs them
            //     exactly as a desktop JVM does (#390).
            // Shared with androidInstrumentedTest by srcDir because that source set deliberately does
            // not dependsOn quicheTest — see the note there. A file in quicheTest is a file Android
            // does not run, which is how 261 tests came to cover FFM/Apple/Linux and 64 to cover the
            // one backend we actually ship to users.
            kotlin.srcDir("src/sharedQuicheTestSuites/kotlin")
            dependencies {
                // Cross-backend conformance suites (abstract *TestSuite + harness). The Jvm*/Linux*
                // wrapper subclasses live in this module's per-platform test source sets; the shared
                // suites they extend live here.
                implementation(project(":testsuite"))
                // The migration/impairment sims hold a seeded RNG and their decision traces behind one
                // monitor. `kotlin.synchronized` is JVM-only, and these suites now compile for Apple and
                // Linux too, so the monitor comes from atomicfu — the multiplatform `SynchronizedObject`
                // (a real monitor on JVM, a pthread mutex on K/N). Test scope only; no production code
                // takes this dependency.
                implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
            }
        }
        if (appleTargets || linuxTargets) {
            create("quicheNativeMain") {
                dependsOn(quicheMain)
                dependsOn(nativeMain.get())
                kotlin.srcDir(generateThirdPartyNoticeHolder.map { thirdPartyNoticeHolderDir })
            }
            create("quicheNativeTest") {
                dependsOn(quicheTest)
                dependsOn(nativeTest.get())
                // The suites of src/coreTest (see jvmTest below), and the byte verbs' random model.
                kotlin.srcDir("src/coreTest/kotlin")
                kotlin.srcDir(scopedIoModel)
                // The core's allocation gates, counted by this source set's platformAllocationGate (the collector's heap
                // account), and the counting itself, shared with http3's gates: Rig and Spread, and each
                // platform's counter.
                kotlin.srcDir("src/allocationGateTest/kotlin")
                kotlin.srcDir("src/allocationCountTest/kotlin")
                kotlin.srcDir("src/allocationCountNativeTest/kotlin")
            }
        }
        val commonJvmMain by creating {
            dependsOn(quicheMain)
            // The JNI binding of libditchoom_qnet and its load; the library itself ships in udp-natives-<host>.
            dependencies { implementation(project(":udp-natives")) }
            // buffer-crypto is a dependency of commonMain (SecureBuffer). Its Android artifact declares
            // minSdk 28, the floor of this module. On Linux its klib depends on the same canonical
            // boringssl-canonical owner klib as this module, and its own cinterop declares no static
            // library, so one libcrypto.a reaches the link (SHA-256 for serverCertificateHashes still calls
            // that libcrypto directly; see Sha256.linux.kt).
        }
        jvmMain.get().dependsOn(commonJvmMain)
        androidMain.get().dependsOn(commonJvmMain)
        commonMain.get().resources.srcDir(thirdPartyNoticeFiles)
        // Apple targets register only when `appleTargets` (see the cinterop block above), so the
        // quicheAppleMain source set — and the embedded Mozilla-CA constant it consumes — exists only then.
        if (appleTargets) {
            val quicheAppleMain by creating {
                dependsOn(appleMain.get())
                dependsOn(getByName("quicheNativeMain"))
                kotlin.srcDir(generateMozillaCaRoots.map { mozillaCaGeneratedDir })
            }
            macosArm64Main.get().dependsOn(quicheAppleMain)
            iosMain.get().dependsOn(quicheAppleMain)
            val unsupportedAppleMain by creating { dependsOn(appleMain.get()) }
            tvosMain.get().dependsOn(unsupportedAppleMain)
            watchosMain.get().dependsOn(unsupportedAppleMain)
            val quicheAppleTest by creating {
                dependsOn(appleTest.get())
                dependsOn(getByName("quicheNativeTest"))
            }
            macosArm64Test.get().dependsOn(quicheAppleTest)
            iosTest.get().dependsOn(quicheAppleTest)
            // What names :udp's Apple engine (DarwinDatagramEngine) is compiled per target, not in quicheAppleMain: :udp adds its
            // appleNativeImpl to each leaf target, so its metadata has no such class, and a shared source set's metadata
            // compilation (compileQuicheAppleMainKotlinMetadata) could not resolve it. A leaf target sees all of :udp.
            for (leaf in listOf("macosArm64", "iosArm64", "iosSimulatorArm64")) {
                findByName("${leaf}Main")?.kotlin?.srcDir("src/appleEngineMain/kotlin")
                findByName("${leaf}Test")?.kotlin?.srcDir("src/appleEngineTest/kotlin")
            }
        }
        // Canonical BoringSSL owner klib on the Linux K/N link. The base :socket: module already exposes
        // it as `api` on its linuxMain (propagated transitively via commonMain's api(project(":"))), but
        // declaring it here too is belt-and-suspenders so THIS module's own linux final links (e.g. its
        // test binaries) definitely carry the single owner archive. quiche's external SSL_/EVP_ refs and
        // the BoringSslX509/Quiche cinterops resolve against it.
        if (linuxTargets) {
            linuxTest.get().dependsOn(getByName("quicheNativeTest"))
            val linuxMain by getting {
                dependsOn(getByName("quicheNativeMain"))
                dependencies {
                    api("com.ditchoom.boringssl:boringssl-canonical:$boringsslOwnerVersion")
                }
            }
        }
        androidMain.dependencies {
            // com.ditchoom:buffer-android:5.2.0 references kotlinx.atomicfu.AtomicFU at runtime but
            // doesn't declare the atomicfu dependency in its module metadata, so it isn't on a
            // consumer's runtime classpath — any Android app exercising the QUIC connect/StateFlow
            // path crashes with NoClassDefFoundError: kotlinx.atomicfu.AtomicFU. (JVM is unaffected:
            // coroutines/buffer JVM artifacts are atomicfu-transformed.) Provide the runtime atomicfu
            // so Android consumers — and the instrumented tests, which silently skipped on this for
            // ages via their connect-failure catch — actually work. Version matches coroutines 1.10.2.
            implementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
        }
        val commonJvmTest by creating {
            dependsOn(quicheTest)
            kotlin.srcDir("src/sharedJvmTestProtocol/kotlin")
        }
        jvmTest.get().dependsOn(commonJvmTest)
        // The core's suites that run on the JVM, on Android and on every Kotlin/Native target alike (src/coreTest), and the
        // run-to-completion suites that need nothing but kotlin.test and the JDK (src/coreDeviceTest). They open loopback
        // sockets and load quiche, so they are not in commonJvmTest, which Android's unit tests (on the host JVM, no native
        // library) compile. The JVM's tests and the device's (ART, through the root build's shared test tree) both depend on
        // this set: one source, no copy. Each platform's test source set supplies the few platform calls they make
        // (CorePlatform: quiche's binding, the server certificate, thread names, a thread of their own).
        val coreDeviceTest by creating {
            dependsOn(commonJvmTest)
            kotlin.srcDir("src/coreTest/kotlin")
            // The byte verbs' random model, which the root's tests run on TCP's reads.
            kotlin.srcDir(scopedIoModel)
        }
        jvmTest.get().dependsOn(coreDeviceTest)
        jvmTest.dependencies {
            // recordedTest / recordedBlocking dump every coroutine of a failed test through DebugProbes when it is on the classpath.
            implementation(libs.kotlinx.coroutines.debug)
            // A QUIC server this library did not write, for CoreNettyServerMoveTests. Test scope on
            // the JVM only: nothing published depends on Netty.
            val nettyVersion = providers.gradleProperty("nettyVersion").get()
            implementation("io.netty:netty-codec-classes-quic:$nettyVersion")
            implementation("io.netty:netty-handler:$nettyVersion")
            implementation("io.netty:netty-transport:$nettyVersion")
            for (classifier in listOf("osx-aarch_64", "osx-x86_64", "linux-x86_64", "linux-aarch_64", "windows-x86_64")) {
                runtimeOnly("io.netty:netty-codec-native-quic:$nettyVersion:$classifier")
            }
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        val androidInstrumentedTest by getting {
            // The device runs commonTest, quicheTest, commonJvmTest and coreDeviceTest as they are (the shared test tree of the
            // root build, and the two edges below): sharedJvmTestProtocol, the cross-backend suites of sharedQuicheTestSuites
            // (the #388 neighbour-field ABI guard and the #390 driver/stream/datagram suites among them, with the JNI binding
            // that no other lane exercises) and the core suites need no copy. Android is the JNI backend, and they run on it.
            dependsOn(coreDeviceTest)
            // PROBE_BUILD_STAMP, for DeviceHandoffProbe's START line.
            kotlin.srcDir(generateBuildStamp.map { buildStampDir.get().dir("kotlin") })
            kotlin.srcDir("src/allocationGateTest/kotlin")
            kotlin.srcDir("src/allocationCountTest/kotlin")
            kotlin.srcDir("src/allocationCountArtTest/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation("androidx.test:runner:1.7.0")
                implementation("androidx.test.ext:junit:1.3.0")
                implementation(project(":testkit")) // see quicheTest
                implementation(project(":sans-io-testkit")) // the conformance kit, see commonTest
                // Named here as well as through the shared test tree, so the device classpath does not depend on edge order.
                implementation(project(":testsuite"))
            }
        }
        androidUnitTest.dependsOn(commonJvmTest)
    }
}

// KSP codec processor — wired for JVM and Android test compilations only.
// Generates codecs for @ProtocolMessage types in commonJvmTest (NetCtrlProtocol).
dependencies {
    add("kspJvmTest", libs.buffer.codec.processor)
}
// Android KSP configurations are registered after evaluation
afterEvaluate {
    val kspConfigs = configurations.names.filter { it.startsWith("ksp") && it.contains("Android", ignoreCase = true) }
    kspConfigs.filter { it.contains("Test", ignoreCase = true) }.forEach { configName ->
        dependencies.add(
            configName,
            libs.buffer.codec.processor
                .get(),
        )
    }
}

// The Android unit tests run on the host JVM, which cannot load Android's libquiche. These connect, so they run
// in jvmTest only.
tasks.matching { it.name == "testDebugUnitTest" || it.name == "testReleaseUnitTest" }.configureEach {
    (this as Test).exclude(
        listOf("QuicIntegrationTests", "QuicHarnessIntegrationTests", "QuicPublicEndpointInteropTests")
            .map { "com/ditchoom/quic/quiche/$it.class" },
    )
}

// Enable FFM native access for JVM tests (quiche uses Panama on JDK 21+)
// --add-opens needed for JNI fallback path (direct ByteBuffer address access)
tasks.withType<Test> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
}

// Ensure the QUIC harness-config codegen runs before any test task — same
// pattern the root project uses for its HarnessConfig generator. Targets
// every AbstractTestTask (jvmTest, linuxX64Test, kotlinNodeTest, …).
tasks.withType<org.gradle.api.tasks.testing.AbstractTestTask>().configureEach {
    dependsOn(generateQuicHarnessConfig)
    // Per-test progress lines via a TestListener — these print at LIFECYCLE
    // level regardless of testLogging.events gating, which surfaces a hung test
    // immediately in a CI log (last "TEST START" line wins). Bounded volume
    // (one line per start + one per finish, regardless of test duration).
    // testLogging in the root build.gradle.kts only applies to root-project
    // test tasks; this subproject's :quic-quiche:jvmTest etc. need their own.
    addTestListener(
        object : org.gradle.api.tasks.testing.TestListener {
            override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) = Unit

            override fun afterSuite(
                suite: org.gradle.api.tasks.testing.TestDescriptor,
                result: org.gradle.api.tasks.testing.TestResult,
            ) = Unit

            override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) {
                logger.lifecycle("TEST START ${testDescriptor.className}.${testDescriptor.name}")
            }

            override fun afterTest(
                testDescriptor: org.gradle.api.tasks.testing.TestDescriptor,
                result: org.gradle.api.tasks.testing.TestResult,
            ) {
                val test = "${testDescriptor.className}.${testDescriptor.name}"
                logger.lifecycle("TEST ${result.resultType} $test (${result.endTime - result.startTime}ms)")
                // Gradle's console formatter walks an exception's cause chain but never its suppressed
                // exceptions; printStackTrace prints both. kotlinx-coroutines-test's
                // UncaughtExceptionsBeforeTest carries the leaker's stack only as a suppressed exception.
                if (result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE) {
                    result.exceptions.forEach { logger.lifecycle("TEST FAILURE $test threw:\n${it.stackTraceToString()}") }
                }
            }
        },
    )
    // Worker stderr is where an uncaught coroutine exception lands (UncaughtCoroutineReporter and the
    // JVM's final-resort handler both print there); Gradle forwards none of it unless asked.
    addTestOutputListener(
        org.gradle.api.tasks.testing.TestOutputListener { descriptor, event ->
            if (event.destination == org.gradle.api.tasks.testing.TestOutputEvent.Destination.StdErr) {
                logger.lifecycle("TEST STDERR ${descriptor.className}.${descriptor.name}: ${event.message.trimEnd()}")
            }
        },
    )
}
// Compilation tasks that index quicheTest sources also need the generated
// file present before they run; without this they fail to resolve
// QuicHarnessConfig references in QuicHarnessIntegrationTests.
tasks.matching { it.name.startsWith("compileTestKotlin") || it.name.contains("TestKotlin") }.configureEach {
    dependsOn(generateQuicHarnessConfig)
}

android {
    compileSdk = 37
    // The NDK AGP strips and packages the jniLibs with is the one the natives were built with.
    ndkVersion = androidNdkPin
    // AGP 9 + legacy-DSL opt-out: the `sourceSets[...]` Kotlin accessor casts to the
    // removed old API. Reach the source set via the new DSL interface instead.
    (this as com.android.build.api.dsl.LibraryExtension).sourceSets.getByName("main").apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
        jniLibs.srcDirs("src/androidMain/jniLibs")
        resources.srcDir(thirdPartyNoticeFiles)
        // The baseline profile this module's AAR ships (generated and split by benchmarks/android-app).
        baselineProfiles.srcDir("src/androidMain/baselineProfiles")
    }
    defaultConfig {
        minSdk = 28
        // Reports the test process's heap first; see HeapCheckedTestRunner in src/androidInstrumentedTest.
        testInstrumentationRunner = "com.ditchoom.quic.quiche.HeapCheckedTestRunner"
        // The allocation gates run alone, through androidAllocationGate, on a device they were pinned on; the measurement tests
        // run in the non-gating measure jobs only (run 49480255916: an emulator stalled 300 s in LoopTurnBudgetMeasureTests).
        testInstrumentationRunnerArguments["notClass"] = (listOf(allocationGateClass) + measureTestClasses).joinToString(",")
        // Shipped in the AAR as proguard.txt: keeps JniQuicheApi's by-name JNI binding intact in any app
        // that minifies, whether or not it uses AGP's default rules. Without it (and without AGP's
        // default file) R8 renames the class and every QUIC call fails with UnsatisfiedLinkError —
        // measured by :benchmark-android with -PbenchDefaultProguardFile=false.
        consumerProguardFiles("consumer-rules.pro")
    }
    namespace = "com.ditchoom.quic"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The Android unit-test JVM has android.jar's stubs, not a device; with default values they answer null, 0 or
    // nothing, the way :testsuite runs them. StubAndroidJarTests also loads the SDK's own android.jar, whose
    // stubs throw "Stub!", so the production code is held to both kinds of stub.
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

// The SDK's android.jar, for StubAndroidJarTests' second kind of stub.
val androidStubJar =
    androidComponents.sdkComponents.bootClasspath.map { jars ->
        jars.map { it.asFile }.first { it.name == "android.jar" }.absolutePath
    }
tasks
    .withType<Test>()
    .matching { it.name.matches(Regex("test\\w*UnitTest")) }
    .configureEach {
        jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dsocket.androidStubJar=${androidStubJar.get()}") })
    }

// Add Java 21 compilation output to test classpath so FFM tests can reference the bindings
kotlin
    .jvm()
    .compilations
    .getByName("test") {
        val java21Output =
            kotlin
                .jvm()
                .compilations["java21"]
                .output
                .classesDirs
        compileDependencyFiles += java21Output + udpNativesJava21Classes
        runtimeDependencyFiles += java21Output + udpNativesJava21Classes
    }

// Configure JVM JAR after evaluation (task created by KMP plugin).
// The jvmJar is code only: native libs ship in :quic-quiche-natives' artifacts, so
// consumers pull only the natives matching their host. The exclude() below
// strips natives that would otherwise get picked up from
// src/jvmMain/resources/META-INF/native/ (where CI's build-linux.yaml writes
// its JNI shims today — leaving them there for the jvmTest classpath).
afterEvaluate {
    tasks.named<Jar>("jvmJar") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        exclude("META-INF/native/**")
        // Multi-release JAR: JDK 21+ gets FFM quiche bindings
        manifest {
            attributes("Multi-Release" to "true")
        }
        into("META-INF/versions/21") {
            from(
                kotlin
                    .jvm()
                    .compilations["java21"]
                    .output
                    .allOutputs,
            )
        }
    }
}

// --- Publishing ---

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

// --- Self-signed `localhost` test identity, GENERATED at build time (issues #112 / #99) ---
// The QUIC CA-pinning tests (QuicServerTestSuite.pinnedCorrectCaAnchor.../pinnedWrongCaAnchor...)
// do a REAL TLS chain validation, and quiche/BoringSSL only accepts a self-signed cert as a pinned
// trust ANCHOR when it is CA:TRUE. Generated fresh (397-day, CA:TRUE, serverAuth EKU, SAN
// localhost+127.0.0.1), so no committed cert ever expires. We use `keytool` — it ships with the JDK
// the build already requires, so it's portable to the Windows jvmTest runner (unlike openssl, which
// isn't guaranteed there) — plus a pure-JVM PKCS#8 key export. keytool can only write a keystore,
// so the pair is minted into a throwaway PKCS12 file in the task's temporaryDir and exported to PEM.
//
// Written to every dir a consumer reads (each test source set has its own copy; all git-ignored):
//   testcerts/                        → Apple K/N + Linux (cwd-relative)
//   src/jvmTest/resources/certs/      → JVM (classpath, incl. the Windows runner)
//   src/androidInstrumentedTest/...   → Android instrumented tests (classpath)
val localhostCertDirs =
    listOf(
        projectDir.resolve("testcerts"),
        projectDir.resolve("src/jvmTest/resources/certs"),
        projectDir.resolve("src/androidInstrumentedTest/resources/certs"),
    )

/** A self-signed, CA:TRUE test identity the QUIC tests serve or trust: [stem].crt/.key, its subjectAltName list [san]. */
data class LocalhostIdentity(
    val stem: String,
    val san: String,
)

/** `localhost` is the identity the CA-pinning tests use; the other two pin what a server certificate is matched on. */
val localhostIdentities =
    listOf(
        LocalhostIdentity("localhost", "san=dns:localhost,ip:127.0.0.1"),
        // An address in the certificate: a client that connects to an IP address matches this and nothing else.
        LocalhostIdentity("ip-san", "san=ip:127.0.0.1,ip:0:0:0:0:0:0:0:1"),
        // A name and no address: a client that connects to an IP address must refuse it.
        LocalhostIdentity("dns-only", "san=dns:localhost"),
    )
val generateLocalhostCert =
    tasks.register("generateLocalhostCert") {
        group = "verification"
        description = "Generate the short-lived self-signed localhost cert+key the QUIC CA-pinning tests pin."
        outputs.files(
            localhostCertDirs.flatMap { dir ->
                localhostIdentities.flatMap { identity -> listOf("crt", "key").map { dir.resolve("${identity.stem}.$it") } }
            },
        )
        // No declared inputs: regenerate only when an output is missing (fresh/clean checkout),
        // otherwise stay up-to-date — so one dev session reuses a single cert and incremental
        // builds don't churn. CI starts clean, so CI always mints a fresh (never-expiring) cert.
        doLast {
            val javaHome = File(System.getProperty("java.home"))
            val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            val keytool = javaHome.resolve(if (isWindows) "bin/keytool.exe" else "bin/keytool").absolutePath

            fun keytool(vararg args: String): Process = ProcessBuilder(listOf(keytool) + args).redirectErrorStream(false).start()

            // ⚠️ Assembled from two halves instead of written as one literal, and it has to stay
            // that way. Dependabot's Gradle parser scans build scripts for `group:artifact:version`
            // string literals, and "bc:critical=ca:true" has exactly that shape — it read it as
            // group `bc`, artifact `critical=ca`, version `true`, tried to resolve it, and failed
            // the ENTIRE grouped update with:
            //
            //   | Dependency     | Error Type    | Error Details |
            //   | bc:critical=ca | unknown_error | null          |
            //
            // Every daily run from at least 2026-08-07 onward errored this way, so gradle-wrapper,
            // androidx.core and the publish plugin silently stopped being offered at all — no PR,
            // no alert, just a red "Dependabot Updates" job nobody reads because it is not a PR
            // check. The bare `keytool -ext` value is unchanged; only its spelling in Kotlin source
            // is.
            val basicConstraintsCaExt = "bc:critical=" + "ca:true"

            for (identity in localhostIdentities) {
                val tmpP12 = temporaryDir.resolve("${identity.stem}.p12")
                tmpP12.delete()

                val gen =
                    keytool(
                        "-genkeypair",
                        "-alias",
                        identity.stem,
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-sigalg",
                        "SHA256withRSA",
                        "-validity",
                        "397",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        identity.san,
                        "-ext",
                        "eku=serverAuth",
                        "-ext",
                        basicConstraintsCaExt,
                        "-keystore",
                        tmpP12.absolutePath,
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        "testpass",
                        "-keypass",
                        "testpass",
                    )
                val genErr = gen.errorStream.bufferedReader().readText()
                if (gen.waitFor() != 0) throw GradleException("keytool -genkeypair failed:\n$genErr")

                // Cert → PEM via keytool; private key → PKCS#8 PEM via the JDK KeyStore (no openssl).
                val exp =
                    keytool("-exportcert", "-rfc", "-alias", identity.stem, "-keystore", tmpP12.absolutePath, "-storepass", "testpass")
                val certPem = exp.inputStream.bufferedReader().readText()
                val expErr = exp.errorStream.bufferedReader().readText()
                if (exp.waitFor() != 0) throw GradleException("keytool -exportcert failed:\n$expErr")

                val ks = KeyStore.getInstance("PKCS12")
                tmpP12.inputStream().use { ks.load(it, "testpass".toCharArray()) }
                val key = ks.getKey(identity.stem, "testpass".toCharArray()) as PrivateKey
                val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)
                val keyPem = "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n"

                localhostCertDirs.forEach { dir ->
                    dir.mkdirs()
                    dir.resolve("${identity.stem}.crt").writeText(certPem)
                    dir.resolve("${identity.stem}.key").writeText(keyPem)
                }
            }
        }
    }

// --- W3C `serverCertificateHashes` constraint fixtures, GENERATED at build time (Phase 4) ---
// The serverCertificateHashes pinning verifier additionally enforces the W3C leaf-cert constraints
// (validity ≤ 14 days, currently valid, ECDSA P-256) once the leaf hash matches. The existing
// `cert.crt` (RSA-2048, 2020–2047) violates BOTH ≤14d AND P-256, so it can't be the *accept*
// fixture once enforcement lands. We mint a small matrix instead — one compliant leaf plus one
// dedicated violator per constraint branch — so each backend's native X.509 parser can be proven
// against an isolated failure mode (the day-precision boundaries live in the deterministic
// `checkServerCertificatePinConstraints` unit tests, not here):
//   pinned          → EC P-256, 13-day, currently valid           → the ACCEPT fixture.
//   pinned-expired  → EC P-256, started 2d ago, 1-day validity    → NotTemporallyValid (expired).
//   pinned-toolong  → EC P-256, 15-day validity                   → ValidityPeriodTooLong (> 14d).
//   pinned-rsa      → RSA-2048, 13-day, currently valid           → UnsupportedPublicKey (not EC).
// Each is emitted as `<name>.crt` + `<name>.key` + `<name>.sha256` (lowercase hex of the leaf DER,
// computed here via java.security MessageDigest — an impl independent of the verifier under test —
// so the Kotlin/Native tests, which have no java.security, can read the expected pin from a file
// instead of hard-coding a hash that would drift every regeneration). All dirs are git-ignored.
data class PinnedFixtureSpec(
    val name: String,
    val keyAlg: String,
    val keyParam: List<String>,
    val sigAlg: String,
    val startDate: String?,
    val validityDays: Int,
)

val pinnedFixtureSpecs =
    listOf(
        PinnedFixtureSpec("pinned", "EC", listOf("-groupname", "secp256r1"), "SHA256withECDSA", null, 13),
        PinnedFixtureSpec("pinned-expired", "EC", listOf("-groupname", "secp256r1"), "SHA256withECDSA", "-2d", 1),
        PinnedFixtureSpec("pinned-toolong", "EC", listOf("-groupname", "secp256r1"), "SHA256withECDSA", null, 15),
        PinnedFixtureSpec("pinned-rsa", "RSA", listOf("-keysize", "2048"), "SHA256withRSA", null, 13),
    )

// Mint each fixture's PEM cert + PKCS#8 key + `.sha256` into [dir]. Pure JVM (keytool + java.security),
// so it runs on every host including the Windows jvmTest runner.
fun generatePinnedFixturesInto(
    dir: File,
    keytool: String,
    tmpRoot: File,
) {
    fun keytool(vararg args: String): Process = ProcessBuilder(listOf(keytool) + args).redirectErrorStream(false).start()
    dir.mkdirs()
    for (spec in pinnedFixtureSpecs) {
        val tmpP12 = tmpRoot.resolve("${spec.name}.p12").also { it.delete() }
        val genArgs =
            buildList {
                addAll(listOf("-genkeypair", "-alias", spec.name, "-keyalg", spec.keyAlg))
                addAll(spec.keyParam)
                addAll(listOf("-sigalg", spec.sigAlg))
                spec.startDate?.let { addAll(listOf("-startdate", it)) }
                addAll(listOf("-validity", spec.validityDays.toString()))
                addAll(listOf("-dname", "CN=localhost"))
                addAll(listOf("-ext", "san=dns:localhost,ip:127.0.0.1"))
                addAll(listOf("-ext", "eku=serverAuth"))
                addAll(listOf("-keystore", tmpP12.absolutePath, "-storetype", "PKCS12", "-storepass", "testpass", "-keypass", "testpass"))
            }
        val gen = keytool(*genArgs.toTypedArray())
        val genErr = gen.errorStream.bufferedReader().readText()
        if (gen.waitFor() != 0) throw GradleException("keytool -genkeypair failed for ${spec.name}:\n$genErr")

        val exp = keytool("-exportcert", "-rfc", "-alias", spec.name, "-keystore", tmpP12.absolutePath, "-storepass", "testpass")
        val certPem = exp.inputStream.bufferedReader().readText()
        val expErr = exp.errorStream.bufferedReader().readText()
        if (exp.waitFor() != 0) throw GradleException("keytool -exportcert failed for ${spec.name}:\n$expErr")

        val ks = KeyStore.getInstance("PKCS12")
        tmpP12.inputStream().use { ks.load(it, "testpass".toCharArray()) }
        val key = ks.getKey(spec.name, "testpass".toCharArray()) as PrivateKey
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)
        val keyPem = "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n"

        val x509 = CertificateFactory.getInstance("X.509").generateCertificate(certPem.byteInputStream()) as X509Certificate
        val sha256Hex = MessageDigest.getInstance("SHA-256").digest(x509.encoded).joinToString("") { "%02x".format(it) }

        dir.resolve("${spec.name}.crt").writeText(certPem)
        dir.resolve("${spec.name}.key").writeText(keyPem)
        dir.resolve("${spec.name}.sha256").writeText(sha256Hex)
    }
}

// True when the `pinned` accept fixture (and, regenerated alongside it, `pinned-rsa`) is still
// comfortably valid — it and pinned-rsa are the only currently-valid-by-design fixtures, so their
// e2e accept / UnsupportedPublicKey tests time-bomb if the leaf expires. Regenerate when any output
// is missing or `pinned` has < 3 days of validity left. CI starts clean so always mints fresh.
fun pinnedFixturesFresh(dir: File): Boolean {
    val pinnedCrt = dir.resolve("pinned.crt")
    val allPresent =
        pinnedFixtureSpecs.all { s ->
            listOf("crt", "key", "sha256").all { ext -> dir.resolve("${s.name}.$ext").exists() }
        }
    if (!allPresent) return false
    return try {
        val cert = pinnedCrt.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
        cert.notAfter.time - System.currentTimeMillis() > 3L * 24 * 60 * 60 * 1000
    } catch (_: Exception) {
        false
    }
}

val pinnedFixtureExts = listOf("crt", "key", "sha256")
val generatePinnedW3cCerts =
    tasks.register("generatePinnedW3cCerts") {
        group = "verification"
        description = "Generate the W3C serverCertificateHashes constraint fixtures (compliant + per-branch violators)."
        outputs.files(
            localhostCertDirs.flatMap { dir -> pinnedFixtureSpecs.flatMap { s -> pinnedFixtureExts.map { dir.resolve("${s.name}.$it") } } },
        )
        outputs.upToDateWhen { localhostCertDirs.all { pinnedFixturesFresh(it) } }
        doLast {
            val javaHome = File(System.getProperty("java.home"))
            val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            val keytool = javaHome.resolve(if (isWindows) "bin/keytool.exe" else "bin/keytool").absolutePath
            localhostCertDirs.forEach { generatePinnedFixturesInto(it, keytool, temporaryDir) }
        }
    }

// Wire generateLocalhostCert ahead of everything that reads localhost.* — the test tasks
// themselves (cwd-relative reads on JVM/Linux/Apple K/N) and the resource-processing tasks that
// copy it onto the JVM/Android test classpath. Each match only adds a dependsOn, harmless for any
// task that doesn't actually read the cert.
tasks
    .matching {
        it.name.matches(Regex("(jvm|linuxX64|macos|ios|tvos|watchos)\\w*Test")) ||
            (it.name.contains("ProcessResources", ignoreCase = true) && it.name.contains("Test", ignoreCase = true)) ||
            it.name.matches(Regex("process\\w*(AndroidTest|UnitTest)\\w*Resources"))
    }.configureEach { dependsOn(generateLocalhostCert, generatePinnedW3cCerts) }

// --- CI guard: fixtures must be proven present where they are PRODUCED ------------------------
// The wiring above hangs generation off TEST tasks, so a job that ships a test binary without ever
// running one — the raw-.kexe integration lanes in build-apple/build-linux — mints nothing, and
// nothing notices until a test reads a fixture and dies far downstream. That is exactly how the
// Linux lane broke (43 cert-reading tests) and later the Apple one (4 pinning tests). Running this
// task instead of the two generators turns that into a one-line failure in the producing job.
//
// The expectation is the generators' OWN declared outputs, so a fixture added to either is covered
// here for free — this cannot go stale the way a hand-listed set would.
val generatedTestCertFixtures = files(generateLocalhostCert, generatePinnedW3cCerts)
val repoRoot = rootDir

tasks.register("verifyGeneratedTestCerts") {
    group = "verification"
    description = "Fail if a generated TLS fixture (localhost.*, pinned*) is missing after its generator ran."
    // Carries the dependsOn on both generators, so this task alone is enough to mint AND check.
    inputs.files(generatedTestCertFixtures)
    doLast {
        val missing =
            generatedTestCertFixtures.files
                .filterNot { it.isFile }
                .map { it.relativeTo(repoRoot) }
                .sorted()
        check(missing.isEmpty()) {
            buildString {
                appendLine("Generated TLS test fixtures are missing after their generators ran:")
                missing.forEach { appendLine("  - $it") }
                appendLine()
                append(
                    "They are minted only by generateLocalhostCert / generatePinnedW3cCerts. In CI this means the " +
                        "job that ships test binaries is about to upload an incomplete testcerts/ — the raw-.kexe " +
                        "integration jobs run no Gradle and cannot mint them later.",
                )
            }
        }
    }
}

// --- Allocation gates on Android devices and Kotlin/Native ---
//
// The gates (src/allocationGateTest) count what one operation of the core allocates: on ART with its allocation
// counter (the caller's thread and the whole process), on Kotlin/Native with the collector's heap account (the whole
// process). Their pins were measured on real devices and on macOS arm64, so they run in tasks of their own, never in
// connectedAndroidTest or a native test lane.
tasks
    .withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>()
    .matching { it.name != "macosArm64AllocationGateTest" }
    .configureEach { filter.excludeTestsMatching(allocationGateClass) }
tasks
    .withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>()
    .matching { !it.name.endsWith("MeasureTest") }
    .configureEach { measureTestClasses.forEach { filter.excludeTestsMatching(it) } }
if (!providers.gradleProperty("runMeasureTests").isPresent) {
    tasks.withType<Test>().configureEach { measureTestClasses.forEach { filter.excludeTestsMatching(it) } }
}
tasks.matching { it.name == "macosArm64AllocationGateTest" }.configureEach {
    doNotTrackState("an allocation gate measures the run it is in; a cached result is not a measurement")
}

tasks.register("nativeAllocationGate") {
    group = "verification"
    description = "Runs the core's allocation gates on the macOS arm64 release test binary"
    dependsOn("macosArm64AllocationGateTest")
}

tasks.register("androidAllocationGate") {
    group = "verification"
    description = "Runs the core's allocation gates on one Android device (-PandroidSerial=<serial>, or the only one attached)"
    dependsOn("assembleDebugAndroidTest")
    if (androidJniTasks.isNotEmpty()) dependsOn(androidJniTasks)
    val adb = androidComponents.sdkComponents.adb
    val apk = layout.buildDirectory.file("outputs/apk/androidTest/debug/quic-quiche-debug-androidTest.apk")
    val serialAsked =
        providers.gradleProperty("androidSerial").orElse(providers.environmentVariable("ANDROID_SERIAL"))
    doLast {
        fun run(vararg args: String): String {
            val process = ProcessBuilder(adb.get().asFile.absolutePath, *args).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            process.waitFor()
            return out
        }
        val serial =
            serialAsked.orNull?.takeIf { it.isNotBlank() }
                ?: run("devices")
                    .lines()
                    .drop(1)
                    .filter { it.endsWith("\tdevice") }
                    .map { it.substringBefore('\t') }
                    .singleOrNull()
                ?: throw GradleException("androidAllocationGate: name the device with -PandroidSerial=<serial>")
        val testPackage = "com.ditchoom.quic.test"
        val installedBefore = run("-s", serial, "shell", "pm", "path", testPackage).contains("package:")
        val install = run("-s", serial, "install", "-r", "-t", apk.get().asFile.absolutePath)
        if (!install.contains("Success")) throw GradleException("androidAllocationGate: install failed on the device:\n$install")
        try {
            val since = run("-s", serial, "shell", "date", "+%s.000").trim()
            val result =
                run(
                    "-s",
                    serial,
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "class",
                    allocationGateClass,
                    "$testPackage/com.ditchoom.quic.quiche.HeapCheckedTestRunner",
                )
            run("-s", serial, "logcat", "-d", "-T", since, "-s", "AllocationGate:I")
                .lines()
                .filter { it.contains("[allocation gate]") }
                .forEach { logger.lifecycle(it.substringAfter("AllocationGate: ")) }
            if (!Regex("""\nOK \(\d+ tests?\)""").containsMatchIn(result)) {
                throw GradleException("androidAllocationGate failed on the device:\n$result")
            }
        } finally {
            // A package the device did not have before is not left on it.
            if (!installedBefore) run("-s", serial, "uninstall", testPackage)
        }
    }
}
