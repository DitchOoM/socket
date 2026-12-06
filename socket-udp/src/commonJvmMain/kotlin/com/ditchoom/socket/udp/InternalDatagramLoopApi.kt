package com.ditchoom.socket.udp

/**
 * Marks the non-suspending send ([NonSuspendingConnectedSend], [NonSuspendingAddressedSend]) the QUIC transport in
 * this library drives from its own loop. It is public only because the QUIC module is a separate module; its shape
 * will change without notice, so nothing outside this library may use it.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the socket library's transports; it changes without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
annotation class InternalDatagramLoopApi
