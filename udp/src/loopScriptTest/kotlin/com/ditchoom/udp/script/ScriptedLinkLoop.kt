@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.udp.InternalDatagramLoopApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp.script

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.LookClock
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.from
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.io.loop.testkit.script.ScriptedPoller
import com.ditchoom.io.loop.testkit.script.ScriptedSocket
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.udp.DatagramLoop
import com.ditchoom.udp.LinkLoop
import com.ditchoom.udp.LoopCommand
import com.ditchoom.udp.LoopEnd
import com.ditchoom.udp.LoopEnded
import com.ditchoom.udp.LoopWaiting
import com.ditchoom.udp.SeatRef
import kotlinx.coroutines.Job
import kotlin.test.assertEquals

private const val DATAGRAM = ScriptedLoop.MESSAGE.toInt()
private val PEER = PeerKey.v4(4433, 0x7F000001L)

/** A link whose socket is the script's: datagrams of [DATAGRAM] bytes, as many a call as [batch] says, as the engines over `recvmmsg` do. */
internal class ScriptedLink(
    val socket: ScriptedSocket,
    private val batch: Int,
) : DatagramLink {
    override val info: LinkInfo get() = LinkInfo.Nothing
    override val capability = LinkCapability(SendBatching.Multi(batch), ReceiveBatching.Multi(batch))
    override val waits: LinkWaits get() = LinkWaits.Completions
    override val roomWake: RoomWake get() = RoomWake.Signalled
    override var sendWait: SendWait = SendWait.Open
        private set

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(MOST)

    override fun send(records: SendRecords): SendResult {
        val offered = minOf(records.count, batch)
        var bytes = 0L
        for (i in 0 until offered) bytes += records.length(i)
        val took = (socket.write(bytes) / DATAGRAM).toInt()
        for (i in 0 until took) records.settle(i, RecordOutcome.Sent)
        if (took < offered) records.settle(took, RecordOutcome.WouldBlock)
        sendWait = if (took < offered) SendWait.SocketFull else SendWait.Open
        return SendResult.Took(took)
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        val came = (socket.read(minOf(into.capacity, batch) * DATAGRAM.toLong()) / DATAGRAM).toInt()
        if (came == 0) return ReceiveResult.Empty
        for (i in 0 until came) {
            into.fill(i, i * into.slotBytes, DATAGRAM)
            into.from(i, PEER)
        }
        return ReceiveResult.Got(came)
    }

    override fun forget(peer: PeerKey) = Unit

    override fun close(): LinkClosed = LinkClosed.Closed

    private companion object {
        const val MOST = 1200
    }
}

/** Answers, or only takes, and may ask for a time far away after each flush. */
private class ConductMachine(
    private val conduct: Conduct,
) : DatagramMachine {
    private var owed = 0
    private var on = PeerKey.Unknown

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        on = d.on
        if (conduct != Conduct.Takes) owed++
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        while (owed > 0) {
            val room = out.buffer(on)
            if (room.remaining() < DATAGRAM) break
            repeat(DATAGRAM) { room.writeByte(0) }
            if (out.cut(PEER) == Put.Full) break
            owed--
        }
        return if (conduct == Conduct.AnswersAndSetsATimer) DatagramWake.at(Nanos(now.raw + AN_HOUR)) else DatagramWake.Idle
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

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = Unit

    private companion object {
        const val AN_HOUR = 3_600_000_000_000L
    }
}

/** UDP's shared loop over a script: the production loop and hosts; the poller and the links are the script's. */
internal class ScriptedLinkLoop(
    private val slots: DatagramSlots = DatagramSlots.Standard,
    looks: LookClock = LookClock.Process,
    private val options: HostOptions = HostOptions.Default,
) : ScriptedLoop {
    override val system = ScriptedSystem()
    private val scripted = ScriptedPoller(system)

    private val clock =
        object : Clock {
            override fun now() = Nanos(system.now.value)

            override suspend fun sleepUntil(time: Nanos) = error("the loop does not sleep on its clock")
        }

    private val waiting =
        object : LoopWaiting {
            override val poller = scripted

            override fun refOf(link: DatagramLink): SeatRef = SeatRef.Polled((link as ScriptedLink).socket.ref)
        }

    val loop =
        LinkLoop(
            "scripted-links",
            { waiting },
            clock,
            BufferFactory.deterministic(),
            slots,
            onFailed = { },
            onKept = { throw it },
            stopped = Job(),
            looks = looks,
        )
    private var ports = 1000
    private val hosted = ArrayList<DatagramLoop>()

    override fun connection(conduct: Conduct): ScriptedSocket {
        val socket = scripted.socket()
        val local = PeerKey.v4(ports++, 0x7F000001L)
        val machine = loop.host(ConductMachine(conduct), BufferFactory.deterministic(), options, LoopEnded.Untold)
        hosted += machine
        machine.post { host, _ -> assertEquals(LinkAdded.Added, host.add(local, ScriptedLink(socket, slots.count))) }
        return socket
    }

    /** Work is handed to a loop of machines as a command of one of them. */
    override fun post(work: () -> Unit) =
        hosted.first().post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) = work()

                override fun gone(how: LoopEnd) = Unit
            },
        )

    /** A machine of its own, whose flush asks for the time. */
    override fun after(
        nanos: Long,
        fired: () -> Unit,
    ) {
        val due = system.now.value + nanos
        hosted += loop.host(OneTimer(due, fired), BufferFactory.deterministic(), HostOptions.Default, LoopEnded.Untold)
    }

    override fun run() = loop.run()
}

/** Asks for one time, and tells when it came. */
private class OneTimer(
    private val due: Long,
    private val fired: () -> Unit,
    private val quiet: DatagramMachine = ConductMachine(Conduct.Takes),
) : DatagramMachine by quiet {
    private enum class Stage { Set, Fired }

    private var stage = Stage.Set

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (stage == Stage.Fired) return DatagramWake.Idle
        if (now.raw < due) return DatagramWake.at(Nanos(due))
        stage = Stage.Fired
        fired()
        return DatagramWake.Idle
    }
}
