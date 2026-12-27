package com.ditchoom.udp.natives

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * `libditchoom_qnet`, the datagram engine's native library (`src/qnet`): its readiness poller and UDP socket calls. A library
 * of its own, linking neither quiche nor BoringSSL, loaded once per process, by whichever binding the runtime uses: [JniQnet]
 * on JDK 17 to 21 and on Android, `FfmQnet` on JDK 21 and newer.
 *
 * Loading checks what the binding relies on: every native bound, and the ABI version the library was built at. A library
 * built from other sources than the binding is refused here with a [QnetLoadRefusal] that names it, never met as a call
 * that returns garbage.
 *
 * Android: `System.loadLibrary` (from the APK). JVM: extracted from the classpath to a temporary directory, then loaded.
 */
@InternalQnetApi
object QnetLibrary {
    /** The file-name stem of the library, on a JVM and in an Android APK. */
    const val NAME = "ditchoom_qnet"

    /** The version of the exported surface the bindings are written for (`QN_ABI_VERSION` in `qnet.h`). */
    const val ABI_VERSION = 2

    /** Every `qn_*` function the FFM binding calls, and `qn_abi_version`. */
    val EXPORTS: List<String> =
        listOf(
            "qn_abi_version",
            "qn_poller_open",
            "qn_poller_add",
            "qn_poller_modify",
            "qn_poller_remove",
            "qn_poller_wait",
            "qn_poller_ready_at",
            "qn_poller_wake",
            "qn_poller_close",
            "qn_spec_layout",
            "qn_udp_open_socket",
            "qn_udp_capabilities",
            "qn_udp_set_gro",
            "qn_udp_set_dont_fragment",
            "qn_udp_set_option",
            "qn_udp_group",
            "qn_interface_mtus",
            "qn_udp_send",
            "qn_udp_recv",
            "qn_udp_recv_coalesced",
            "qn_udp_error",
            "qn_fd_budget",
            "qn_host_has",
            "qn_close",
            "qn_strerror",
        )

    // Not the initialiser: a class that failed to initialise never answers the refusal again, only NoClassDefFoundError.
    private val jniOutcome: Result<Unit> by lazy { refusalKept { loadJni() } }

    /**
     * A load, or the refusal that will be the same at every try: kept. Anything else thrown may pass (a temporary file that could
     * not be written while the process had no descriptor left), so it leaves `lazy` unset and the next caller loads again. On
     * Android the loader's own error for an APK without the library is as lasting as a refusal.
     */
    private inline fun refusalKept(load: () -> Unit): Result<Unit> =
        try {
            Result.success(load())
        } catch (refused: QnetLoadRefusal) {
            Result.failure(refused)
        } catch (absent: UnsatisfiedLinkError) {
            Result.failure(absent)
        }

    /**
     * The JNI binding, once the library is loaded and checked.
     *
     * @throws QnetLoadRefusal when it cannot be: the host's artifact is not on the classpath, the file does not load, a native
     * is not bound, or the library's ABI version is not [ABI_VERSION]. On Android, the loader's own error when the APK has no
     * such library.
     */
    fun jni(): JniQnet {
        jniOutcome.getOrThrow()
        return JniQnet
    }

    /** [jni] for the library file at [path]; for tests of the load check, in a JVM that has loaded no other. */
    fun jniFrom(path: Path): JniQnet {
        loadFile(path)
        verifyJni()
        return JniQnet
    }

    /**
     * The path of the library extracted from the classpath, for a binding that opens it itself.
     *
     * @throws QnetLoadRefusal.NoQnetForHost where the platform has no library, [QnetLoadRefusal.LibraryAbsent] when its
     * artifact is not on the classpath.
     */
    fun extractedPath(): Path = extracted.toPath().toAbsolutePath()

    // Once per process. Both bindings ask for the path, and a file written again under the mapping the first one holds
    // crashes the process in dlsym. A refusal is not kept: `lazy` runs the extraction again after a throw.
    private val extracted: File by lazy { extract(requireOnClasspath(QnetHost.ofThisJvm())) }

    private fun loadJni() {
        try {
            System.loadLibrary(NAME)
        } catch (absent: UnsatisfiedLinkError) {
            // An APK carries its libraries; no artifact on a classpath can bring them.
            if (System.getProperty("java.vm.name") == "Dalvik") throw absent
            loadFile(extractedPath())
        }
        verifyJni()
    }

    private fun loadFile(file: Path) {
        val path = file.toString()
        try {
            System.load(path)
        } catch (refused: UnsatisfiedLinkError) {
            throw QnetLoadRefusal.LibraryUnloadable(path, refused)
        }
    }

    private fun verifyJni() {
        val report =
            try {
                JniQnet.loadReport()
            } catch (_: UnsatisfiedLinkError) {
                throw QnetLoadRefusal.MissingSymbol("loadReport", QnetLoadRefusal.Binding.Jni)
            }
        if (report.isNotEmpty()) throw QnetLoadRefusal.MissingSymbol(report.split(','), QnetLoadRefusal.Binding.Jni)
        checkAbi(JniQnet.abiVersion())
    }

    /** Refuses a library whose exported surface is not the version the bindings were written for. */
    fun checkAbi(actual: Int) {
        if (actual != ABI_VERSION) throw QnetLoadRefusal.AbiMismatch(ABI_VERSION, actual)
    }

    private fun requireOnClasspath(host: QnetHost): String {
        val resource = host.resource
        if (QnetLibrary::class.java.classLoader?.getResource(resource) == null) throw QnetLoadRefusal.LibraryAbsent(host, resource)
        return resource
    }

    private val extractionDir: File by lazy {
        try {
            Files.createTempDirectory("ditchoom-qnet").toFile().apply { deleteOnExit() }
        } catch (failed: java.io.IOException) {
            throw unpackingStopped(File(System.getProperty("java.io.tmpdir")), UNPACKED_AT_MOST, failed)
        }
    }

    private fun extract(resource: String): File {
        // A load begins only with room for what it opens. Without it, a failure that passes: the next caller loads.
        if (!descriptorsAreFree()) throw java.io.IOException("too few free descriptors to load $resource")
        val dest = File(extractionDir, resource.substringAfterLast('/')).apply { deleteOnExit() }
        // The resource's own stream, not getResourceAsStream: that answers null for a stream it could not open (no descriptor left),
        // which would read as an artifact that is absent.
        val found =
            QnetLibrary::class.java.classLoader?.getResource(resource)
                ?: throw QnetLoadRefusal.LibraryAbsent(QnetHost.ofThisJvm(), resource)
        try {
            found.openStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        } catch (failed: java.io.IOException) {
            throw unpackingStopped(dest.parentFile, UNPACKED_AT_MOST, failed)
        }
        return dest
    }

    /**
     * What it means that writing to [folder] [failed]: the same at every try ([QnetLoadRefusal.LoadStopped]) when the folder is not there, may
     * not be written or has no room for [needs] bytes, as the folder itself says; else [failed], which may pass. The exception's own words are
     * the system's, in its language, so they are not read.
     */
    internal fun unpackingStopped(
        folder: File,
        needs: Long,
        failed: Exception,
    ): Exception = if (folder.canWrite() && folder.usableSpace >= needs) failed else QnetLoadRefusal.LoadStopped(failed)

    /**
     * Whether this process can hold [LOAD_DESCRIPTORS] more descriptors right now: that many are opened at once on a file every
     * host has, then closed. The extraction and the load hold a few at once.
     */
    private fun descriptorsAreFree(): Boolean {
        val there = File("/dev/null").takeIf { it.exists() } ?: File(System.getProperty("java.home"), "release")
        val held = ArrayList<java.io.RandomAccessFile>(LOAD_DESCRIPTORS)
        return try {
            repeat(LOAD_DESCRIPTORS) { held += java.io.RandomAccessFile(there, "r") }
            true
        } catch (_: java.io.IOException) {
            false
        } finally {
            for (one in held) {
                try {
                    one.close()
                } catch (_: java.io.IOException) {
                    // closing a read-only descriptor: nothing to report
                }
            }
        }
    }

    private const val LOAD_DESCRIPTORS = 8

    /** More than the library's file takes on any host. */
    private const val UNPACKED_AT_MOST = 4L * 1024 * 1024
}
