@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.serving

import com.ditchoom.io.Clocks
import com.ditchoom.sansio.Clock
import kotlin.time.Instant

/** The clocks of a test whose owner lives in the time of its virtual link: a graceful end is counted there too, and the date stands still. */
internal fun Clock.asClocks(): Clocks = Clocks(this, Epoch)

private object Epoch : kotlin.time.Clock {
    override fun now(): Instant = Instant.fromEpochSeconds(0)
}
