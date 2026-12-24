@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest

/**
 * What a loop waits with, made by [open] when the loop's thread calls [make]: it may load a library and it opens descriptors, which no caller of
 * a public function waits for. Every call but [wake] is the loop thread's, after [make]. Other threads wake only a loop that sleeps, and it
 * published that after it made its poller. Before [make], and where it threw, there is nothing to wait with ([NothingYet]) and nothing to close.
 */
internal class LateWaiting(
    private val open: () -> LoopWaiting,
) : LoopWaiting,
    Poller {
    private var made: LoopWaiting = NothingYet

    fun make() {
        made = open()
    }

    override val poller: Poller get() = this

    override fun refOf(link: DatagramLink): SeatRef = made.refOf(link)

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer = made.poller.add(socket, token)

    override fun remove(token: Int) = made.poller.remove(token)

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = made.poller.interest(token, write)

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = made.poller.await(until, ready, now)

    override fun wake() = made.poller.wake()

    override fun close() = made.poller.close()
}

/** No poller: it takes no link, and nothing sleeps in it. */
private object NothingYet : LoopWaiting, Poller {
    override val poller: Poller get() = this

    override fun refOf(link: DatagramLink): SeatRef = SeatRef.NotHere

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer = PollerAnswer.Taken

    override fun remove(token: Int) = Unit

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = PollerAnswer.Taken

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = WakeCause.Woken

    override fun wake() = Unit

    override fun close() = Unit
}
