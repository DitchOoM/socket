package com.ditchoom.tcp.natives

/**
 * The calls on a TCP connection's descriptor that Java cannot make, over whichever binding the runtime uses ([Backend]).
 * Integers only: a negative answer of the three calls that return one is a negated `TN_E*` code of the library.
 */
@InternalTcpNatApi
interface TcpNat {
    enum class Backend { Jni, Ffm }

    val backend: Backend

    /** The descriptor of a `java.nio.channels.SocketChannel`, or -1 when [channel] is not one this JVM exposes it for. */
    fun fdOf(channel: Any): Int

    /** `TCP_NOTSENT_LOWAT` to [bytes]: 0, or a negated error. */
    fun setUnsentLowat(
        fd: Int,
        bytes: Int,
    ): Int

    /** The unconnected socket on the interface numbered [index] and on no other: 0, or a negated error. */
    fun putOnInterface(
        fd: Int,
        index: Int,
    ): Int

    /** The `TCP_NOTSENT_LOWAT` now, or a negated error. */
    fun unsentLowat(fd: Int): Long

    /** The bytes in the kernel's send queue never sent, or a negated error. */
    fun unsent(fd: Int): Long

    /**
     * `strerror_r(errno)` in this process's libc and locale, written into [into] (a direct buffer, from its position, at most its
     * remaining bytes with the NUL): the number of bytes of text, or a negated error. The text is in the platform's encoding
     * (`sun.jnu.encoding`), the one the JDK decodes the same call with.
     */
    fun strerror(
        errno: Int,
        into: java.nio.ByteBuffer,
    ): Int

    /** The smoothed round trip in nanoseconds, 0 when unknown. */
    fun roundTripNanos(fd: Int): Long
}
