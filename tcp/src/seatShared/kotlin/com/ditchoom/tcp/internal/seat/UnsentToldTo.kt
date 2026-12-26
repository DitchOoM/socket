@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.TcpReads
import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration.Companion.nanoseconds

/** What the limit tells, told to the observer of [reads] when one watches. */
internal class UnsentToldTo(
    private val reads: TcpReads,
) : UnsentTold {
    override val watched: Boolean get() = reads.watched

    override fun moved(
        limit: Long,
        rate: Long,
        absenceNanos: Long,
    ) = reads.unsentLimitMoved(limit, rate, absenceNanos.nanoseconds)

    override fun waited(
        unsent: Long,
        limit: Long,
    ) = reads.unsentWait(unsent, limit)

    override fun seen(unsent: Long) = reads.unsentSeen(unsent)
}
