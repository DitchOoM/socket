package com.ditchoom.socket.quic

import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * The quiche JNI shim, loaded once per process when this object is first used: the JVM runs an initialiser once,
 * under its own class-initialisation guard.
 *
 * Android: `System.loadLibrary` (from the APK).
 * JVM: extracts from the JAR to a temporary directory, then `System.load`.
 */
internal object NativeLibLoader {
    init {
        loadShim()
    }

    /** Returns once the shim is loaded; the load itself is this object's initialiser. */
    fun load() = Unit

    private fun loadShim() {
        val engine = QuicheNativeNames.engine()
        val shim = QuicheNativeNames.shim()
        // Android
        try {
            // The shim DT_NEEDEDs the engine library; load it first so the shim resolves against the sibling
            // copy in the APK nativeLibraryDir (older Android linkers don't auto-resolve transitive
            // NEEDED from the app lib dir). No-op on a JVM (no such lib on java.library.path).
            try {
                System.loadLibrary(engine)
            } catch (_: UnsatisfiedLinkError) {
            }
            System.loadLibrary(shim)
            return
        } catch (_: UnsatisfiedLinkError) {
        }

        val os =
            System.getProperty("os.name").lowercase().let {
                when {
                    "linux" in it -> "linux"
                    "mac" in it || "darwin" in it -> "macos"
                    "windows" in it -> "windows"
                    else -> error("Unsupported OS: $it")
                }
            }
        val arch =
            System.getProperty("os.arch").lowercase().let {
                when (it) {
                    "amd64", "x86_64" -> "x64"
                    "aarch64", "arm64" -> "arm64"
                    else -> error("Unsupported arch: $it")
                }
            }
        val dir = Files.createTempDirectory("quiche").toFile().apply { deleteOnExit() }

        // The thin JNI shim DT_NEEDEDs the self-contained engine library, so extract that base lib
        // into the SAME dir first — the shim then resolves it via RUNPATH $ORIGIN (Linux) / @loader_path
        // (macOS). Every non-Windows classifier ships it (same invariant the JDK 21+ FFM loader relies on);
        // a missing resource is a packaging bug and extract() fails loudly. Windows ships a single
        // self-contained shim DLL with no separate base lib.
        if (os == "linux") extract(dir, "META-INF/native/linux-$arch/lib$engine.so")
        if (os == "macos") extract(dir, "META-INF/native/macos-$arch/lib$engine.dylib")

        val jni =
            when (os) {
                "linux" -> extract(dir, "META-INF/native/linux-$arch/lib$shim.so")
                "macos" -> extract(dir, "META-INF/native/macos-$arch/lib$shim.dylib")
                "windows" -> extract(dir, "META-INF/native/windows-$arch/$shim.dll")
                else -> error("Unsupported OS: $os")
            }
        System.load(jni.absolutePath)
    }

    private fun extract(
        dir: File,
        resource: String,
    ): File {
        val name = resource.substringAfterLast('/')
        val dest = File(dir, name).apply { deleteOnExit() }
        val stream =
            NativeLibLoader::class.java.classLoader?.getResourceAsStream(resource)
                ?: error("Not found in JAR: $resource")
        Channels.newChannel(stream).use { src ->
            FileChannel.open(dest.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { dst ->
                dst.transferFrom(src, 0, Long.MAX_VALUE)
            }
        }
        return dest
    }
}
