@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.LOAD_DESCRIPTORS
import com.ditchoom.io.descriptorsAreFree
import com.ditchoom.quic.QuicRefusedException
import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * The quiche JNI shim, loaded once per process.
 *
 * Android: `System.loadLibrary` (from the APK).
 * JVM: extracts from the classpath to a temporary directory, then `System.load`.
 */
internal object NativeLibLoader {
    // Not the initialiser: a class that failed to initialise never answers the refusal again, only NoClassDefFoundError.
    private val loaded by lazy { loadShim() }

    /** Returns once the shim is loaded; throws [QuicRefusedException] when the host's natives are not on the classpath. */
    fun load() = loaded

    private fun loadShim() {
        try {
            // The shim DT_NEEDEDs the engine library; load it first so the shim resolves against the sibling
            // copy in the APK nativeLibraryDir (older Android linkers don't auto-resolve transitive
            // NEEDED from the app lib dir). No-op on a JVM (no such lib on java.library.path).
            try {
                System.loadLibrary(QuicheNativeNames.engine())
            } catch (_: UnsatisfiedLinkError) {
            }
            System.loadLibrary(QuicheNativeNames.shim())
            return
        } catch (absent: UnsatisfiedLinkError) {
            // An APK carries its libraries; no artifact on a classpath can bring them.
            if (System.getProperty("java.vm.name") == "Dalvik") throw absent
        }

        val host = HostNatives.ofThisJvm().onClasspath()
        // A load begins only with room for what it opens. Without it, a failure that passes: the next caller loads.
        if (!descriptorsAreFree(LOAD_DESCRIPTORS)) throw java.io.IOException("too few free descriptors to load ${host.shim}")
        val dir = Files.createTempDirectory("quiche").toFile().apply { deleteOnExit() }
        // The shim finds the engine library in its own directory: RUNPATH $ORIGIN on Linux, @loader_path on macOS.
        if (host.engine != host.shim) extract(dir, host.engine)
        System.load(extract(dir, host.shim).absolutePath)
    }

    internal fun extract(
        dir: File,
        resource: String,
    ): File {
        val name = resource.substringAfterLast('/')
        val dest = File(dir, name).apply { deleteOnExit() }
        val stream =
            NativeLibLoader::class.java.classLoader?.getResourceAsStream(resource)
                ?: error("Not found on the classpath: $resource")
        Channels.newChannel(stream).use { src ->
            FileChannel.open(dest.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { dst ->
                dst.transferFrom(src, 0, Long.MAX_VALUE)
            }
        }
        return dest
    }
}
