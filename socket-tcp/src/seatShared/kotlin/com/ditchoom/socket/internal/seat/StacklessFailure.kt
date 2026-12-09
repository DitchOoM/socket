package com.ditchoom.socket.internal.seat

/**
 * A failure that is a plain signal (a deadline passed): where the platform lets it, it carries no stack trace, so
 * throwing it costs no walk of the stack.
 */
internal expect open class StacklessFailure() : RuntimeException
