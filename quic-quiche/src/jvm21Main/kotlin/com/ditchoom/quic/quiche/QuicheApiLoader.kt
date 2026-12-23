@file:Suppress("unused") // Loaded at runtime via multi-release JAR, shadows jvmMain version
@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.LOAD_DESCRIPTORS
import com.ditchoom.io.descriptorsAreFree
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup

/**
 * JDK 21+ shadow of [loadQuicheApi] — returns [FfmQuicheApi] using Panama FFM downcalls.
 * Zero-copy: no JNI boundary, MemorySegment passed directly to quiche.
 *
 * The multi-release JAR ensures this replaces the JNI version on JDK 21+, so on
 * JDK 21+ the backend is **deterministically FFM**. There is intentionally no
 * silent fallback to JNI: a native lib that can't be loaded via FFM is a
 * packaging bug, and degrading to JNI is exactly what masked FFM being broken on
 * Linux (it loaded the pure `libquiche.so`, which dlopens with unresolved
 * BoringSSL symbols, then silently dropped to JNI). We fail loudly instead.
 *
 * JNI is reached only where it's genuinely the only option — JDK < 21, served by
 * the base `commonJvmMain` loader this shadows — or when a test deliberately
 * selects it by keeping this FFM loader off the classpath (`-PquicheJvmBackend`).
 */
internal fun loadQuicheApi(): QuicheApi = ffmQuicheApi

/**
 * Process-wide singleton. `loadQuicheApi()` is called per connection/server; loading per call
 * mapped a fresh ~5 MB libquiche copy each time AND made every copy GC-unloadable via its
 * auto-arena — the root cause of the build-linux `:http3:jvmTest` SIGSEGV (BoringSSL
 * pthread TLS destructors outliving a dlclosed copy; see QuicheApiLifecycleTest). One extraction,
 * one dlopen, held for the process lifetime.
 */
private val ffmQuicheApi: QuicheApi by lazy { maybeGuardRecvInfo(ffmBackend) }

/** The bare backend under [ffmQuicheApi]'s guard. */
private val ffmBackend: FfmQuicheApi by lazy {
    // Before FfmLibrary's initialiser: a class that failed to initialise never answers the refusal again.
    HostNatives.ofThisJvm().onClasspath()
    loadFfmBackend()
}

private fun loadFfmBackend(): FfmQuicheApi =
    try {
        // A load begins only with room for what it opens, before any class of the binding is initialised. Without it, a failure
        // that passes: the next caller loads.
        if (!descriptorsAreFree(LOAD_DESCRIPTORS)) throw java.io.IOException("too few free descriptors to load the quiche library")
        // Written before it is opened, for the same reason: a file that cannot be written now (no room on the disk) must not end the
        // class that opens it. A throw is not kept.
        ffmQuicheFile
        FfmQuicheApi.create()
    } catch (e: ExceptionInInitializerError) {
        // FfmLibrary's initialiser failed: surface the packaging error it carries, not the wrapper.
        throw e.cause ?: e
    }

/** The host's libquiche as a file, written once by the first load that can. */
private val ffmQuicheFile: String by lazy {
    // The self-contained libquiche.{so,dylib}: it bundles quiche + BoringSSL (Linux whole-archives the external
    // BoringSSL into the cdylib; macOS/Android via boring-crate), so it dlopens on a clean box with zero ambient libs.
    val resource = HostNatives.ofThisJvm().onClasspath().engine
    extractFfmNative(resource, "lib${QuicheNativeNames.engine()}.${resource.substringAfterLast('.')}")
}

/** The process-lifetime lookup over the host's libquiche; [FfmLibrary]'s one call. */
internal fun openFfmQuicheLibrary(): SymbolLookup {
    val library = ffmQuicheFile
    try {
        // Arena.global(), NEVER an unloadable arena: libquiche statically links BoringSSL, which registers
        // pthread TLS destructors that glibc does not unregister on dlclose. An auto/confined arena lets the
        // JVM dlclose the library once unreachable, and any thread that ever called into it then jumps to
        // unmapped memory when it exits (CI SIGSEGV SEGV_ACCERR). The mapping must live for the process.
        return SymbolLookup.libraryLookup(library, Arena.global())
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException(
            "FFM is the required quiche backend on JDK 21+ but $library does not load. This is a packaging bug: fix the " +
                "natives rather than expecting a JNI fallback.",
            e,
        )
    }
}

/** The one directory this process extracts its FFM natives into. */
private val ffmNativeDir: java.io.File by lazy {
    java.nio.file.Files
        .createTempDirectory("quiche-ffm")
        .toFile()
        .also { it.deleteOnExit() }
}

/** Extracts [resourcePath] into [ffmNativeDir] as [fileName]; its absolute path. */
internal fun extractFfmNative(
    resourcePath: String,
    fileName: String,
): String {
    val stream = QuicheApi::class.java.classLoader!!.getResourceAsStream(resourcePath)!!
    val tempFile = java.io.File(ffmNativeDir, fileName)
    tempFile.deleteOnExit()
    stream.use { input -> tempFile.outputStream().use { output -> input.copyTo(output) } }
    return tempFile.absolutePath
}
