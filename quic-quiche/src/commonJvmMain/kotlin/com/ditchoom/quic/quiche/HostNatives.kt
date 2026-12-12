package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusal.Platform.NativesMissing
import com.ditchoom.quic.QuicRefusedException

/**
 * A host quiche is built for: its libraries as classpath resources, which the artifact [missing] names brings. Windows
 * has one library, the shim, with quiche linked into it. Beside quiche's, a Linux or macOS host carries [qnet], the
 * network I/O library of its own (Windows runs the JDK stack and has none).
 */
internal enum class HostNatives(
    private val directory: String,
    private val files: LibraryFiles,
    private val missing: NativesMissing,
) {
    LinuxX64("linux-x64", LibraryFiles.So, NativesMissing.LinuxX64),
    LinuxArm64("linux-arm64", LibraryFiles.So, NativesMissing.LinuxArm64),
    MacosX64("macos-x64", LibraryFiles.Dylib, NativesMissing.MacosX64),
    MacosArm64("macos-arm64", LibraryFiles.Dylib, NativesMissing.MacosArm64),
    WindowsX64("windows-x64", LibraryFiles.Dll, NativesMissing.WindowsX64),
    ;

    /** The library that exports quiche's C API. */
    val engine: String
        get() =
            when (files) {
                LibraryFiles.So, LibraryFiles.Dylib -> resource(QuicheNativeNames.engine())
                LibraryFiles.Dll -> shim
            }

    /** The JNI shim, which finds [engine] beside itself. */
    val shim: String get() = resource(QuicheNativeNames.shim())

    /** The network I/O library (`qnet`): the one file, which links neither quiche nor BoringSSL. Not built for Windows. */
    val qnet: String get() = resource(QNET_LIBRARY)

    /** [qnet], or the refusal that names the artifact to add when it is not on the classpath. */
    fun qnetOnClasspath(): String {
        val resource = qnet
        if (HostNatives::class.java.classLoader?.getResource(resource) == null) throw QuicRefusedException(missing)
        return resource
    }

    /** This host, its libraries on the classpath; or the refusal that names the artifact to add. */
    fun onClasspath(): HostNatives {
        if (HostNatives::class.java.classLoader?.getResource(engine) == null) throw QuicRefusedException(missing)
        return this
    }

    private fun resource(library: String): String = "META-INF/native/$directory/${files.prefix}$library.${files.extension}"

    /** How a host names a library's file. */
    private enum class LibraryFiles(
        val prefix: String,
        val extension: String,
    ) {
        So("lib", "so"),
        Dylib("lib", "dylib"),
        Dll("", "dll"),
    }

    companion object {
        /** The file-name stem of the network I/O library, on a JVM and in an Android APK. The simulation does not rename it. */
        const val QNET_LIBRARY = "ditchoom_qnet"

        /** The host this JVM runs on, or [QuicRefusal.Platform.NoQuic] where quiche is not built for it. */
        fun ofThisJvm(): HostNatives = of(System.getProperty("os.name"), System.getProperty("os.arch"))

        /** The host a JVM names [osName] and [osArch]. */
        fun of(
            osName: String,
            osArch: String,
        ): HostNatives {
            val os = osName.lowercase()
            val x64 = osArch.lowercase() in setOf("amd64", "x86_64")
            val arm64 = osArch.lowercase() in setOf("aarch64", "arm64")
            return when {
                "linux" in os && x64 -> LinuxX64
                "linux" in os && arm64 -> LinuxArm64
                ("mac" in os || "darwin" in os) && x64 -> MacosX64
                ("mac" in os || "darwin" in os) && arm64 -> MacosArm64
                "windows" in os && x64 -> WindowsX64
                else -> throw QuicRefusedException(QuicRefusal.Platform.NoQuic)
            }
        }
    }
}
