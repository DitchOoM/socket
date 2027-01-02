package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.LookClock
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Besides
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.currentThreadId

/** A [Poller] that counts the wakes it is asked for and keeps which tokens it watches, and for which of them it would tell of room to send. */
internal class FakePoller : Poller {
    val watched = HashSet<Int>()

    /** As in a real poller, only a watched token can wait for room, and one that is removed waits no more. */
    val awaitingRoom = HashSet<Int>()

    /** Watched for room alone: what waits to be read there is not reported. */
    val notRead = HashSet<Int>()

    var wakes = 0
        private set

    /** How many sockets it was given, the refused ones too. */
    var adds = 0
        private set

    /** The adds it refuses, by their number ([adds], the first is 1): as the system does out of memory, or a closed descriptor. */
    val refusedAdds = HashSet<Int>()

    /** The tokens whose changes of interest it refuses. */
    val refusedInterests = HashSet<Int>()

    private fun refusal() = PollerAnswer.Refused(NativeSocketRefusal(SocketRefusal.ENoMem))

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        adds++
        if (adds in refusedAdds) return refusal()
        watched += token
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        watched -= token
        awaitingRoom -= token
        notRead -= token
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        if (token !in watched) return PollerAnswer.Taken
        if (token in refusedInterests) return refusal()
        when (write) {
            WriteInterest.None -> awaitingRoom -= token
            WriteInterest.Wanted, WriteInterest.Alone -> awaitingRoom += token
        }
        if (write == WriteInterest.Alone) notRead += token else notRead -= token
        return PollerAnswer.Taken
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = WakeCause.Woken

    override fun wake() {
        wakes++
    }

    override fun close() = Unit
}

/** What a clock tells when it is read: the tape of the core's calls hangs one on the clock a replay drives. */
internal fun interface ClockTap {
    fun read(nanos: Long)
}

/**
 * Time that moves only when a test says so; counts how often it was read. Its readings are those of the thread that made it: the
 * watches that look at a loop from a thread of their own, at any moment of the wall clock, read the time and are neither counted nor told.
 */
internal class VirtualClock(
    var at: Nanos = Nanos(0L),
    /** What its readings count on: a clock of its own unless a test stands it in for libquiche's. */
    private val base: ClockBase = ClockBase.Own,
) : LoopClock {
    private val owner = currentThreadId()
    var reads = 0L

    /** When a loop on this clock is looked at from outside: when the test says. */
    val looks = HeldLooks()

    override fun looks(): LookClock = LookClock(looks)

    /** Told each reading, when a test keeps or checks the tape of the core's calls. */
    var tap: ClockTap? = null

    override fun now(): Nanos {
        if (currentThreadId() != owner) return at
        reads++
        tap?.read(at.value)
        return at
    }

    override fun base(): ClockBase = base
}

/** A [EndpointLinks] whose answer to each send is scripted by the test; it never takes a datagram itself. */
internal class FakeIo : EndpointLinks {
    var onSend: (pending: Int) -> BatchSent = { BatchSent.All }
    var probeAnswer = SocketProbe.Open
    var sendCalls = 0
        private set

    /** Which socket [sendBesides] says carries: one socket only, unless a test has several. */
    var besides = Besides.OneSocket

    override fun sendBesides(batch: SendBatch): Besides = besides

    override fun send(batch: SendBatch): BatchSent {
        sendCalls++
        return onSend(batch.pending)
    }

    /** What a read of the carrying socket throws, if anything; the test may change it. */
    var receiveThrows: Exception? = null
    var receiveAnswer: ReceiveResult = ReceiveResult.Empty
    var onReceive: () -> Unit = { }
    var receives = 0
        private set

    override fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult {
        if (ticket != carrying) return receiveBeside()
        receives++
        receiveThrows?.let { throw it }
        onReceive()
        return receiveAnswer
    }

    override fun probe(): SocketProbe = probeAnswer

    /** What [open] answers; the test may change it. */
    var besideAnswer: Beside = Beside.Unsupported
    val movedTo = ArrayList<PeerKey>()

    /** The ticket each [open] named, in order. */
    val openedAs = ArrayList<SocketTicket>()

    /** What [settle] answers while a socket is made; the test may change it. */
    var settleAnswer: Beside = Beside.Unsupported

    /** How many times the second socket, open or being made, was closed. */
    var secondsClosed = 0
        private set

    override fun open(
        ticket: SocketTicket,
        bind: PeerKey,
        pin: SocketPin,
    ): Beside {
        movedTo += bind
        openedAs += ticket
        return besideAnswer
    }

    /** What [settle], [close] of a ticket and a read beside the carrying socket throw, if anything; the test may change them. */
    var settleThrows: Exception? = null
    var closeSecondThrows: Exception? = null
    var secondReceiveThrows: Exception? = null

    override fun settle(ticket: SocketTicket): Beside {
        settleThrows?.let { throw it }
        return settleAnswer
    }

    override fun close(ticket: SocketTicket) {
        secondsClosed++
        closeSecondThrows?.let { throw it }
    }

    /** What a read beside the carrying socket answers; the test may change it. */
    var secondReceiveAnswer: ReceiveResult = ReceiveResult.Empty
    var secondReceives = 0
        private set

    /** Those of [secondReceives] that read a left socket: the one a promotion made the second. */
    var leftReceives = 0
        private set

    private fun receiveBeside(): ReceiveResult {
        secondReceives++
        if (promotes > 0) leftReceives++
        secondReceiveThrows?.let { throw it }
        return secondReceiveAnswer
    }

    private var carrying = SocketTicket.FIRST
    var promotes = 0
        private set

    override fun carry(
        ticket: SocketTicket,
        left: LeftWrites,
    ) {
        carrying = ticket
        promotes++
    }

    var closes = 0
        private set

    /** What [close] throws, if anything; the test may change it. */
    var closeThrows: Exception? = null

    override fun close(): SocketClosed {
        closes++
        closeThrows?.let { throw it }
        return SocketClosed
    }
}

/** Loop work that records what happened to it. */
internal class RecordingWork : LoopWork() {
    var runs = 0
        private set
    val goneWith = ArrayList<ConnEnd>()

    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        runs++
    }

    override fun gone(end: ConnEnd) {
        goneWith.add(end)
    }
}

internal val Limits = BatchLimits(maxDatagrams = 8, maxDatagramSize = 1200)

/** Native memory for exactly [bytes] bytes, zeroed (a pool answers a whole run, whose size is not the test's). */
internal fun nativeBytes(bytes: Int): NativeBytes =
    when (val a = NativeBytes.of(BufferFactory.deterministic().allocate(bytes.bytes))) {
        is Addressed.Native ->
            a.bytes.also {
                UnsafeMemory.setMemory(it.address, bytes.toLong(), 0)
                RigNatives.made(it.owner)
            }
        is Addressed.NotAddressable -> error("the deterministic factory makes native memory")
    }

/** A batch with [datagrams] datagrams of 100 bytes already committed, written at [writtenNanos]. */
internal fun batchWith(
    datagrams: Int,
    lane: Int = 0,
    writtenNanos: Long = 0L,
): SendBatch {
    val batch = SendBatch(nativeBytes(Limits.maxDatagrams * Limits.maxDatagramSize), Limits, lane)
    repeat(datagrams) { batch.commit(100, writtenNanos, SendTarget.ConnectedPeer) }
    return batch
}
