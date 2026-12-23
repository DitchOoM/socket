package com.ditchoom.tcp.natives

/**
 * Why `libditchoom_tcpnat` could not be made ready: raised at load, before any call, so a packaging or version mistake names
 * itself. [artifact] is what the application adds to its runtime classpath, where adding something helps.
 */
@InternalTcpNatApi
sealed class TcpNatLoadRefusal(
    /** The Maven artifact that would bring the library, or null when no artifact does (an unsupported host, a bad build). */
    val artifact: String?,
    cause: Throwable? = null,
) : IllegalStateException("", cause) {
    abstract override val message: String

    /** This host has no tcpnat (Windows runs the JDK stack), or is not a host the library is built for. */
    class NoLibraryForHost(
        val osName: String,
        val osArch: String,
    ) : TcpNatLoadRefusal(null) {
        override val message: String get() = "tcpnat is not built for $osName on $osArch"
    }

    /** [resource] is not on the classpath: the artifact that carries this [host]'s library was not added. */
    class LibraryAbsent(
        val host: TcpNatHost,
        val resource: String,
    ) : TcpNatLoadRefusal(host.artifact) {
        override val message: String
            get() =
                "libditchoom_tcpnat for ${host.directory} is not on the classpath ($resource); " +
                    "add ${host.artifact} (or tcp-natives-all)"
    }

    /** The platform's loader refused the file at [library]: a packaging bug, or a library for another platform. */
    class LibraryUnloadable(
        val library: String,
        cause: Throwable,
    ) : TcpNatLoadRefusal(null, cause) {
        override val message: String get() = "libditchoom_tcpnat does not load from $library: ${cause?.message}"
    }

    /** Each of [missing] is a function the library does not export (FFM), or a native it could not bind (JNI). */
    class MissingSymbol(
        val missing: List<String>,
    ) : TcpNatLoadRefusal(null) {
        override val message: String
            get() = "libditchoom_tcpnat does not carry ${missing.joinToString()}: the library and the binding are from different builds"
    }

    /** The runtime does not let this program call native code (`--illegal-native-access=deny`), or a binding class did not link. [cause] is what it threw. */
    class LoadStopped(
        cause: Throwable,
    ) : TcpNatLoadRefusal(null, cause) {
        override val message: String get() = "libditchoom_tcpnat could not be loaded: $cause"
    }

    /** The library's exported surface is version [actual]; this binding was written for [expected]. */
    class AbiMismatch(
        val expected: Int,
        val actual: Int,
    ) : TcpNatLoadRefusal(null) {
        override val message: String get() = "libditchoom_tcpnat has ABI version $actual; this binding needs $expected"
    }
}
