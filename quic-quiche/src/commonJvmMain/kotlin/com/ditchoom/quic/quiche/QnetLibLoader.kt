package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicRefusedException
import java.nio.file.Files

/**
 * `libditchoom_qnet`, the network I/O library (`src/qnet`), loaded once per process by [JniNetShim]. It is a library of its
 * own: it links neither quiche nor the JNI shim, so loading it loads nothing else.
 *
 * Android: `System.loadLibrary` (from the APK).
 * JVM: extracts from the classpath to a temporary directory, then `System.load`.
 */
internal object QnetLibLoader {
    // Not the initialiser: a class that failed to initialise never answers the refusal again, only NoClassDefFoundError.
    private val loaded by lazy { loadQnet() }

    /** Returns once the library is loaded; throws [QuicRefusedException] when the host's natives are not on the classpath. */
    fun load() = loaded

    private fun loadQnet() {
        try {
            System.loadLibrary(HostNatives.QNET_LIBRARY)
            return
        } catch (absent: UnsatisfiedLinkError) {
            // An APK carries its libraries; no artifact on a classpath can bring them.
            if (System.getProperty("java.vm.name") == "Dalvik") throw absent
        }

        val resource = HostNatives.ofThisJvm().qnetOnClasspath()
        val dir = Files.createTempDirectory("ditchoom-qnet").toFile().apply { deleteOnExit() }
        System.load(NativeLibLoader.extract(dir, resource).absolutePath)
    }
}
