package com.ditchoom.udp.natives

/**
 * Why `libditchoom_qnet` could not be made ready: raised at load, before any call, so a packaging or version mistake
 * names itself and does not wait for the first call to fail. A binding that is not the one the library was built for
 * fails here, never at a call that would return garbage.
 *
 * Either [Lasting], the same at every try, which whoever loads may keep, or [MayPass], which nobody keeps.
 */
@InternalQnetApi
sealed class QnetLoadRefusal(
    cause: Throwable? = null,
) : IllegalStateException("", cause) {
    abstract override val message: String

    /** The host, the classpath or the library is not what the binding needs, and will not be while this process runs. */
    sealed class Lasting : QnetLoadRefusal {
        constructor() : super()

        constructor(cause: Throwable) : super(cause)
    }

    /** The binding that found the problem. */
    enum class Binding { Jni, Ffm }

    /** This host has no `qnet` (Windows runs the JDK stack), or is not a host the library is built for. */
    class NoQnetForHost(
        val osName: String,
        val osArch: String,
    ) : Lasting() {
        override val message: String get() = "qnet is not built for $osName on $osArch"
    }

    /** [resource] is not on the classpath: the artifact that carries this [host]'s library was not added. */
    class LibraryAbsent(
        val host: QnetHost,
        val resource: String,
    ) : Lasting() {
        override val message: String
            get() =
                "libditchoom_qnet for ${host.directory} is not on the classpath ($resource); " +
                    "add the udp-natives-${host.directory} artifact"
    }

    /** The platform's loader refused the file at [library]: a packaging bug, or a library for another platform. */
    class LibraryUnloadable(
        val library: String,
        cause: Throwable,
    ) : Lasting(cause) {
        override val message: String get() = "libditchoom_qnet does not load from $library: ${cause?.message}"
    }

    /**
     * The library does not carry what this [binding] expects of it: each of [missing] is a function it does not export
     * (FFM), or a native method it could not bind to the Kotlin declaration of that name and signature (JNI).
     */
    class MissingSymbol(
        val missing: List<String>,
        val binding: Binding,
    ) : Lasting() {
        override val message: String
            get() =
                "libditchoom_qnet does not carry ${missing.joinToString()} for its $binding binding: the library and the binding are " +
                    "from different builds"

        constructor(symbol: String, binding: Binding) : this(listOf(symbol), binding)

        /** The first of [missing]. */
        val symbol: String get() = missing.first()
    }

    /**
     * The runtime stopped the load before the library could say anything: native access not granted (`--illegal-native-access=deny`), an APK
     * without it, a binding class whose initialiser failed; or the library cannot be unpacked: a temporary folder that is read-only, not to be
     * written or full, or a cause that may pass and stopped every load of several in a row. [cause] is what was thrown.
     */
    class LoadStopped(
        cause: Throwable,
    ) : Lasting(cause) {
        override val message: String get() = "libditchoom_qnet could not be loaded: $cause"
    }

    /** The load needed something the process may have at the next try: a free descriptor. [cause] is what was thrown. */
    class MayPass(
        cause: Throwable,
    ) : QnetLoadRefusal(cause) {
        override val message: String get() = "libditchoom_qnet could not be loaded this time: $cause"
    }

    /** The library's exported surface is version [actual]; this binding was written for [expected]. */
    class AbiMismatch(
        val expected: Int,
        val actual: Int,
    ) : Lasting() {
        override val message: String get() = "libditchoom_qnet has ABI version $actual; this binding needs $expected"
    }
}
