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
// `endregion` is an input of a quiche native binary: the patch wiring, the cargo / NDK / clang
// invocations, the JNI shim build, the BoringSSL bundle pin. The patches themselves are files, patches/series
// and the .patch files it lists, and are hashed beside the regions. Two things hash exactly those lines and files,
// so a change here rebuilds the natives and nothing else does:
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
 * (`patches/0007-qlog-stub.patch`), so no binding changes and a connection that asked for qlog runs on, told so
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

// Digest of everything that decides how quiche's source is patched: the native-input regions of THIS build script, the
// patch series (patches/series and every file it lists, in order) and the boring-crate pin. Embedded in the .built marker
// and in the tree's stamp, so ANY change to how quiche source is patched changes the marker and forces a rebuild from the
// newly-patched clone. Fixes the caller-clock cache-coherence bug (#260/#263): the marker used to be version-only, so
// #260's source patch left it byte-identical and a cached pre-patch libquiche.dylib (missing
// quiche_set_virtual_time_nanos / quiche_clear_virtual_time) satisfied it → JNI shim link failure. A
// content digest can't be forgotten the way a hand-bumped version token can — which is exactly the
// failure mode that caused the incident. It covers the regions, not the whole file: this script is 7,000
// lines and most of them configure tests, so a digest of all of it invalidated the natives on nearly
// every commit.
// The boring-crate pin is folded in because it changes the source build too, and lives in the version
// catalog rather than this script.
val quichePatchesDir: File = projectDir.resolve("patches")

/**
 * One line of `patches/series`: a patch [file] (path under `patches/`) and the libraries it is for. No second column
 * means all of them; otherwise a comma-separated list of `production`, `sim`, `diag`.
 */
class QuichePatch(
    val file: String,
    val libraries: Set<String>?,
)

/** The patches, in the order they apply. Fails on a listed file that is missing and on a `.patch` file the series does not list. */
fun readQuichePatchSeries(): List<QuichePatch> {
    val series = quichePatchesDir.resolve("series")
    check(series.isFile) { "$series is missing: the quiche patches are listed there, see patches/README.md" }
    val listed =
        series
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val columns = line.trim().split(Regex("\\s+"))
                check(columns.size in 1..2) { "patches/series: cannot read `$line`" }
                QuichePatch(columns[0], columns.getOrNull(1)?.split(",")?.toSet())
            }
    for (patch in listed) {
        check(quichePatchesDir.resolve(patch.file).isFile) { "patches/series lists ${patch.file}, which does not exist" }
        check(patch.libraries?.all { it == "production" || it == "sim" || it == "diag" } != false) {
            "patches/series: ${patch.file} names a library other than production, sim or diag"
        }
    }
    val onDisk =
        quichePatchesDir
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith(".patch") }
            .map { it.relativeTo(quichePatchesDir).invariantSeparatorsPath }
            .toSet()
    val unlisted = onDisk - listed.map { it.file }.toSet()
    check(unlisted.isEmpty()) { "patches/ has patch files that patches/series does not list (they would never be applied): $unlisted" }
    return listed
}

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
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(inputs.toString().toByteArray())
        digest.update(quichePatchesDir.resolve("series").readBytes())
        for (patch in readQuichePatchSeries()) {
            digest.update(patch.file.toByteArray())
            digest.update(quichePatchesDir.resolve(patch.file).readBytes())
        }
        digest
            .digest(quicheBoringCrateVersion.toByteArray())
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
     * probe build) no qlog: `patches/0007-qlog-stub.patch` keeps `quiche_conn_set_qlog_path` exported as a stub that fails.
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
     * `patches/0005-for-sim-entropy.patch`, compiled with `--cfg socket_sim` from a clone and a cargo target directory of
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

    // ⚠️ RESET THE CLONE BEFORE PATCHING. Every patch applies to PRISTINE upstream text, and this tree is very often
    // NOT pristine: CI caches `quic-quiche/build/quiche` (the cargo target dir AND the clone inside it) with a
    // `restore-keys:` prefix fallback, so a change to a patch misses the exact key and then restores the PREVIOUS
    // commit's already-patched source; a dev machine keeps the same clone across branches for the same reason. The
    // reset is exact and cheap (a git checkout) and leaves ignored files alone: `target/`, the cargo cache this
    // directory exists to hold, survives. After it, patching starts from the same state whatever the cache held. See #392.
    resetQuicheSourceToPristine(sourceDir)

    // The patch series of quic-quiche/patches/series, in order, for this flavour: strict `git apply`, no fuzz, so a hunk
    // that does not match exactly fails the build with the name of its patch. See patches/README.md.
    applyQuichePatches(sourceDir, flavour)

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

/** What `upstream-guards` says to do when [patchFile] does not apply: the tests to keep if upstream fixed it. */
fun explainQuichePatch(
    java: String,
    patchFile: String,
): String {
    val checker = quichePatchesDir.resolve("tools/CheckGuards.java").absolutePath
    val guardList = quichePatchesDir.resolve("upstream-guards").absolutePath
    val p =
        ProcessBuilder(java, checker, "explain", guardList, patchFile)
            .redirectErrorStream(true)
            .start()
    val out = p.inputStream.bufferedReader().readText()
    p.waitFor()
    return out
}

/** The name `patches/series` gives this flavour. */
fun QuicheFlavour.patchLibrary(): String =
    when (this) {
        QuicheFlavour.Production -> "production"
        is QuicheFlavour.Sim -> "sim"
        is QuicheFlavour.Diag -> "diag"
    }

/** What quiche would load a config's roots with by itself; .github/scripts/default-roots-check.sh looks for the same in our own sources. */
val quicheDefaultRootLoaders =
    listOf("set_default_verify_paths", "CertOpenSystemStore", "load_ca_certs")

/**
 * Applies the patch series (`patches/series`) to the clone at [sourceDir], in order, those for [flavour]'s library.
 *
 * Plain `git apply`, which takes no fuzz: a hunk applies exactly (its context and all, only a shifted line number is
 * tolerated) or the patch fails, and the build stops naming the patch and git's complaint. git is pinned to the clone's own
 * `.git`, as [resetQuicheSourceToPristine] pins it, so it can never apply a patch to the enclosing worktree. To change a
 * patch or to try a newer quiche: patches/README.md.
 */
fun applyQuichePatches(
    sourceDir: File,
    flavour: QuicheFlavour,
) {
    val canonical = sourceDir.canonicalFile
    val library = flavour.patchLibrary()
    val pin = quichePatchesDir.resolve("0001-boring-crate-pin.patch").readText()
    check("boring = { version = \"=$quicheBoringCrateVersion\" }" in pin) {
        "patches/0001-boring-crate-pin.patch does not pin boring to =$quicheBoringCrateVersion, " +
            "the version in gradle/libs.versions.toml: edit the patch (its `+boring` and `+boring-sys` lines) to the catalog's version"
    }
    // The upstream guards, once, on the untouched tree: tools/CheckGuards.java is the one implementation (apply.sh runs it too).
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val checker = quichePatchesDir.resolve("tools/CheckGuards.java").absolutePath
    val guardList = quichePatchesDir.resolve("upstream-guards").absolutePath
    val guards =
        ProcessBuilder(java, checker, "check", canonical.path, guardList)
            .redirectErrorStream(true)
            .start()
    val guardOutput = guards.inputStream.bufferedReader().readText()
    if (guards.waitFor() != 0) {
        throw GradleException("quiche ${sourceDir.name} is not the quiche the patches were made for:\n$guardOutput")
    }
    for (patch in readQuichePatchSeries().filter { it.libraries == null || library in it.libraries }) {
        val process =
            ProcessBuilder("git", "apply", "--whitespace=nowarn", quichePatchesDir.resolve(patch.file).absolutePath)
                .directory(canonical)
                .redirectErrorStream(true)
                .also {
                    it.environment()["GIT_DIR"] = File(canonical, ".git").path
                    it.environment()["GIT_WORK_TREE"] = canonical.path
                    it.environment()["GIT_CEILING_DIRECTORIES"] = (canonical.parentFile ?: canonical).path
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0) {
            throw GradleException(
                "quiche patch ${patch.file} does not apply to ${sourceDir.name} ($library library):\n$output\n" +
                    "A hunk of the patch no longer matches the tree: quiche moved the text it sits beside, or an earlier patch of " +
                    "the series changed it. See quic-quiche/patches/README.md for how to refit a patch.\n" +
                    explainQuichePatch(java, patch.file),
            )
        }
    }
    val loading =
        canonical.resolve("quiche/src").walkTopDown().filter { it.extension == "rs" }.filter { file ->
            val text = file.readText()
            quicheDefaultRootLoaders.any { it in text }
        }
    check(
        loading.none(),
    ) { "the patched quiche loads default roots in ${loading.toList()}: see patches/0126-roots-are-the-configs-own.patch" }
    logger.lifecycle("Applied the quiche patch series for the $library library (${sourceDir.name})")
}

/** Untracked file in the prepared quiche tree naming the [quichePatchDigest] it was patched for. */
val quicheSourceDigestStamp = ".socket-patch-digest"

/**
 * Discard any patches a previous build left in the quiche clone, so the patch series
 * always applies to pristine upstream text.
 *
 * `git reset --hard` on the shallow clone: tracked files go back to the tag, untracked ones (notably
 * `target/`, the cargo build cache this directory is cached for) are left alone. A non-git tree, or a
 * git that fails for any reason, is left as-is — `git apply` still refuses a patch to a tree it does not
 * fit, so the build fails instead of building a wrong tree.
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
            "quiche: could not reset ${sourceDir.name} to pristine (git exit $rc). The patches " +
                "will still refuse to apply to a tree they do not fit, so this is not silently " +
                "unsafe — but a stale clone may fail the build until it is removed.",
        )
    }
    // A patch that adds a file (recovery/socket_probes.rs) leaves it untracked, and `git apply` refuses to create a file that
    // exists: remove what the last run added. Ignored files stay: `target/` is the cargo cache, `Cargo.lock` is copied in below.
    pinned("clean", "-fdq")
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
        .waitFor()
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
 * predates `patches/0012-transport-params-repr.patch`, so `TransportParams` keeps its `repr(Rust)` layout,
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
                // DT_NEEDEDs is set at the source via `patches/0003-build-rs-for-unversioned-soname.patch`.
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
                    // `patches/0012-transport-params-repr.patch` and silently reinstates DitchOoM/socket#388.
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
        "networkWalkTest",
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
                    "${lines.size} pool-out violation(s): a class left more I/O pool runs out or more native memory than the limit, " +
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
        // Every test of this module runs in a process whose SSL_CERT_FILE vouches for the `localhost` server and for the "other"
        // authority of TrustTestMaterial: a config that trusted more than its options name would show in every trust test
        // (JvmNamedAnchorsTests, JvmQuicServerTestSuite.pinnedWrongCaAnchorRejectsPeer).
        val defaultRoots =
            layout.buildDirectory
                .file("tmp/default-roots-of-tests.pem")
                .get()
                .asFile
        val vouchedFor = listOf("localhost.crt", "other-authority.crt").map { projectDir.resolve("testcerts/$it") }
        doFirst { defaultRoots.apply { parentFile.mkdirs() }.writeText(vouchedFor.joinToString("\n") { it.readText() }) }
        environment("SSL_CERT_FILE", defaultRoots.path)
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

// The recorded walks for the virtual network of another library: times, loss, delay and what the system said, no address or device:
//   ./gradlew :quic-quiche:walksForOthers -Pout=<absolute file> -PoutPackage=<package>
tasks.register<JavaExec>("walksForOthers") {
    group = "trace"
    description = "Write the recorded walks in a form without QUIC."
    dependsOn("jvmTestClasses")
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.ditchoom.quic.quiche.replay.conditions.WalksForOthersCliKt")
    val out = providers.gradleProperty("out")
    val outPackage = providers.gradleProperty("outPackage")
    argumentProviders.add { listOf(out.get(), outPackage.get()) }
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

// --- Mozilla CA roots codegen (AppleTrustSource.BundledMozillaRoots) ---
// On Apple the system's trust judges a server's chain by default and hands out no list of roots. Where BoringSSL checks
// the chain instead and the caller names no anchors, it needs a list. Embed the
// curl.se-maintained Mozilla NSS root bundle (vendored at mozilla-ca/cacert.pem, integrity-checked
// against its published sha256) into the Apple klib as a generated Kotlin constant;
// DefaultTrustAnchors.apple.kt loads it. Refresh: replace mozilla-ca/cacert.pem (+ .sha256) and rebuild — the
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
                    append("import com.ditchoom.file.path.FilePath\n")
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
                    append("            FilePath.of(\"../\".repeat(up) + \"test-harness/tls/certs/ca.crt\")\n")
                    append("                .fold({ readHarnessCaCertPem(it) }, { null })\n")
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
            // What a connection does with several paths (RFC 10069) is this module's.
            languageSettings.optIn("com.ditchoom.quic.ExperimentalMultipathApi")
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
            languageSettings.optIn("com.ditchoom.sansio.EngineApi")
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
            // api: the shared-port connect and serve take an AnyPeerDatagramChannel, and a connection's
            // datagrams answer a DatagramReceipt. The engine's UDP datapath is its UdpSocket; the API is @ExperimentalDatagramApi.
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
    val subject: String = "localhost",
    val usage: String = "serverAuth",
)

/** `localhost` is the identity the CA-pinning tests use; the other two pin what a server certificate is matched on. */
val localhostIdentities =
    listOf(
        LocalhostIdentity("localhost", "san=dns:localhost,ip:127.0.0.1"),
        // An address in the certificate: a client that connects to an IP address matches this and nothing else.
        LocalhostIdentity("ip-san", "san=ip:127.0.0.1,ip:0:0:0:0:0:0:0:1"),
        // A name and no address: a client that connects to an IP address must refuse it.
        LocalhostIdentity("dns-only", "san=dns:localhost"),
        // Distinct issuers for the mutual TLS test that switches client identities on a single listener.
        LocalhostIdentity("client-a", "san=dns:client-a", "client-a", "clientAuth"),
        LocalhostIdentity("client-b", "san=dns:client-b", "client-b", "clientAuth"),
    )
val generateLocalhostCert =
    tasks.register("generateLocalhostCert") {
        group = "verification"
        description = "Generate the short-lived self-signed localhost cert+key the QUIC CA-pinning tests pin."
        outputs.files(localhostCertDirs.map { it.resolve("client-b.p12") })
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
                        "CN=${identity.subject}",
                        "-ext",
                        identity.san,
                        "-ext",
                        "eku=${identity.usage}",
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
                    if (identity.stem == "client-b") tmpP12.copyTo(dir.resolve("client-b.p12"), overwrite = true)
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
