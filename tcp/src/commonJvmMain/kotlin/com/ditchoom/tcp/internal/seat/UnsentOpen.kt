@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NoLimitReason
import com.ditchoom.transport.SocketReads
import java.nio.channels.SocketChannel
import kotlin.time.Duration.Companion.nanoseconds

/** What opening a [SocketChannel]'s unsent calls came to: the calls, or the reason there are none. */
internal sealed interface UnsentOpened {
    /** [socket] makes the calls; [counted] is true on Darwin, where the kernel only moves the writable event. */
    class Ready(
        val socket: UnsentSocket,
        val counted: Boolean,
    ) : UnsentOpened

    class Refused(
        val why: NoLimitReason,
    ) : UnsentOpened
}

/**
 * Opens the calls on [channel]'s descriptor for this platform: the natives of `tcp-natives` on a JVM, `android.system.Os` on
 * Android. A platform without them answers [UnsentOpened.Refused], never throws.
 */
internal expect fun openUnsentSocket(channel: SocketChannel): UnsentOpened

/** The limit of [channel]'s connection, whose reads [reads] tell the observer; the platform's own behaviour when it cannot be had. */
internal fun unsentLimitOf(
    channel: SocketChannel,
    reads: SocketReads,
): UnsentLimit =
    when (val opened = openUnsentSocket(channel)) {
        is UnsentOpened.Refused -> {
            reads.limitUnavailable(opened.why)
            UnsentLimit.PlatformKept(opened.why)
        }
        is UnsentOpened.Ready -> {
            val told = UnsentToldTo(reads)
            if (opened.counted) {
                UnsentLimit.Counted(UnsentRule(), opened.socket, told)
            } else {
                UnsentLimit.KernelKept(UnsentRule(), opened.socket, told)
            }
        }
    }

/** What the limit tells, told to the observer of [reads] when one watches. */
private class UnsentToldTo(
    private val reads: SocketReads,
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
