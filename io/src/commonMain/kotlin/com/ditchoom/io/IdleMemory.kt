package com.ditchoom.io

/** The one rule for how long a quiet connection of any transport keeps the memory it reads into. */
@InternalIoApi
object IdleMemory {
    /**
     * How long a connection reads nothing before its idle read memory goes back to its factory: five seconds. A request/response
     * connection, a UI's think time and a keep-alive burst all come back sooner than that and keep their memory (no allocation per
     * message); a connection idle longer than that holds nothing, so a fleet of idle ones shrinks within seconds.
     */
    const val KEPT_NANOS = 5_000_000_000L
}
