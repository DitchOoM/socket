@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.anotherLinkMayDo
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerLane
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a connection's reads tell a recording: [Off] for every connection nobody records (a call that does nothing, no allocation),
 * [On] for one a `RecordingNetwork` opened. The one place every engine's bytes pass is its [TcpReads], so the tap sits there and no
 * engine has a second copy path.
 */
internal sealed interface TcpTap {
    /** [bytes] arrived from the link; their position does not move. */
    fun arrived(bytes: ReadBuffer)

    /** The app's sends handed [count] bytes to the link. */
    fun sent(count: Long)

    /** The reads of the link were closed, with [end] as they saw the link end. */
    fun ended(end: End)

    object Off : TcpTap {
        override fun arrived(bytes: ReadBuffer) = Unit

        override fun sent(count: Long) = Unit

        override fun ended(end: End) = Unit
    }

    @OptIn(ExperimentalAtomicApi::class)
    class On(
        private val lane: LayerLane,
    ) : TcpTap {
        private val told = AtomicBoolean(false)

        override fun arrived(bytes: ReadBuffer) = lane.tell(TcpWire.READ, bytes, bytes.remaining().toLong())

        override fun sent(count: Long) = lane.tell(TcpWire.WRITE, count)

        override fun ended(end: End) {
            if (told.compareAndSet(
                    expectedValue = false,
                    newValue = true,
                )
            ) {
                connectionEndOf(end).let { lane.tell(TcpWire.END, it.code, it.detail) }
            }
        }
    }
}

/** How a recording names the [end] a link's reads saw. */
internal fun connectionEndOf(end: End): ConnectionEnd =
    when (end) {
        End.PeerFinished -> ConnectionEnd.PeerFinished
        is End.PeerReset, is End.PeerClosed -> ConnectionEnd.PeerReset
        is End.Lost -> if (end.anotherLinkMayDo) ConnectionEnd.Lost(end.why) else ConnectionEnd.LostForGood(end.why)
        is End.WeClosed, End.WeFinished, is End.WeReset -> ConnectionEnd.WeClosed
        else -> ConnectionEnd.Other
    }
