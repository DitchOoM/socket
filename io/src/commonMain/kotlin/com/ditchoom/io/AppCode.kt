package com.ditchoom.io

/**
 * What the app's own code (a decoder, a framing, a link, a receiver) threw while a connection's thread ran it, as the exception its one
 * operation fails with: [thrown] itself when it is an `Exception`, an [AppCodeError] around it when it is an `Error`, such as a `TODO()`, an
 * assertion or a class that is not there. The other connections of that thread are none of its business.
 *
 * An `Error` of the machine (out of memory, out of stack) is thrown on: what runs here cannot say what is left standing after it.
 */
@InternalIoApi
fun containedAppThrow(thrown: Throwable): Exception = if (isMachineError(thrown)) throw thrown else appThrow(thrown)

/** [containedAppThrow] that also answers the machine's own failure, for who tells a caller first and throws it on after. */
@InternalIoApi
fun appThrow(thrown: Throwable): Exception = if (thrown is Exception) thrown else AppCodeError(thrown)

/** What the app's code really threw, where [containedAppThrow] made this. */
@InternalIoApi
fun Exception.asTheAppThrewIt(): Throwable = if (this is AppCodeError) thrown else this

/** An `Error` of the app's own code, told where only an exception can be: [thrown] is what it threw. */
@InternalIoApi
class AppCodeError(
    val thrown: Throwable,
) : RuntimeException(thrown)

/** Whether [thrown] is the machine's own failure: a JVM's `VirtualMachineError`, a native runtime that is out of memory. */
internal expect fun isMachineError(thrown: Throwable): Boolean
