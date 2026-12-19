@file:OptIn(
    InternalIoApi::class,
    ExperimentalSansIoApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalForeignApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.udp.proof

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.udp.PosixDatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpBatching
import com.ditchoom.udp.loopback4
import com.ditchoom.udp.openOn
import com.ditchoom.udp.specOf
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import platform.posix.CLOCK_MONOTONIC
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.clock_gettime
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.timespec

private const val MS = 1_000_000L

private fun monotonic(): Long =
    memScoped {
        val now = alloc<timespec>()
        clock_gettime(CLOCK_MONOTONIC, now.ptr)
        now.tv_sec * 1_000_000_000L + now.tv_nsec
    }

/**
 * Real loopback sockets from the epoll engine, on the real clock: the machines' own times are what the `poll` waits for, and with none
 * asked for it waits on the sockets alone. [boundMillis] is only the longest a wait may be before the test is failed for hanging; no
 * test depends on reaching it.
 */
internal class EpollLoopbackProofNetwork(
    private val boundMillis: Int = 30_000,
) : ProofNetwork {
    private val engine = PosixDatagramEngine(BufferFactory.deterministic())
    private val links = ArrayList<DatagramLink>()
    private val start = monotonic()

    override val factory: BufferFactory = BufferFactory.deterministic()

    override fun endpoint(wanted: PeerKey): Endpoint {
        val opened = openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest))
        links += opened.link
        return Endpoint(opened.link, opened.local)
    }

    override val now: Nanos get() = Nanos(monotonic() - start)

    override fun run(
        hosts: List<DatagramHost>,
        done: () -> Boolean,
    ): Boolean {
        val deadline = monotonic() + boundMillis * MS
        while (true) {
            var wake = DatagramWake.Idle
            for (host in hosts) wake = wake.earlier(host.turn(now))
            if (done()) return true
            val awaitingRoom = hosts.any { it.awaitingRoom }
            val untilWake = wake.fold({ boundMillis.toLong() }, { maxOf(1L, (it.raw - now.raw) / MS + 1) })
            waitOnSockets(awaitingRoom, minOf(untilWake, boundMillis.toLong()).toInt())
            if (monotonic() > deadline) return done()
        }
    }

    private fun waitOnSockets(
        awaitingRoom: Boolean,
        millis: Int,
    ) = memScoped {
        val fds = allocArray<pollfd>(links.size)
        for ((i, link) in links.withIndex()) {
            fds[i].fd = (link.waits as LinkWaits.Readiness).fd
            fds[i].events = (POLLIN or (if (awaitingRoom) POLLOUT else 0) or POLLERR or POLLHUP).convert()
        }
        poll(fds, links.size.convert(), millis)
    }

    override fun close() {
        links.forEach { it.close() }
    }
}

internal class EpollLoopbackStunIceTests : StunIceContract() {
    override fun network(): ProofNetwork = EpollLoopbackProofNetwork()
}
