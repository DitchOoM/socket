package com.ditchoom.udp

/**
 * Marks what the QUIC transport in this library takes from this module: on the JVM and Android the pinned `connect`,
 * [DatagramSocketPin], `hostOsSockAddrLayout` and `jvmSendErrorOf`; on every platform the platform's engines and their addresses
 * ([EncodedSockAddr], [SockAddrLayout]), and implementing [DatagramEngine], [DatagramLoops] and what they answer. It is public only because the
 * QUIC module is a separate module; its shape will change without notice, so nothing outside this library may use it.
 *
 * What a protocol's own machine uses ([DatagramEngines], [DatagramEngine], [DatagramLoops], [DatagramLoop], [LinkSpec] and their options) is
 * marked [com.ditchoom.sansio.EngineApi].
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the socket library's transports; it changes without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
annotation class InternalDatagramLoopApi
