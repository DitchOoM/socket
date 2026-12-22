package com.ditchoom.udp

/**
 * Marks what the QUIC transport in this library takes from this module: on the JVM and Android the pinned `connect`,
 * [DatagramSocketPin], `hostOsSockAddrLayout` and `jvmSendErrorOf`; on every platform the datagram engine's own vocabulary ([UdpBatching],
 * [LinkSpec], [DatagramEngine], [EncodedSockAddr]). It is public only because the QUIC module is a separate module; its shape
 * will change without notice, so nothing outside this library may use it.
 *
 * It goes at the beta from what an application's own machine needs, whose shape is settled: [DatagramEngines], [DatagramEngine], [DatagramLoops],
 * [DatagramLoop], [LinkSpec] and their options.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the socket library's transports; it changes without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
annotation class InternalDatagramLoopApi
