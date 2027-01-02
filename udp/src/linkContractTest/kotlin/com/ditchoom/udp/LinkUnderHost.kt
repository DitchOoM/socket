@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.transport.datagram.close
import kotlin.time.Duration

/** One link under a [DatagramHost], as every protocol has it, and what its machine was told. */
internal class LinkUnderHost(
    private val opened: Opened.Link,
    private val to: PeerKey = PeerKey.Unknown,
) : DatagramMachine {
    private val host = DatagramHost(this, linkTestFactory).also { it.add(opened.local, opened.link) }
    private var owed = 0

    val local: PeerKey get() = opened.local

    val heard = ArrayList<Int>()
    val refused = ArrayList<DatagramRefusal.PeerRefusal>()
    val lost = ArrayList<DatagramRefusal.LinkRefusal>()

    /** Whether the host still carries the link. */
    val carried: Boolean get() = host.linkCount == 1

    /** Returns when a datagram waits at the link's socket. */
    fun awaitReadable() {
        val waiter = waiterFor(opened.link)
        waiter.awaitReadable()
        waiter.close()
    }

    /** One turn that has nothing to send, [at] after the first. */
    fun turn(at: Duration = Duration.ZERO) {
        host.turn(Nanos(at.inWholeNanoseconds))
    }

    /** One turn that sends a datagram of [bytes] bytes. */
    fun send(bytes: Int = 1) {
        owed = bytes
        host.turn(Nanos(0))
    }

    fun close() = host.close(Nanos(0))

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        heard += d.payload.remaining()
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        refused += why
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        lost += why
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (owed == 0) return DatagramWake.Idle
        val room = out.buffer(PeerKey.Unknown)
        repeat(owed) { room.writeByte(1) }
        if (out.cut(to) == Put.Taken) owed = 0
        return DatagramWake.Idle
    }
}
