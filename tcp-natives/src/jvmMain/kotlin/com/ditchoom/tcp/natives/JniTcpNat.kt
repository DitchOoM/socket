package com.ditchoom.tcp.natives

/**
 * `libditchoom_tcpnat` over JNI (`src/tcpnat/tcpnat_jni.c`): JDK 17 to 20, and the descriptor lookup of every JDK. Every method
 * is bound by `RegisterNatives` when the library loads, so a name or descriptor that disagrees with the C is reported by
 * [TcpNatLibrary.jni] and not found at a call. Reach it through [TcpNatLibrary.jni].
 */
@InternalTcpNatApi
object JniTcpNat : TcpNat {
    /** The natives the library could not bind to a declaration here, comma separated; empty when every one bound. */
    @JvmStatic external fun loadReport(): String

    @JvmStatic external fun abiVersion(): Int

    @JvmStatic external fun fdOf0(channel: Any): Int

    @JvmStatic external fun setUnsentLowat0(
        fd: Int,
        bytes: Int,
    ): Int

    @JvmStatic external fun putOnInterface0(
        fd: Int,
        index: Int,
    ): Int

    @JvmStatic external fun unsentLowat0(fd: Int): Long

    @JvmStatic external fun unsent0(fd: Int): Long

    @JvmStatic external fun strerror0(
        err: Int,
        into: java.nio.ByteBuffer,
        len: Int,
    ): Int

    @JvmStatic external fun roundTripNanos0(fd: Int): Long

    override val backend: TcpNat.Backend get() = TcpNat.Backend.Jni

    override fun fdOf(channel: Any): Int = fdOf0(channel)

    override fun setUnsentLowat(
        fd: Int,
        bytes: Int,
    ): Int = setUnsentLowat0(fd, bytes)

    override fun putOnInterface(
        fd: Int,
        index: Int,
    ): Int = putOnInterface0(fd, index)

    override fun unsentLowat(fd: Int): Long = unsentLowat0(fd)

    override fun unsent(fd: Int): Long = unsent0(fd)

    override fun strerror(
        errno: Int,
        into: java.nio.ByteBuffer,
    ): Int = strerror0(errno, into, into.remaining())

    override fun roundTripNanos(fd: Int): Long = roundTripNanos0(fd)
}
