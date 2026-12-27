package com.ditchoom.address

/** For the other modules of this library, which read a host in place as [Host.parse] does and make a [SocketAddress] of a platform's own. No promise is made about it. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "This is for this library's own modules.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
public annotation class InternalAddressApi
