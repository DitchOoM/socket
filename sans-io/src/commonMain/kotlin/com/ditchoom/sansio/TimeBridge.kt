@file:OptIn(ExperimentalTime::class)

package com.ditchoom.sansio

import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private val ORIGIN: Instant = Instant.fromEpochSeconds(0)

/**
 * This reading of a host's clock as an [Instant], for a core that speaks `kotlin.time.Instant` (the clock a driver turns the host by
 * has no calendar origin: zero maps to the Unix epoch). Only differences and order mean anything, and `now.toInstant().toNanos()`
 * is `now` again.
 */
@ExperimentalSansIoApi
public fun Nanos.toInstant(): Instant = ORIGIN + raw.nanoseconds

/** The host clock reading that [toInstant] maps to this [Instant]. */
@ExperimentalSansIoApi
public fun Instant.toNanos(): Nanos = Nanos((this - ORIGIN).inWholeNanoseconds)
