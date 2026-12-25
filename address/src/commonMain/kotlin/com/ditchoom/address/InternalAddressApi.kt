package com.ditchoom.address

/** For the other modules of this library, which read a host in place as [Host.parse] does. No promise is made about it. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "The host rules over octets are for this library's own modules.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
public annotation class InternalAddressApi
