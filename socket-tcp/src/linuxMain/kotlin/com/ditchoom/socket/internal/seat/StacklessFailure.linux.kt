package com.ditchoom.socket.internal.seat

/** Kotlin/Native fills the trace in the constructor; there is nothing to leave out. */
internal actual open class StacklessFailure actual constructor() : RuntimeException()
