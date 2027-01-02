@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramRefusal.LinkRefusal.Broken
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal.Unreachable
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.QnetCodes
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A connected socket hands an ICMP answer to an earlier datagram to its next call, whichever that is. Every code the C layer has, on a
 * read and on a send, against what the machine above hears: a notice about the path leaves the link open, a failure
 * with no name leaves it open too, and only a socket that says that it is gone ends it.
 */
class QnetNoticeTests {
    /** What a machine hears of a code. */
    private sealed interface Hears {
        data object Nothing : Hears

        class Notice(
            val why: PeerRefusal,
        ) : Hears

        data object TheLinkEnd : Hears
    }

    private class Row(
        val name: String,
        val code: Int,
        val onARead: Hears,
        val onASend: Hears,
        /** On a send of a link of any peer, where the answer is one datagram's. */
        val toAnyPeer: Hears = onASend,
    ) {
        constructor(name: String, code: Int, both: Hears, toAnyPeer: Hears = both) : this(name, code, both, both, toAnyPeer)
    }

    private fun failed(why: Broken) = Hears.Notice(PeerRefusal.SendFailed(why))

    /** A read that failed for no reason the C layer names: the link is read again later. */
    private val unnamed = Hears.Nothing

    private val table =
        listOf(
            Row("EAGAIN", Qn.EAGAIN, Hears.Nothing),
            Row("EMSGSIZE", Qn.EMSGSIZE, Hears.Notice(PeerRefusal.TooLarge.LimitUnknown)),
            Row("ENETUNREACH, ENETDOWN", Qn.ENETUNREACH, Hears.Notice(Unreachable.Network)),
            Row("EHOSTUNREACH, EHOSTDOWN, ENONET", Qn.EHOSTUNREACH, Hears.Notice(Unreachable.Host)),
            Row("ECONNREFUSED", Qn.ECONNREFUSED, Hears.Notice(Unreachable.Port)),
            Row("ENOBUFS", Qn.ENOBUFS, Hears.Nothing),
            Row("EACCES", Qn.EACCES, Hears.Notice(PeerRefusal.NotPermitted)),
            Row("EBADF, ENOTSOCK", Qn.EBADF, Hears.TheLinkEnd),
            Row("EIO", Qn.EIO, onARead = unnamed, onASend = failed(Broken.Io)),
            Row("EADDRINUSE", Qn.EADDRINUSE, Hears.Notice(Unreachable.Interface)),
            Row("EADDRNOTAVAIL", Qn.EADDRNOTAVAIL, Hears.Notice(Unreachable.Interface)),
            Row("EAFNOSUPPORT", Qn.EAFNOSUPPORT, Hears.Notice(Unreachable.Interface)),
            Row("ENOMEM", Qn.ENOMEM, Hears.Nothing),
            // Linux says it to a send whose local address is gone; a read has no such meaning.
            Row(
                "EINVAL",
                Qn.EINVAL,
                onARead = unnamed,
                onASend = Hears.Notice(Unreachable.Interface),
                toAnyPeer = failed(Broken.Invalid),
            ),
            Row("ENOPROTOOPT", Qn.ENOPROTOOPT, Hears.Notice(Unreachable.Protocol)),
            Row("ENOSYS", Qn.ENOSYS, Hears.TheLinkEnd),
            // A packet filter's word on one datagram that leaves; no ICMP answer reads as it, so on a read it says nothing about the path.
            Row("EPERM", Qn.EPERM, onARead = unnamed, onASend = Hears.Notice(PeerRefusal.NotPermitted)),
            Row("EPIPE", Qn.EPIPE, Hears.TheLinkEnd),
            Row("EUNPINNABLE", Qn.EUNPINNABLE, onARead = unnamed, onASend = failed(Broken.Unnamed)),
            Row("EPINREFUSED", Qn.EPINREFUSED, onARead = unnamed, onASend = failed(Broken.Unnamed)),
            Row("EMFILE", Qn.EMFILE, onARead = unnamed, onASend = failed(Broken.Unnamed)),
            Row("ENFILE", Qn.ENFILE, onARead = unnamed, onASend = failed(Broken.Unnamed)),
            Row("ENODEV, ENXIO", Qn.ENODEV, Hears.Notice(Unreachable.Interface)),
            Row("EPROTO", Qn.EPROTO, Hears.Notice(Unreachable.HeaderRefused)),
            // The system took the socket back (iOS to a suspended app, Android when its network is gone): it is connected to nobody after it.
            Row("ECONNABORTED, ENOTCONN, ESHUTDOWN, a hang-up", Qn.EABORTED, Hears.TheLinkEnd),
            Row("an error with no number", 99, onARead = unnamed, onASend = failed(Broken.Unnamed)),
        )

    @Test
    fun theTableHasEveryCodeOfTheCLayer() {
        val codes =
            QnetCodes::class.java.fields
                .filter { it.name.startsWith("QN_E") }
                .map { it.getInt(null) }
                .toSet()
        assertEquals(codes, table.map { it.code }.filter { it < 99 }.toSet())
    }

    @Test
    fun whatAReadIsToldEndsTheLinkOnlyWhenItIsTheSockets() {
        for (row in table) {
            heard(row.name + " on a read", row.onARead) { calls, link ->
                calls.nextRead = row.code
                link.turn()
            }
        }
    }

    @Test
    fun whatASendIsToldEndsTheLinkOnlyWhenItIsTheSockets() {
        for (row in table) {
            heard(row.name + " on a send", row.onASend) { calls, link ->
                calls.nextSend = row.code
                link.send()
            }
        }
    }

    /** The target is the datagram's there: what the system holds against it is told by its own name, and never as an unreachable host that it did not name. */
    @Test
    fun whatASendToOneOfManyPeersIsToldKeepsItsName() {
        for (row in table) {
            heard(row.name + " on a send of any peer", row.toAnyPeer, Peers.Many) { calls, link ->
                calls.nextSend = row.code
                link.send()
            }
        }
    }

    /** Linux: a batched read that took datagrams before it met the error answers both, and the kernel tells the error once. */
    @Test
    fun anErrorThatCameWithDatagramsIsToldAfterThemInTheSameTurn() {
        for (row in table) {
            heard(row.name + " beside datagrams", row.onARead) { calls, link ->
                calls.peerSends()
                link.awaitReadable()
                calls.besideDatagrams = row.code
                link.turn()
                assertEquals(0, calls.besideDatagrams, "the read took no datagram")
                assertEquals(listOf(1), link.heard, row.name)
            }
        }
    }

    private enum class Peers { One, Many }

    /**
     * A socket that fails each read at once, on a loop over the system's own poller, which reports the waiting datagram at every wait: the
     * reads are as far apart as the pauses say, and the datagram is heard once a read works.
     */
    @Test
    fun aLoopReadsASocketThatFailsAtOnceEachTimeLessAndLessOften() =
        runBlocking {
            val calls = Scripted(qnetCallsOfThisRuntime())
            val engine = QnetDatagramEngine(calls, BufferFactory.deterministic())
            // The loop's own clock, and what it said last: a pass reads it once, and then reads the link.
            val system = TransportConfig.Default.clocks.monotonic
            val clock =
                object : Clock by system {
                    override fun now(): Nanos = system.now().also { calls.passAt = it.raw }
                }
            val loops = SharedLinkLoops(engine, clock, linkTestFactory)
            val sender = LinkRig(openOn(engine, specOf(loopback4())))
            val heard = CompletableDeferred<Unit>()
            try {
                calls.failingReads = 5
                val opened = openOn(engine, specOf(loopback4()))
                val loop =
                    loops.host(
                        object : DatagramMachine by NumberedEcho(1) {
                            override fun onDatagram(
                                d: Arrived,
                                now: Nanos,
                            ) {
                                heard.complete(Unit)
                            }

                            override fun onLinkLost(
                                on: PeerKey,
                                why: DatagramRefusal.LinkRefusal,
                                now: Nanos,
                            ) {
                                heard.completeExceptionally(AssertionError("the link was given up: $why"))
                            }
                        },
                        ended = { heard.completeExceptionally(AssertionError("the loop ended: $it")) },
                    )
                loop.post { host, _ -> host.add(opened.local, opened.link) }
                sender.queue(opened.local, bytesOf(1))
                sender.flush()
                withTimeout(30_000) { heard.await() }
                val gaps = calls.readsAt.zipWithNext { a, b -> (b - a).nanoseconds }.take(5)
                val pauses = listOf(10, 20, 40, 80, 160).map { it.milliseconds }
                assertTrue(gaps.zip(pauses).all { (gap, pause) -> gap >= pause }, "reads $gaps apart, pauses $pauses")
            } finally {
                loops.close()
                sender.close()
            }
        }

    private fun heard(
        name: String,
        expected: Hears,
        peers: Peers = Peers.One,
        drive: (Scripted, LinkUnderHost) -> Unit,
    ) {
        val calls = Scripted(qnetCallsOfThisRuntime())
        val engine = QnetDatagramEngine(calls, BufferFactory.deterministic())
        val peer = openOn(engine, specOf(loopback4()))
        val link =
            when (peers) {
                Peers.One -> LinkUnderHost(openOn(engine, specOf(loopback4(), Peering.OnePeer(peer.local))))
                Peers.Many -> LinkUnderHost(openOn(engine, specOf(loopback4())), to = peer.local)
            }
        val from = LinkRig(peer)
        calls.peerSends = {
            from.queue(link.local, bytesOf(1))
            from.flush()
        }
        try {
            drive(calls, link)
            when (expected) {
                Hears.Nothing -> assertEquals(emptyList(), link.refused, name)
                is Hears.Notice -> assertEquals(listOf(expected.why), link.refused, name)
                Hears.TheLinkEnd -> assertEquals(emptyList(), link.refused, name)
            }
            assertEquals(expected != Hears.TheLinkEnd, link.carried, "$name: ${link.lost}")
            if (!link.carried) return
            assertEquals(emptyList<DatagramRefusal.LinkRefusal>(), link.lost, name)
            // As open as before: the next datagram goes out.
            val before = calls.taken
            link.send()
            assertTrue(calls.taken > before, "$name: nothing went out after it")
        } finally {
            link.close()
            from.close()
        }
    }

    /** The system's calls, but the next read and the next send answer with a code a test sets. */
    private class Scripted(
        private val system: QnetCalls,
    ) : QnetCalls by system {
        var nextRead = 0
        var nextSend = 0

        /** The code of the next read that takes a datagram. */
        var besideDatagrams = 0

        /** The peer sends the link a datagram of one byte. */
        var peerSends: () -> Unit = {}

        /** So many reads more fail with an error that has no name; when each read after the first of them was made. */
        @Volatile var failingReads = 0

        @Volatile var passAt = 0L
        val readsAt = java.util.concurrent.CopyOnWriteArrayList<Long>()

        /** Datagrams the system took. */
        var taken = 0

        override fun udpSend(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long {
            if (nextSend != 0) return failed(nextSend).also { nextSend = 0 }
            return system.udpSend(fd, family, mode, base, stride, records, count, segments).also { taken += it.toInt() }
        }

        override fun udpRecv(
            fd: Int,
            mode: Int,
            records: Long,
            count: Int,
            size: Int,
        ): Long {
            if (nextRead != 0) return failed(nextRead).also { nextRead = 0 }
            if (failingReads > 0 || readsAt.isNotEmpty()) readsAt += passAt
            if (failingReads > 0) return failed(99).also { failingReads-- }
            val read = system.udpRecv(fd, mode, records, count, size)
            if (besideDatagrams == 0 || read.toInt() == 0) return read
            return (read or failed(besideDatagrams)).also { besideDatagrams = 0 }
        }

        private fun failed(code: Int): Long = code.toLong() shl 32
    }
}
