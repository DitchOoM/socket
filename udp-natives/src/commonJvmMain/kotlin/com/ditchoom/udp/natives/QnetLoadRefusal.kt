package com.ditchoom.udp.natives

/**
 * Why `libditchoom_qnet` could not be made ready: raised at load, before any call, so a packaging or version mistake
 * names itself and does not wait for the first call to fail. A binding that is not the one the library was built for
 * fails here, never at a call that would return garbage.
 */
@InternalQnetApi
sealed class QnetLoadRefusal(
    cause: Throwable? = null,
) : IllegalStateException("", cause) {
    abstract override val message: String

    /** The binding that found the problem. */
    enum class Binding { Jni, Ffm }

    /** This host has no `qnet` (Windows runs the JDK stack), or is not a host the library is built for. */
    class NoQnetForHost(
        val osName: String,
        val osArch: String,
    ) : QnetLoadRefusal() {
        override val message: String get() = "qnet is not built for $osName on $osArch"
    }

    /** [resource] is not on the classpath: the artifact that carries this [host]'s library was not added. */
    class LibraryAbsent(
        val host: QnetHost,
        val resource: String,
    ) : QnetLoadRefusal() {
        override val message: String
            get() =
                "libditchoom_qnet for ${host.directory} is not on the classpath ($resource); " +
                    "add the udp-natives-${host.directory} artifact"
    }

    /** The platform's loader refused the file at [library]: a packaging bug, or a library for another platform. */
    class LibraryUnloadable(
        val library: String,
        cause: Throwable,
    ) : QnetLoadRefusal(cause) {
        override val message: String get() = "libditchoom_qnet does not load from $library: ${cause?.message}"
    }

    /**
     * The library does not carry what this [binding] expects of it: each of [missing] is a function it does not export
     * (FFM), or a native method it could not bind to the Kotlin declaration of that name and signature (JNI).
     */
    class MissingSymbol(
        val missing: List<String>,
        val binding: Binding,
    ) : QnetLoadRefusal() {
        override val message: String
            get() =
                "libditchoom_qnet does not carry ${missing.joinToString()} for its $binding binding: the library and the binding are " +
                    "from different builds"

        constructor(symbol: String, binding: Binding) : this(listOf(symbol), binding)

        /** The first of [missing]. */
        val symbol: String get() = missing.first()
    }

    /** The library's exported surface is version [actual]; this binding was written for [expected]. */
    class AbiMismatch(
        val expected: Int,
        val actual: Int,
    ) : QnetLoadRefusal() {
        override val message: String get() = "libditchoom_qnet has ABI version $actual; this binding needs $expected"
    }
}
