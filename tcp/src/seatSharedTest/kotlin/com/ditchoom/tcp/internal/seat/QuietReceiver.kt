@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.testkit.FakeTcpConnection

private object Still : Clock {
    override fun now(): Nanos = Nanos(0L)

    override suspend fun sleepUntil(time: Nanos) = Unit
}

/** A receiver that answers nothing and tells nobody, for a test of who has the reads. */
internal fun quietReceiver(): FrameFeed<Tick> {
    val codec = TickCodec()
    return FrameFeed(
        decoder = codec,
        framing = codec,
        maxFrameBytes = 64.bytes,
        handler = { _, _ -> },
        link = FakeTcpConnection().connection,
        memory = BufferFactory.Default,
        clock = Still,
        replyCap = 64.bytes,
        heldBoundNanos = Long.MAX_VALUE,
        watch = { _, _ -> },
        sent = { },
        received = { },
        failed = { },
    )
}
