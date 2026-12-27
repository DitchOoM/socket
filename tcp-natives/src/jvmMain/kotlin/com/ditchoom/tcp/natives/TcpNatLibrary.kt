@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.LOAD_DESCRIPTORS
import com.ditchoom.io.OffCaller
import com.ditchoom.io.descriptorsAreFree
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * `libditchoom_tcpnat`, the TCP connection's native calls (`src/tcpnat`): loaded once per process, by whichever binding the
 * runtime uses. [open] picks it: the FFM binding on JDK 21 and newer (the multi-release tier of this jar), JNI before. A
 * descriptor lookup is JNI's on every JDK ([JniTcpNat.fdOf0]), because the channel's field is private and no user is asked
 * to pass a JVM flag; every other call is FFM's where it can be.
 *
 * Loading checks what the binding relies on: every native bound, and the ABI version the library was built at. A library
 * built from other sources than the binding is refused with a [TcpNatLoadRefusal] that names it.
 *
 * The library is extracted from the classpath to a temporary directory, then loaded.
 */
@InternalTcpNatApi
object TcpNatLibrary {
    /** The file-name stem of the library. */
    const val NAME = "ditchoom_tcpnat"

    /** The version of the exported surface the bindings are written for (`TN_ABI_VERSION` in `tcpnat.h`). */
    const val ABI_VERSION = 1

    /** Every `tn_*` function the FFM binding calls. */
    val EXPORTS: List<String> =
        listOf("tn_abi_version", "tn_set_unsent_lowat", "tn_unsent_lowat", "tn_unsent", "tn_strerror", "tn_round_trip_nanos")

    // Not the initialiser: a class that failed to initialise never answers the refusal again, only NoClassDefFoundError.
    private val jniOutcome: Result<Unit> by lazy { refusalKept { loadJni() } }

    private val opening = lazy { refusalKept { openBest() } }

    private val openOutcome: Result<TcpNat> by opening

    /**
     * A load, or the refusal that will be the same at every try (the artifact is absent, the file does not load, it is not the
     * binding's library, the program may not call native code): kept. Anything else thrown may pass (a temporary file that could not be written while the process had
     * no descriptor left), so it leaves `lazy` unset and the next caller loads again.
     */
    private inline fun <T> refusalKept(load: () -> T): Result<T> =
        try {
            Result.success(load())
        } catch (refused: TcpNatLoadRefusal) {
            Result.failure(refused)
        } catch (denied: IllegalCallerException) {
            Result.failure(TcpNatLoadRefusal.LoadStopped(denied))
        }

    /**
     * The binding this runtime uses, loaded and checked.
     *
     * @throws TcpNatLoadRefusal when it cannot be: the host's artifact is not on the classpath, the file does not load, a
     * native is not bound, or the library's ABI version is not [ABI_VERSION].
     */
    fun open(): TcpNat = openOutcome.getOrThrow()

    /**
     * [open] off the caller's thread ([on]), where a socket is about to be opened: the load extracts a file and maps it. Whether
     * the answer is kept now (the binding, or a refusal that is the same at every try); a failure that may pass is not, and the
     * next call loads again.
     */
    fun load(on: OffCaller): Boolean =
        try {
            open()
            true
        } catch (_: TcpNatLoadRefusal) {
            true
        } catch (_: java.io.IOException) {
            false
        } catch (_: LinkageError) {
            false
        }

    /**
     * The binding if [load] made it: never loads, so it is for any thread.
     *
     * @throws TcpNatLoadRefusal the kept refusal.
     * @throws java.io.IOException when nothing is loaded yet.
     */
    fun opened(): TcpNat {
        if (!opening.isInitialized()) throw java.io.IOException("tcp-natives is not loaded yet")
        return openOutcome.getOrThrow()
    }

    /** The JNI binding, once the library is loaded and checked. */
    fun jni(): JniTcpNat {
        jniOutcome.getOrThrow()
        return JniTcpNat
    }

    /** The path of the library extracted from the classpath, for the binding that opens it itself (FFM). */
    fun extractedPath(): Path = extracted.toPath().toAbsolutePath()

    // Once: the file is mapped into the process by the first loader, and writing it again under that mapping crashes the JVM on Linux
    // (the second binding, FFM, asks for the same path). A failure is not kept: the next call tries again.
    private val extracted: File by lazy { extract(requireOnClasspath(TcpNatHost.ofThisJvm())) }

    /** Refuses a library whose exported surface is not the version the bindings were written for. */
    fun checkAbi(actual: Int) {
        if (actual != ABI_VERSION) throw TcpNatLoadRefusal.AbiMismatch(ABI_VERSION, actual)
    }

    private fun openBest(): TcpNat {
        val jni = jni()
        return try {
            TcpNatTier.best(jni)
        } catch (failed: ExceptionInInitializerError) {
            // Whatever stopped the class lasts: it never initialises again.
            throw when (val cause = failed.cause) {
                is TcpNatLoadRefusal -> cause
                else -> TcpNatLoadRefusal.LoadStopped(cause ?: failed)
            }
        }
    }

    private fun loadJni() {
        loadFile(extractedPath())
        val report =
            try {
                JniTcpNat.loadReport()
            } catch (_: UnsatisfiedLinkError) {
                throw TcpNatLoadRefusal.MissingSymbol(listOf("loadReport"))
            }
        if (report.isNotEmpty()) throw TcpNatLoadRefusal.MissingSymbol(report.split(','))
        checkAbi(JniTcpNat.abiVersion())
    }

    private fun loadFile(file: Path) {
        val path = file.toString()
        try {
            System.load(path)
        } catch (refused: UnsatisfiedLinkError) {
            throw TcpNatLoadRefusal.LibraryUnloadable(path, refused)
        }
    }

    private fun requireOnClasspath(host: TcpNatHost): String {
        val resource = host.resource
        if (TcpNatLibrary::class.java.classLoader?.getResource(resource) == null) throw TcpNatLoadRefusal.LibraryAbsent(host, resource)
        return resource
    }

    private val extractionDir: File by lazy {
        Files.createTempDirectory("ditchoom-tcpnat").toFile().apply { deleteOnExit() }
    }

    private fun extract(resource: String): File {
        // A load begins only with room for what it opens. Without it, a failure that passes: the next caller loads.
        if (!descriptorsAreFree(LOAD_DESCRIPTORS)) throw java.io.IOException("too few free descriptors to load $resource")
        val dest = File(extractionDir, resource.substringAfterLast('/')).apply { deleteOnExit() }
        // The resource's own stream, not getResourceAsStream: that answers null for a stream it could not open (no descriptor left),
        // which would read as an artifact that is absent.
        val found =
            TcpNatLibrary::class.java.classLoader?.getResource(resource)
                ?: throw TcpNatLoadRefusal.LibraryAbsent(TcpNatHost.ofThisJvm(), resource)
        found.openStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        return dest
    }
}
