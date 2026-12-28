package com.ditchoom.transport.network

import kotlin.time.TimeSource

private val origin = TimeSource.Monotonic.markNow()

/** Nothing is claimed on this platform, and it has no clock that is known to count a sleep. */
internal actual fun sleeplessNanos(): Long = origin.elapsedNow().inWholeNanoseconds
