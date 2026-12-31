@file:OptIn(ExperimentalForeignApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Portion
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.internal.seat.takenInPlace
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** What carries a connection's ciphertext. */
internal interface TlsWire {
    /** The next bytes the peer sent, never none, within [within]: the caller's, until it says [giveBack] or [putBack]. Throws how the stream ended. */
    suspend fun receive(within: Duration): PlatformBuffer

    /** Bytes of [receive] that are done with. */
    fun giveBack(bytes: PlatformBuffer)

    /** Bytes of the last [receive] nobody looked at: the next one answers them again. */
    fun putBack(bytes: PlatformBuffer)

    /** Sends all of [sealed], or says how much of it had left when [within] passed. */
    suspend fun send(
        sealed: PlatformBuffer,
        within: Duration,
    ): Written

    /** What a write that ran out of time says of this process. */
    fun stall(): LocalStall

    /** [wait], which is for somebody other than the peer, ended by a close of the connection as well. */
    suspend fun <T : Any> unlessClosed(wait: suspend () -> T): T

    /** Runs [send] on its own, whoever's turn it is: nobody waits for it. */
    fun apart(send: suspend () -> Unit)

    /** A message stopped with a part out: the connection is reset, since an end would tell the peer that the part is all. */
    fun cut()
}

/**
 * The TLS of one connection over [wire]: a message is sealed whole and sent whole, in its turn, and what arrives is opened a chunk at a time,
 * all its records at once. What waits for the peer holds no buffer. The rules are those of the JVM's record layer.
 *
 * The library keeps one state for both directions, so its steps are one at a time ([library]); none of them waits, and nothing waits with it.
 * They run on the caller's thread and not on the connection's loop: a turn costs 26 ns, and a hop to the loop and back 28 to 35 us.
 */
internal class LinuxTlsRecords(
    private val end: LinuxTlsEnd,
    private val wire: TlsWire,
    /** The injected memory, through the connection's pool: what is opened, and what is sealed until it is sent. */
    private val memory: ReadBufferSource,
    /** The room one read opens into. */
    private val readSize: ByteCount,
    private val clock: Clock,
    private val ourDirection: OurDirection,
    /** How long an alert may take to leave: as any write of this connection. */
    private val answerWithin: Duration,
) {
    private val steps =
        try {
            LinuxTlsSteps(end)
        } catch (e: Throwable) {
            end.free()
            throw e
        }

    /** A turn is one step of the library, and of [held]: never while something waits. Both are freed after the last one. */
    private val library =
        object : TurnsUntilRelease() {
            override fun free() {
                giveBackHeld()
                end.free()
            }
        }

    /** Whose message is being sealed and sent: a record goes out in the order it was sealed in. */
    private val order = MessageTurn()

    /** What arrived and was not opened yet. Only with [library]. */
    private var held: ReadBuffer = EMPTY_BUFFER

    private enum class Next { Receive, Open }

    /** What the next pass of a read begins with. The one reader's. */
    private var next = Next.Receive

    /** The peer's direction. */
    private sealed interface Inbound {
        data object Open : Inbound

        data object Finished : Inbound

        /** A record of the peer's was refused, by it or by us: both directions end with [why]. */
        class Refused(
            val why: TransportException,
        ) : Inbound
    }

    private val inbound = AtomicReference<Inbound>(Inbound.Open)

    private enum class Outbound { Whole, Cut }

    /** Whether everything we sealed went out: after a cut nothing may follow, no goodbye either. */
    @Volatile
    private var outbound = Outbound.Whole

    private enum class Owed { Nothing, Something }

    /** Whether the library keeps bytes to send that no step had room for. Set with [library]. */
    @Volatile
    private var owed = Owed.Nothing

    @Volatile
    private var peer: PeerProof = PeerProof.None

    /** What the handshake settled; [Tls.None] until it is done. */
    @Volatile
    var settled: Tls = Tls.None
        private set

    /** One step of the library, alone; refused once the connection was released. */
    private suspend inline fun <T> step(call: () -> T): T =
        library.use(released = { throw TransportException(ClosedFault.Closed) }) {
            try {
                call()
            } finally {
                owed = if (steps.owes) Owed.Something else Owed.Nothing
            }
        }

    /** Any thread, any number of times: nothing is read, sealed or kept from now on. */
    fun release() = library.releaseHeld()

    private fun giveBackHeld() {
        val done = held
        held = EMPTY_BUFFER
        if (done is PlatformBuffer && done !== EMPTY_BUFFER) wire.giveBack(done)
    }

    private fun giveBackHeldIfDone() {
        if (!held.hasRemaining()) giveBackHeld()
    }

    /** Where the TLS library stands, in its own words. */
    fun standing(): String = library.useNow(busy = { "in a step" }, released = { "freed" }) { standingOf(end.ssl) }

    // ---- handshake ----

    /**
     * Shakes hands. A refusal of ours is told to the peer before this throws it. It has no bound of its own: its caller's cancels it, and then,
     * as after any failure, [release] frees everything. [arrival] hears whether the peer said anything.
     */
    suspend fun handshake(arrival: Arrival = Arrival.Unwatched) {
        order.take()
        try {
            writeBegins(Duration.INFINITE)
            while (true) {
                when (shake()) {
                    TlsStep.Done -> return
                    TlsStep.HoldsForAVerdict -> {
                        judge()
                        continue
                    }
                    TlsStep.NeedsBytes, TlsStep.PeerFinished, TlsStep.Failed -> Unit
                }
                arrival.waits()
                val bytes = receivedInHandshake()
                arrival.heard()
                arrive(bytes)
            }
        } finally {
            order.give()
        }
    }

    /** Says what this side makes of the peer that holds the handshake. The library waits for the app's part of it, and no thread does. */
    private suspend fun judge() {
        when (val first = step { end.judge() }) {
            is ServerVerdict.Last -> Unit
            is ServerVerdict.UpToTheApp -> {
                val last = wire.unlessClosed { first.ask() }
                step { end.settle(last) }
            }
        }
    }

    private suspend fun shake(): TlsStep {
        val room = memory.takeRaw(SEALED_ROOM)
        try {
            val reached =
                step {
                    val reached = steps.handshake(held, room)
                    when (reached) {
                        TlsStep.Done, TlsStep.NeedsBytes, TlsStep.HoldsForAVerdict -> Unit
                        TlsStep.PeerFinished, TlsStep.Failed -> inbound.value = Inbound.Refused(end.refusal(steps.why))
                    }
                    giveBackHeldIfDone()
                    if (held.hasRemaining()) next = Next.Open
                    reached
                }
            when (val now = inbound.value) {
                is Inbound.Refused -> {
                    writeBegins(answerWithin)
                    outbound = Outbound.Cut
                    try {
                        sendAll(room)
                    } catch (_: TransportException) {
                        // swallowed-cause-ok: the peer is gone, or takes nothing more; the refusal is what the caller is told
                    }
                    throw now.why
                }
                Inbound.Open, Inbound.Finished ->
                    try {
                        sendAll(room)
                    } catch (ended: TransportException) {
                        throw endedInHandshake(ended)
                    }
            }
            if (reached == TlsStep.Done) {
                step {
                    peer = end.proof
                    settled = end.settled()
                }
            }
            return reached
        } finally {
            memory.giveBackRaw(room)
        }
    }

    private suspend fun receivedInHandshake(): PlatformBuffer =
        try {
            wire.receive(Duration.INFINITE)
        } catch (ended: TransportException) {
            throw endedInHandshake(ended)
        }

    /** What the caller is told when the socket [ended], as it was read or as it was written to; our own close is told as it is. */
    private fun endedInHandshake(ended: TransportException): TransportException {
        if (ended.failure is ClosedFault) return ended
        return TransportException(
            TlsFault.HandshakeFailed(PlatformDetail.Text("the connection ended during the handshake: ${ended.failure}")),
            ended,
        )
    }

    // ---- reads: one at a time, the caller's to hold to ----

    /** The one wait of the read under way, whatever number of times it goes to the socket: when it began, and how often it went after it was over. */
    private var waitBegan = NOT_BEGUN
    private var passesLate = 0

    /**
     * The next plaintext, whose reader gives it back to [memory]. [timeout] is one wait in all: a record that comes in parts, or a message of
     * the peer's TLS, does not begin it again. Throws `EndOfStream` after the peer's close_notify, and `EndUnconfirmed` when the stream ended
     * without one.
     */
    suspend fun read(timeout: Duration): ReadBuffer {
        waitBegan = NOT_BEGUN
        passesLate = 0
        while (true) {
            throwIfOver()
            if (next == Next.Receive) arrive(received(timeout))
            val opened = step { open() }
            // Asked after the step: what it left to send is known then, and its sender may run at once.
            if (owed == Owed.Something && inbound.value is Inbound.Refused) wire.apart(::sayWhy)
            if (opened !== EMPTY_BUFFER) return opened
        }
    }

    private fun throwIfOver() {
        when (val now = inbound.value) {
            Inbound.Open -> Unit
            Inbound.Finished -> throw TransportException(TransportFailure.Closed.EndOfStream)
            is Inbound.Refused -> throw now.why
        }
    }

    private suspend fun received(timeout: Duration): PlatformBuffer =
        try {
            wire.receive(leftOf(timeout))
        } catch (thrown: TransportException) {
            val passed = thrown.failure
            // The socket names the part of the wait it was given; the caller is told the wait it asked for.
            if (passed !is TransportFailure.Timeout.Read || passed.deadline == timeout) throw thrown
            throw TransportException(TransportFailure.Timeout.Read(timeout, passed.localStall), thrown)
        }

    /** What is left of the read's one wait. Once it is over the socket is still asked for what is there, a few times and no more. */
    private fun leftOf(timeout: Duration): Duration {
        if (timeout.isInfinite()) return timeout
        if (waitBegan == NOT_BEGUN) {
            waitBegan = clock.now().raw
            return timeout
        }
        val left = timeout - (clock.now().raw - waitBegan).nanoseconds
        if (left.isPositive()) return left
        if (++passesLate > PASSES_LATE) throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported))
        return Duration.ZERO
    }

    /** [bytes] are the next to open; a caller that leaves before that leaves them to the next read. */
    private suspend fun arrive(bytes: PlatformBuffer) {
        var taken = false
        try {
            step {
                held = bytes
                taken = true
                next = Next.Open
            }
        } finally {
            if (!taken) wire.putBack(bytes)
        }
    }

    /** With [library]: what the records at hand hold, or none when they hold no data. What came before a record that ends the reads goes first. */
    private fun open(): ReadBuffer {
        val plain = memory.takeRaw(readSize)
        var lent = false
        try {
            val reached = steps.open(held, plain)
            if (plain.position() > 0) peer = peer.opened()
            when (reached) {
                TlsStep.Done -> next = Next.Open
                TlsStep.NeedsBytes -> next = Next.Receive
                TlsStep.PeerFinished -> inbound.compareAndSet(Inbound.Open, Inbound.Finished).let { }
                TlsStep.Failed, TlsStep.HoldsForAVerdict ->
                    inbound.compareAndSet(Inbound.Open, Inbound.Refused(TransportException(openFault(TlsIoPhase.Read, peer)))).let { }
            }
            if (inbound.value !== Inbound.Open) giveBackHeld() else giveBackHeldIfDone()
            if (plain.position() == 0) return EMPTY_BUFFER
            plain.resetForRead()
            lent = true
            return plain
        } finally {
            if (!lent) memory.giveBackRaw(plain)
        }
    }

    /** Tells the peer why its record was refused, behind the message under way. */
    private suspend fun sayWhy() {
        if (order.take(answerWithin, clock) == MessageTurn.PASSED) return
        try {
            writeBegins(answerWithin)
            sendOwedAlone()
        } catch (_: TransportException) {
            // swallowed-cause-ok: the peer is gone, or takes nothing more; what ended the connection is what the reads say
        } finally {
            order.give()
        }
    }

    // ---- writes: in the order of their turns ----

    /** The one bound of what has the turn: what its caller asked for, and since when it counts. */
    private var writeAsked = Duration.INFINITE
    private var writeBegan = 0L

    /** How many bytes of the message under way are in records: with one sealed it goes whole, or our direction is cut. */
    private var sealed = 0

    /** Of [sealed], those whose records went whole to the socket. */
    private var sent = 0

    /** All of [bytes], or a throw: how many. Its position moves once they went. */
    suspend fun write(
        bytes: ReadBuffer,
        timeout: Duration,
    ): Int = whole(timeout, { room -> seal(bytes, room) }) { bytes.position(bytes.limit()) }

    /** All of [buffers] as one message. */
    suspend fun writeAll(
        buffers: List<ReadBuffer>,
        timeout: Duration,
    ): Int =
        whole(
            timeout,
            { room ->
                var written = 0
                for (i in 0 until buffers.size) written += seal(buffers[i], room)
                written
            },
        ) { buffers.movedPastWritten() }

    /** As [writeAll], for a [portion] whose memory its owner may take back while this waits: only a seal reads it, in a step of the portion's. */
    suspend fun writePortion(portion: Portion) {
        whole(
            Duration.INFINITE,
            { room ->
                while (true) {
                    val left =
                        step {
                            if (!portion.begin()) return@step Sealed.All
                            try {
                                sealNext(portion.current, room)
                            } finally {
                                portion.rest()
                            }
                        }
                    if (left == Sealed.All) break
                    if (left == Sealed.RoomFull) sendAll(room)
                }
                portion.size
            },
        ) { }.let { }
    }

    private enum class Sealed { Segment, RoomFull, All }

    /** With [library]: seals what [room] takes of [bytes], and moves past it. */
    private fun sealNext(
        bytes: ReadBuffer,
        room: PlatformBuffer,
    ): Sealed {
        val went = steps.seal(bytes, bytes.position(), bytes.remaining(), room)
        if (went == LinuxTlsSteps.REFUSED) throw refusedToSeal()
        sealed += went
        bytes.position(bytes.position() + went)
        return if (bytes.hasRemaining()) Sealed.RoomFull else Sealed.Segment
    }

    /** One message, in its turn and within [timeout], the wait for the messages ahead included; [went] once all of it was sent. */
    private suspend inline fun whole(
        timeout: Duration,
        pieces: (room: PlatformBuffer) -> Int,
        went: () -> Unit,
    ): Int {
        val left = if (order.tryTake()) timeout else order.take(timeout, clock)
        if (left == MessageTurn.PASSED) throw TransportException(TransportFailure.Timeout.Write(timeout, wire.stall(), bytesTaken = 0))
        try {
            writeBegins(timeout, left)
            refuseAfterTheEnd()
            sealed = 0
            sent = 0
            val room = memory.takeRaw(SEALED_ROOM)
            try {
                val written = pieces(room)
                if (room.position() > 0) sendAll(room)
                went()
                return written
            } catch (e: Throwable) {
                if (sealed > 0) cutBy(e)
                throw e
            } finally {
                memory.giveBackRaw(room)
            }
        } finally {
            order.give()
        }
    }

    private fun refuseAfterTheEnd() {
        ourDirection.refuseWrite()
        when (val now = inbound.value) {
            is Inbound.Refused -> throw now.why
            Inbound.Open, Inbound.Finished -> Unit
        }
        if (library.isReleased) throw TransportException(ClosedFault.Closed)
        if (outbound == Outbound.Cut) throw afterACut(TlsIoPhase.Write)
    }

    private fun afterACut(phase: TlsIoPhase) =
        TransportException(TlsFault.IoFailed(phase, PlatformDetail.Text("an earlier write was cut, so nothing can follow it")))

    /** Seals all of [bytes], sending [room] whenever it is full: the last of it stays in [room], and the position of [bytes] where it was. */
    private suspend fun seal(
        bytes: ReadBuffer,
        room: PlatformBuffer,
    ): Int {
        val total = bytes.remaining()
        if (total == 0) return 0
        if (takenInPlace(bytes.unwrapFully())) sealRange(bytes, bytes.position(), total, room) else sealCopied(bytes, room)
        return total
    }

    private suspend fun sealRange(
        bytes: ReadBuffer,
        from: Int,
        length: Int,
        room: PlatformBuffer,
    ) {
        var at = 0
        while (at < length) {
            val went =
                step {
                    val went = steps.seal(bytes, from + at, length - at, room)
                    if (went == LinuxTlsSteps.REFUSED) throw refusedToSeal()
                    sealed += went
                    went
                }
            at += went
            if (at < length) sendAll(room)
        }
    }

    /** Memory the library cannot read where it lies is copied, a pooled piece at a time. */
    private suspend fun sealCopied(
        bytes: ReadBuffer,
        room: PlatformBuffer,
    ) {
        val total = bytes.remaining()
        val piece = memory.takeRaw(readSize)
        try {
            var at = 0
            while (at < total) {
                val length = minOf(piece.capacity, total - at)
                piece.resetForWrite()
                piece.set(0, bytes, bytes.position() + at, length)
                piece.position(length)
                piece.resetForRead()
                sealRange(piece, 0, length, room)
                at += length
            }
        } finally {
            memory.giveBackRaw(piece)
        }
    }

    /** With [library], after a seal it refused: the reads say what ended the connection when they learned it first. */
    private fun refusedToSeal(): TransportException {
        val why = TransportException(openFault(TlsIoPhase.Write, peer))
        inbound.compareAndSet(Inbound.Open, Inbound.Refused(why)).let { }
        return when (val now = inbound.value) {
            is Inbound.Refused -> now.why
            Inbound.Open, Inbound.Finished -> why
        }
    }

    /** A message stopped with [e] and a part of it sealed. One the socket ended keeps what arrived before it. */
    private fun cutBy(e: Throwable) {
        outbound = Outbound.Cut
        if (e is TransportException && e.failure !is TransportFailure.Timeout.Write) return
        wire.cut()
    }

    private fun writeBegins(
        asked: Duration,
        left: Duration = asked,
    ) {
        writeAsked = asked
        if (asked.isFinite()) writeBegan = clock.now().raw - (asked - left).inWholeNanoseconds
    }

    /** What the next step to the socket may wait: once the bound passed it is made still, and sends what the socket takes at once. */
    private fun writeLeft(): Duration {
        if (writeAsked.isInfinite()) return writeAsked
        val left = writeAsked - (clock.now().raw - writeBegan).nanoseconds
        return if (left.isPositive()) left else Duration.ZERO
    }

    /** The bound passed with [taken] bytes of the message in records that are out, whole or in part: the peer reads none of a record it has in part. */
    private fun outOfTime(taken: Int) = TransportException(TransportFailure.Timeout.Write(writeAsked, wire.stall(), taken.toLong()))

    /** Sends what [room] holds, then what the library had no room for; [room] is empty again. In the turn. */
    private suspend fun sendAll(room: PlatformBuffer) {
        while (true) {
            if (room.position() > 0) {
                room.resetForRead()
                wire.send(room, writeLeft()).orPassed { left -> throw outOfTime(if (left > 0) sealed else sent) }.let { }
                sent = sealed
                room.resetForWrite()
            }
            if (owed == Owed.Nothing) return
            step { steps.takeOwed(room) }
        }
    }

    // ---- ends ----

    /**
     * Ends our direction with close_notify, behind the messages ahead, which have bounds of their own; reads go on. [begins] is told at its turn,
     * and [limit] counts from there. A throw after it means that the alert is not out whole: nothing can follow it.
     */
    suspend fun endWrites(
        limit: Duration,
        begins: () -> Unit,
    ) = order.holding {
        if (library.isReleased) throw TransportException(ClosedFault.Closed)
        begins()
        if (outbound == Outbound.Cut || inbound.value is Inbound.Refused) throw afterACut(TlsIoPhase.Shutdown)
        writeBegins(limit)
        sayCloseNotify()
    }

    /** Our goodbye at a close, within [limit]: close_notify after everything written, or the alert that says why there is none. */
    suspend fun goodbye(limit: Duration): GoodbyeOutcome {
        // Nothing was said yet that an end would confirm, and the handshake has the turn.
        if (settled === Tls.None) return GoodbyeOutcome.PeerGone
        val left = order.take(limit, clock)
        if (left == MessageTurn.PASSED) return GoodbyeOutcome.LimitReached
        try {
            writeBegins(limit, left)
            if (outbound == Outbound.Cut || inbound.value is Inbound.Refused) {
                sendOwedAlone()
                return GoodbyeOutcome.Cut
            }
            if (!ourDirection.end()) return GoodbyeOutcome.AlreadySent
            sayCloseNotify()
            return GoodbyeOutcome.Sent
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportException) {
            return if (e.failure is TransportFailure.Timeout) GoodbyeOutcome.LimitReached else GoodbyeOutcome.PeerGone
        } finally {
            order.give()
        }
    }

    private suspend fun sayCloseNotify() {
        val room = memory.takeRaw(SEALED_ROOM)
        try {
            step {
                if (steps.goodbye(room) == TlsStep.Failed) {
                    throw TransportException(TlsFault.IoFailed(TlsIoPhase.Shutdown, PlatformDetail.Text(getOpenSSLError())))
                }
            }
            sendAll(room)
        } catch (e: Throwable) {
            outbound = Outbound.Cut
            throw e
        } finally {
            memory.giveBackRaw(room)
        }
    }

    private suspend fun sendOwedAlone() {
        if (owed == Owed.Nothing) return
        val room = memory.takeRaw(SEALED_ROOM)
        try {
            sendAll(room)
        } finally {
            memory.giveBackRaw(room)
        }
    }

    private companion object {
        const val NOT_BEGUN = Long.MIN_VALUE

        /** How often a read whose wait is over still goes to a socket that has bytes each time and yields no data. */
        const val PASSES_LATE = 16

        /** Room for what is sealed before it is sent: several records at once, and never less than the longest one. */
        val SEALED_ROOM = (64 * 1024).bytes
    }
}
