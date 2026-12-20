@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.bytes
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.drive
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Transport

/** A [Transport] whose one link is a [ScriptedLink]: the session runs on the library's own pump, against a peer the test scripts. */
public class ScriptedTransport(
    private val link: ScriptedLink,
    override val memory: BufferFactory = BufferFactory.managed(),
) : Transport {
    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): Failure = drive(link, session, clock, Limits.Default, READ_BYTES.bytes, memory)

    private companion object {
        const val READ_BYTES = 16 * 1024
    }
}
