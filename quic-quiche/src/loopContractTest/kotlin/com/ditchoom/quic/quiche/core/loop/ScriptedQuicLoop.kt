@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.io.loop.testkit.script.ScriptedPoller
import com.ditchoom.io.loop.testkit.script.ScriptedSocket
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnMemory
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.RigMemory
import com.ditchoom.quic.quiche.core.testing.loopOver
import com.ditchoom.quic.quiche.core.testing.put
import com.ditchoom.quic.quiche.core.testing.testConn
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.quic.quiche.core.testing.testSessions
import com.ditchoom.quic.quiche.core.testing.unreadCarried
import com.ditchoom.quic.quiche.core.testing.unwatchedRest
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Besides
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlinx.coroutines.Runnable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private const val DATAGRAM = ScriptedLoop.MESSAGE.toInt()
private val PEER = PeerKey.v4(4433, 0x7F000001L)

/** An endpoint's one socket, which is the script's: a batch a call, as over `recvmmsg` and `sendmmsg`. */
private class ScriptedLinks(
    private val socket: ScriptedSocket,
) : EndpointLinks {
    private val datagram = ByteArray(DATAGRAM)

    override fun sendBesides(batch: SendBatch): Besides = Besides.OneSocket

    override fun send(batch: SendBatch): BatchSent {
        val took = (socket.write(batch.pending * DATAGRAM.toLong()) / DATAGRAM).toInt()
        return if (took == batch.pending) BatchSent.All else BatchSent.UpTo(took, DatagramRefusal.NotNow.WouldBlock)
    }

    override fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult {
        val came = (socket.read(into.capacity * DATAGRAM.toLong()) / DATAGRAM).toInt()
        for (i in 0 until came) into.put(i, datagram, PEER)
        return if (came == 0) ReceiveResult.Empty else ReceiveResult.Got(came)
    }

    override fun probe(): SocketProbe = SocketProbe.Open

    override fun close(): SocketClosed = SocketClosed
}

/** A quiche that owes a datagram for each it was given, or none; what it costs to make one is no part of the script. */
private class ConductQuiche(
    private val conduct: Conduct,
    private val stub: StubQuicheApi = StubQuicheApi(),
) : QuicheApi by stub {
    private var owed = 0

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int {
        if (conduct != Conduct.Takes) owed++
        if (conduct == Conduct.AnswersAndSetsATimer) stub.connTimeout = AN_HOUR
        return bufLen
    }

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int {
        if (owed == 0) return DONE
        owed--
        return DATAGRAM
    }

    private companion object {
        const val DONE = -1
        val AN_HOUR: Duration = 1.hours
    }
}

/** QUIC's loop over a script: the production loop, endpoints and connections; quiche is a stub, the poller and the sockets are the script's. */
internal class ScriptedQuicLoop(
    /** The most sockets one wait of the poller reports. */
    mostAWait: Int = NATIVE_POLLER,
) : ScriptedLoop {
    override val system = ScriptedSystem()
    private val poller = ScriptedPoller(system, most = mostAWait)
    private val rig = RigMemory()
    private val memory = testLoopMemory(rig = rig)
    private val sessions = testSessions(rig)
    private val alpn = rig.native(ALPN)
    private val loop: Loop = loopOver(poller, LoopClock { system.now }, rig = rig)

    override fun connection(conduct: Conduct): ScriptedSocket {
        val scripted = poller.socket()
        val links = ScriptedLinks(scripted)
        val counts = ConnCounts()
        val socket = SendPort(links, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts)
        val conn =
            testConn(
                ConductQuiche(conduct),
                CoreTestRules,
                SendTarget.ConnectedPeer,
                TraceCapture.Off,
                loop,
                socket,
                loop.clock,
                RecordingSink(),
                counts,
                memory = ConnMemory(memory, leakedMemory(), alpn),
                sessions = sessions,
            )
        val endpoint =
            Endpoint(
                SocketRefs(scripted.ref) { scripted.ref },
                links,
                socket,
                Route.Fixed(
                    conn,
                    OwnBatch(SendBatch(rig.native(BATCH * DATAGRAM_ROOM), BatchLimits(BATCH, DATAGRAM_ROOM))),
                    unreadCarried(),
                    unwatchedRest(loop),
                ),
                Runnable { },
            )
        loop.attach(endpoint)
        conn.start()
        FixtureGiveBack.register { conn.release(Runnable { }) }
        return scripted
    }

    override fun post(work: () -> Unit) =
        loop.port.submit(
            object : LoopWork() {
                override fun run(port: LoopPort<LoopWork, ConnEnd>) = work()

                override fun gone(end: ConnEnd) = Unit
            },
        )

    override fun after(
        nanos: Long,
        fired: () -> Unit,
    ) {
        val _ = loop.port.arm(Nanos(system.now.value + nanos), Runnable { fired() })
    }

    override fun run() {
        loop.run()
        FixtureGiveBack.register { rig.free() }
    }

    companion object {
        /** What our own epoll and kqueue poller answers at most, and the JDK's selector on Linux. */
        const val NATIVE_POLLER = 256
        const val JDK_SELECTOR = 1024
        private const val ALPN = 255
        private const val BATCH = 32

        /** What a send batch keeps for one datagram: quiche is offered as much. */
        private const val DATAGRAM_ROOM = 1500
    }
}
