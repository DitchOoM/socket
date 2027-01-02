@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalSansIoApi::class,
    InternalBufferApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Portion
import com.ditchoom.io.ReadsGiven
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.LastWord
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import com.ditchoom.tcp.internal.seat.LinuxSeatChannel
import com.ditchoom.tcp.internal.seat.LinuxUnsentSocket
import com.ditchoom.tcp.internal.seat.RawChunks
import com.ditchoom.tcp.internal.seat.SeatFeedPort
import com.ditchoom.tcp.internal.seat.SeatedLink
import com.ditchoom.tcp.internal.seat.TcpSeat
import com.ditchoom.tcp.internal.seat.UnsentLimit
import com.ditchoom.tcp.internal.seat.UnsentRule
import com.ditchoom.tcp.internal.seat.UnsentToldTo
import com.ditchoom.tcp.internal.seat.WhoReads
import com.ditchoom.tcp.internal.seat.awaitBytes
import com.ditchoom.tcp.internal.seat.closedBeforeReceiving
import com.ditchoom.tcp.internal.seat.endWithin
import com.ditchoom.tcp.internal.seat.finishWithin
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.tcp.internal.seat.installOnSeat
import com.ditchoom.tcp.internal.seat.ioThreads
import com.ditchoom.tcp.internal.seat.notSeated
import com.ditchoom.tcp.internal.seat.sharedSeatReads
import com.ditchoom.tcp.internal.seat.stallNow
import com.ditchoom.tcp.internal.seat.takenInPlace
import com.ditchoom.tcp.internal.seat.takesAllInPlace
import com.ditchoom.tcp.internal.seat.unwrappedAll
import com.ditchoom.tcp.seat.ditchoom_seat_connect
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.asThisDeviceSays
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import platform.posix.EINPROGRESS
import platform.posix.POLLIN
import platform.posix.ioctl
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A TCP connection on the shared owned loops ([TcpSeat] over epoll): read and written on the caller's thread while the socket can take
 * it, waiting on a loop when it cannot. A connection that waits holds no buffer. The logic of its reads, writes, close and reset is the
 * seat's, the one the JVM's and Android's connections run on; here are the descriptor and its errnos. TLS ([LinuxTlsRecords]) is a layer
 * over the same seat: it seals into memory the seat sends, and opens what the seat read.
 */
internal abstract class EpollTcpConnection(
    protected val config: TcpConfig,
    /** Where its seats run. */
    private val loops: ChannelLoopGroup,
) : TcpEngine,
    KernelAcks,
    SendProgress,
    LoopReceivable,
    SeatedLink {
    /** Whose the socket is: a close or a reset that began has closed it to callers, whatever the socket still does. */
    private val life = SocketClaim<Seat>()

    private lateinit var descriptor: SeatedDescriptor

    /** Read only once [life] has a socket: [seated] sets it first. */
    private lateinit var seat: TcpSeat

    /** Whether this side ended its own direction ([closeWrite]). */
    protected val ourDirection = OurDirection()

    private val whoReads = WhoReads()

    /** Where reads and staged writes take their buffers: the injected factory, through a pool that is empty while the connection is quiet. */
    private val ownBuffers = lazy { ReadBufferSource(config, WhenQuiet.GivesBack(config.clocks.monotonic, ioThreads)) }

    /** What the connection's bytes are to the socket: themselves, or records. */
    private sealed interface Layer {
        data object Plain : Layer

        class Records(
            val tls: LinuxTlsRecords,
        ) : Layer
    }

    /** Set once, before the handshake begins and so before anyone reads or writes. */
    @Volatile
    private var layer: Layer = Layer.Plain

    private val chunks = RawChunks(readSource(), AdaptiveReadSize(config.io.readBufferSize))

    private fun readSource() = if (config.bufferFactory === TcpConfig.Default.bufferFactory) sharedSeatReads else ownBuffers.value

    final override val scopedReads = TcpReads(SeatChunks(), Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory)

    final override val scopedSends = ScopedSends(SeatWrites(), scopedReads, { config.sendBudget }) { config.bufferFactory }

    final override val port: FeedPort = SeatFeedPort(this)

    override val given: EngineGiven get() = EngineGiven.of(EnginePart.By(this), EnginePart.No, EnginePart.By(this))

    /** What the kernel's send queue shows (see [unackedBytes]): the count, or [ArrivalAtClose.Unseen] once the descriptor is closed. */
    override fun arrivalAtClose(): ArrivalAtClose = arrival()

    final override val linkSeat: TcpSeat get() = seat
    final override val linkClock: Clock get() = config.clocks.monotonic

    final override fun takesInPlace(buffer: ReadBuffer): Boolean = takenInPlace(buffer.unwrapFully())

    override val tls: Tls
        get() =
            when (val now = layer) {
                Layer.Plain -> Tls.None
                is Layer.Records -> now.tls.settled
            }
    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes
    override val writePolicy: Deadline get() = config.writePolicy

    /** False from the moment a close begins, not from when the socket is closed: a read ended by that close sees it. */
    final override val isOpen: Boolean get() = life.isOpen && descriptor.isOpen()

    /**
     * A seat for [fd] on the next shared loop: this connection's once it is [seated], a dial's attempt until then. When the system has no loop
     * to give, this throws why and [fd] is still the caller's to close.
     */
    protected fun seatFor(
        fd: Int,
        dialing: WhileDialing,
    ): Seat {
        // Before the descriptor is owned: from there on only its owner closes it.
        val loop = loops.next { none -> throw notSeated(none, dialing) }
        val held = SeatedDescriptor(fd)
        val limit = UnsentLimit.KernelKept(UnsentRule(), LinuxUnsentSocket(held), UnsentToldTo(scopedReads))
        return Seat(held, TcpSeat(LinuxSeatChannel(held, ourDirection), loop, chunks, limit, config.bufferFactory))
    }

    protected class Seat(
        val descriptor: SeatedDescriptor,
        val seat: TcpSeat,
    ) : ClaimedSocket {
        /** Any thread: nobody uses it, or it is given up. */
        fun close() {
            seat.close()
            descriptor.shut(LastWord.End)
        }
    }

    /** The connection's own socket from now on; false when the connection was closed meanwhile, and the socket is then closed. */
    protected fun seated(on: Seat): Boolean {
        descriptor = on.descriptor
        seat = on.seat
        seat.lateTell = scopedReads
        seat.handoffs = scopedReads
        scopedReads.servedBy(seat.loop.port.watch)
        if (life.give(on) == SocketClaim.Given.ToTheConnection) return true
        on.close()
        return false
    }

    /** The opener's last step: a connection that ended while it was set up is not handed over as open. Whoever ended it frees what it had. */
    protected fun handOver(during: SocketOperation) = life.handedOver(during)

    private fun requireOpen(): TcpSeat {
        if (isOpen) return seat
        throw TransportException(if (life.isUnconnected) ClosedFault.NotConnected else ClosedFault.Closed)
    }

    /** [call] with the descriptor while it is open, else [gone]. */
    internal fun <T> withDescriptorOr(
        gone: T,
        call: (fd: Int) -> T,
    ): T = if (::descriptor.isInitialized) descriptor.use(gone) { fd -> call(fd) } else gone

    override suspend fun localPort(): ConnectionPort = connectionPortOf(withDescriptorOr(0) { getLocalPort(it) })

    override suspend fun remotePort(): ConnectionPort = connectionPortOf(withDescriptorOr(0) { getRemotePort(it) })

    override fun unackedBytes(): Long =
        withDescriptorOr(-1L) { fd ->
            memScoped {
                val queued = alloc<IntVar>()
                if (ioctl(fd, SIOCOUTQ_REQUEST.convert(), queued.ptr) == 0) queued.value.toLong() else -1L
            }
        }

    override suspend fun sendProgress(): Long = withDescriptorOr(0L, ::bytesAcked)

    // ---- reads ----

    private val endOfStream: () -> Throwable = {
        TransportException(if (isOpen) TransportFailure.Closed.EndOfStream else ClosedFault.ClosedDuring(SocketOperation.Read))
    }

    private inner class SeatChunks : ChunkReads {
        override fun now(): Any = asked { seat.reader.readNow(endOfStream) }

        override fun look(): Any = asked { seat.reader.look(endOfStream) }

        private inline fun asked(channel: () -> Any): Any {
            if (!isOpen || layer !== Layer.Plain) return NotNow
            return whoReads.readOr(taken = { NotNow }, channel)
        }

        // The loop decodes a frame only out of what it read, which under TLS are records.
        override val placesFrames: Boolean get() = layer === Layer.Plain

        override fun owesTurn(): Boolean = ::seat.isInitialized && seat.reader.owesTurn()

        override suspend fun giveTurn() = if (::seat.isInitialized) seat.reader.giveTurn() else yield()

        override fun placing(ask: LoopFrameAsk?) = if (layer === Layer.Plain) seat.reader.placing(ask) else Unit

        override suspend fun next(deadline: Duration): Any = translateRead { lendable(deadline) }.erased()

        override fun late(): ReadBuffer = ReadBuffer.EMPTY_BUFFER

        private suspend fun lendable(deadline: Duration): ReadBuffer {
            val from = requireOpen()
            return when (val now = layer) {
                Layer.Plain -> whoReads.reading { from.awaitBytes(deadline, endOfStream) }
                is Layer.Records -> now.tls.read(deadline)
            }
        }

        override fun giveBack(bytes: ReadBuffer) = if (bytes is PlatformBuffer) chunks.giveBack(bytes) else bytes.freeIfNeeded()

        override fun handOver(bytes: ReadBuffer): ByteSegments? =
            if (bytes is PlatformBuffer) byteSegmentsOfChunk(chunks.owned(bytes)) else null
    }

    final override fun installOnLoop(
        receiver: FrameFeed<*>,
        given: ReadsGiven,
    ): TcpReceiving {
        if (!isOpen) return closedBeforeReceiving()
        // TLS opens its records in the reader's own turn: a worker runs the same callback.
        if (layer !== Layer.Plain) return receiver.runOnWorkers(this)
        return installOnSeat(receiver, given, port, whoReads)
    }

    // ---- writes ----

    private inner class SeatWrites : WriteRoute {
        override val clock: Clock get() = linkClock

        private fun mayGoNow(): Boolean = isOpen && layer === Layer.Plain

        override fun now(bytes: ReadBuffer): Any =
            if (mayGoNow() && takesInPlace(bytes)) seat.writer.writeNow(bytes.unwrapFully()) else NotNow

        override fun nowGroup(buffers: List<ReadBuffer>): Any =
            if (mayGoNow() && takesAllInPlace(buffers)) seat.writer.writeGroupNow(unwrappedAll(buffers)) else NotNow

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = gathered(buffers, deadline)

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = writeInOrder(bytes, deadline) { writeWhole(bytes, deadline) }

        override suspend fun writePortion(portion: Portion) {
            if (!takesAllInPlace(portion)) return super.writePortion(portion)
            val to = requireOpen()
            val now = layer
            if (now is Layer.Records) now.tls.writePortion(portion) else to.writer.writePortion(portion)
        }
    }

    /** All of [buffer]; what is left in it was not taken in time. Throws how the link ended. */
    private suspend fun writeWhole(
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        val to = requireOpen()
        val now = layer
        if (now is Layer.Records) {
            now.tls.write(buffer, deadline)
            return
        }
        val written =
            if (takesInPlace(buffer)) {
                to.writer.writeWithin(buffer.unwrapFully(), deadline, linkClock)
            } else {
                writeStaged(listOf(buffer), deadline)
            }
        wholeOrThrown(written, deadline)
    }

    /** The buffers go in one gather, which a short send resumes at the exact byte, across buffers; under TLS their records are sent together. */
    private suspend fun gathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        val to = requireOpen()
        val now = layer
        if (now is Layer.Records) {
            now.tls.writeAll(buffers, deadline)
            return
        }
        val written =
            if (takesAllInPlace(buffers)) {
                to.writer.writeGroupWithin(unwrappedAll(buffers), deadline, linkClock)
            } else {
                writeStaged(buffers, deadline)
            }
        wholeOrThrown(written, deadline)
    }

    private fun wholeOrThrown(
        written: Written,
        deadline: Duration,
    ): Int =
        written.orPassed { left ->
            // Part of the message may be out: nothing can follow a part, so the link ends. Nothing of it left: the link goes on.
            if (left > 0) abort()
            throw TransportException(TransportFailure.Timeout.Write(deadline, seat.loop.stallNow(), left.toLong()))
        }

    /** One message of which the socket cannot take some memory where it lies: that is copied, a pooled piece at a time. */
    private suspend fun writeStaged(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Written {
        val pieces = Pieces(ownBuffers.value.acquire(minOf(buffers.maxOf { it.remaining() }, STAGED_AT_ONCE).bytes))
        try {
            return seat.writer.writeStagedWithin(buffers.map { it.unwrapFully() }, pieces, deadline, linkClock).also {
                if (it.isWhole) buffers.movedPastWritten()
            }
        } finally {
            ownBuffers.value.giveBack(pieces.room)
        }
    }

    private class Pieces(
        val room: PlatformBuffer,
    ) : StagedPieces {
        override val bytes: Int get() = STAGED_AT_ONCE

        override fun takes(buffer: ReadBuffer): Boolean = !takenInPlace(buffer)

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): ReadBuffer {
            room.resetForWrite()
            room.set(0, source, from, length)
            room.position(length)
            room.resetForRead()
            return room
        }
    }

    // ---- ends ----

    /** Ends our direction after every byte written: close_notify first under TLS, then a FIN. Reads go on. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        endingOurDirection(writesLeft = { if (layer === Layer.Plain) requireOpen().writer.endWrites() }) {
            val on = requireOpen()
            ourDirection.endWith(abort = ::abort) { begins ->
                val channel = on.channel as LinuxSeatChannel
                when (val now = layer) {
                    Layer.Plain -> {
                        begins()
                        channel.finishWrites()
                    }
                    is Layer.Records -> {
                        now.tls.endWrites(goodbyeLimit(writePolicy), begins)
                        // The close_notify that went is our end (RFC 8446 section 6.1): whether the peer reset the connection since is no part of it.
                        channel.endOutput()
                    }
                }
            }
        }

    /** Completed by a close or a reset: a connect in progress ends then. */
    protected val closeRequested = CompletableDeferred<Unit>()

    /** Closed to callers from now; whether there is a socket to close, which the first caller closes. */
    private fun beginClosing(): Boolean = ended() is SocketClaim.End.First

    /** Closed to callers from now; the socket this found, whoever ended it. */
    private fun ended(): SocketClaim.End<Seat> {
        val end = life.end()
        closeRequested.complete(Unit)
        if (end is SocketClaim.End.First) end.socket.descriptor.closeBegins()
        return end
    }

    /** The socket of an open that failed, closed at once. Whoever ended the connection before closes its own. */
    protected fun letGoOfSocket() {
        val end = ended()
        if (end is SocketClaim.End.First) end.socket.close()
    }

    /** The end of this connection's memory: what its own pool keeps goes back to the factory, and a buffer still out is freed when it comes back. */
    protected fun releaseBuffers() {
        when (val now = layer) {
            Layer.Plain -> Unit
            is Layer.Records -> now.tls.release()
        }
        scopedSends.close()
        if (ownBuffers.isInitialized()) ownBuffers.value.close()
    }

    /**
     * The seat ends our direction (the FIN) after everything written, reads and drops what still arrives until the peer's end or the goodbye's
     * limit, and only then is the descriptor closed: a close with bytes unread would reset the connection, and a reset lets the peer's stack
     * throw away what it has not read. The loop does all of it; the caller's close returns at once.
     */
    override suspend fun close() =
        // What is queued leaves first, in the background; then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) {
            scopedReads.askedClose(CloseWaits.Nothing)
            val hadSocket = beginClosing()
            when (val now = layer) {
                Layer.Plain -> endWithin(hadSocket, goodbyeLimit(writePolicy))
                // A close after the first leaves the goodbye under way alone.
                is Layer.Records -> if (hadSocket) closeAfterGoodbye(now.tls) else Unit
            }
        }

    /** The seat's own end, over within [limit]; then the connection's memory, and last the observer is told. */
    private fun endWithin(
        hadSocket: Boolean,
        limit: Duration,
    ) {
        try {
            if (hadSocket) seat.endWithin(limit, linkClock)
        } finally {
            releaseBuffers()
            // Told last: the end, then what the connection still holds once its pools gave their memory back.
            scopedReads.close()
        }
    }

    /**
     * Our TLS goodbye, then the seat's end: one limit for both. It runs in this turn until it must wait (a full socket, a write under way), and
     * then on its own: the caller's close returns.
     */
    private fun closeAfterGoodbye(tls: LinuxTlsRecords) {
        val limit = goodbyeLimit(writePolicy)
        val until = linkClock.now().after(limit)
        // Nobody waits for it: what it throws is told to the observer as the link's end.
        CoroutineScope(ioThreads).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val said = tls.goodbye(limit)
                // Part of a message, or of the alert, is out: an end after it would tell the peer that the part is all.
                if (said == GoodbyeOutcome.LimitReached) seat.abort()
                goodbyeSaid(said)
            } catch (e: Throwable) {
                scopedReads.threw(e)
            } finally {
                endWithin(hadSocket = true, (until.raw - linkClock.now().raw).nanoseconds.coerceAtLeast(Duration.ZERO))
            }
        }
    }

    private enum class Goodbye { Untold, Told }

    private val goodbye = AtomicReference(Goodbye.Untold)

    private fun goodbyeSaid(outcome: GoodbyeOutcome) {
        if (goodbye.compareAndSet(Goodbye.Untold, Goodbye.Told)) scopedReads.goodbye(outcome)
    }

    /** Resets the connection now: closed to callers at once, the reset itself is the loop's next turn. */
    override fun abort() = resetFor(TransportException(ClosedFault.Closed))

    /** Reads and writes under way are told [why]. */
    private fun resetFor(why: Throwable) {
        if (layer !== Layer.Plain) goodbyeSaid(GoodbyeOutcome.Aborted)
        scopedReads.askedClose(CloseWaits.Immediate)
        when (val end = ended()) {
            // Also after a close began: its drain is turned into the reset.
            is SocketClaim.End.OfSocket -> end.socket.seat.abort(why)
            // A dial that ends from here on closes its own.
            SocketClaim.End.NoSocket -> Unit
        }
        releaseBuffers()
        scopedReads.close()
    }

    // ---- TLS ----

    private val endUnconfirmed: () -> Throwable = {
        TransportException(if (isOpen) TransportFailure.Closed.EndUnconfirmed else ClosedFault.ClosedDuring(SocketOperation.Read))
    }

    /** The seat as TLS's records see it. */
    private inner class SeatWire : TlsWire {
        override suspend fun receive(within: Duration): PlatformBuffer = seat.awaitBytes(within, endUnconfirmed)

        override fun giveBack(bytes: PlatformBuffer) = chunks.giveBack(bytes)

        override fun putBack(bytes: PlatformBuffer) = seat.reader.unread(bytes)

        override suspend fun send(
            sealed: PlatformBuffer,
            within: Duration,
        ): Written = seat.writer.writeWithin(sealed, within, linkClock)

        override fun stall(): LocalStall = seat.loop.stallNow()

        override suspend fun <T : Any> unlessClosed(wait: suspend () -> T): T =
            raceUnlessClosed(closeRequested, closeWon = { }, race = wait)

        override fun apart(send: suspend () -> Unit) {
            CoroutineScope(ioThreads).startOwed(begins = Begins.WhileActive, work = send) { }
        }

        override fun cut() = resetFor(TransportException(ClosedFault.WriteCancelledInFlight))
    }

    /**
     * The handshake of the seated connection as the end that [make] makes. However it fails, or is cancelled, nothing of it is left: the
     * socket is closed, after the alert that says why when the refusal was ours.
     */
    protected suspend fun shakeHands(
        arrival: Arrival = Arrival.Unwatched,
        make: () -> LinuxTlsEnd,
    ) {
        try {
            val tls =
                LinuxTlsRecords(
                    make(),
                    SeatWire(),
                    readSource(),
                    config.io.readBufferSize,
                    linkClock,
                    ourDirection,
                    answerWithin = goodbyeLimit(writePolicy),
                )
            layer = Layer.Records(tls)
            try {
                tls.handshake(arrival)
            } catch (stopped: CancellationException) {
                // Its bound passed, as a rule: whether the peer was quiet or a wake-up was lost is told by the descriptor now.
                val look = withDescriptorOr("closed") { HandshakeWitness.descriptorLook(it, POLLIN.toShort()) }
                FailureDetail.note("TLS handshake stopped while it waited; ssl state: ${tls.standing()}; $look")
                throw stopped
            }
        } catch (e: Throwable) {
            val refused = e is TransportException && e.failure is TransportFailure.Tls
            if (beginClosing() && !(refused && seat.finishWithin(goodbyeLimit(writePolicy), linkClock))) {
                seat.close()
                descriptor.shut(LastWord.End)
            }
            releaseBuffers()
            throw e
        }
    }

    override fun toString() = "${this::class.simpleName}(open=${life.isOpen})"

    private companion object {
        /** The most bytes of a message staged at once, so a large foreign buffer never holds a large pooled buffer. */
        const val STAGED_AT_ONCE = 64 * 1024
    }
}

/** The client side, dialled through a seat for each attempt. */
internal class EpollTcpClientConnection(
    config: TcpConfig,
    private val binding: NetworkBinding,
    private val contexts: LinuxTlsContexts = LinuxTlsContexts.Process,
) : EpollTcpConnection(config, TcpSeat.loops),
    TcpClientEngine {
    /** The channel of the attempt that won, ended by a close as well as by its own outcome. */
    private suspend fun dialled(to: Dial) =
        raceUnlessClosed(closeRequested, closeWon = { it.close() }) {
            connectRace(
                candidates = config.transport.endpointsOf(to),
                dialedOf = { Dialed.Endpoint(it, to) },
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = { it.close() },
            ) { candidate ->
                config.transport.admitWithin(candidate, to, DialTransport.Stream)
                attempt(candidate, Dialed.Endpoint(candidate, to))
            }
        }

    override suspend fun open(to: Dial) {
        val began = linkClock.now()
        try {
            val won = asThisDeviceSays { dialled(to) }
            if (!seated(won)) throw closedWhileOpening(SocketOperation.Connect)
            try {
                val tls = config.tls
                if (tls != null) {
                    // The handshake, as a whole, fits under what is left of the dial's budget: its one bound.
                    val left = config.connectTimeout - (linkClock.now().raw - began.raw).nanoseconds
                    linkClock.within(left, { throw connectTimedOut(config.connectTimeout, Dialed.Target(to)) }) {
                        shakeHands { LinuxTlsEnd.Client.to(to, tls, contexts) }
                    }
                }
                handOver(SocketOperation.Connect)
            } catch (e: Throwable) {
                // The handshake may be done and its bound or the caller's cancel still end this open: the socket has no other owner then.
                letGoOfSocket()
                throw e
            }
        } catch (e: Throwable) {
            releaseBuffers()
            throw e
        }
    }

    private suspend fun attempt(
        candidate: SocketAddress,
        dialed: Dialed,
    ): Seat {
        val dialing = WhileDialing.To(dialed)
        return withAddressRecord(candidate, dialed) { address ->
            val fd = dialSocket(address.ai_family, config.options, binding, dialing)
            val attempt = orClosed(fd) { seatFor(fd, dialing) }
            try {
                linkClock.within(config.connectTimeout, { throw connectTimedOut(config.connectTimeout, dialed) }) {
                    // No memory for the SYN: the kernel put the socket back as it was, so the same connect is made again after a pause.
                    var step = 0
                    var started = ditchoom_seat_connect(fd, address.ai_addr, address.ai_addrlen.toInt())
                    while (started < 0 && StreamAnswer.isShortage(started)) {
                        linkClock.sleepUntil(linkClock.now().after(pauseMillis(step++).milliseconds))
                        started = ditchoom_seat_connect(fd, address.ai_addr, address.ai_addrlen.toInt())
                    }
                    if (started != 0 && started != -EINPROGRESS) throw mapErrnoToException(-started, "connect", dialing)
                    attempt.seat.connect(dialing) { started == 0 }
                    refuseItself(fd, dialed)
                }
                attempt
            } catch (e: Throwable) {
                attempt.close()
                throw e
            }
        }
    }
}

/**
 * The server side of an accepted connection. Its descriptor is non-blocking and has its options; when this throws, it is the caller's to close.
 * Under TLS it carries nothing until [acceptTls] returned.
 */
internal class EpollAcceptedConnection(
    fd: Int,
    config: TcpConfig,
    loops: ChannelLoopGroup,
) : EpollTcpConnection(config, loops) {
    init {
        seated(seatFor(fd, WhileDialing.Not(SocketOperation.Accept)))
    }

    /** The server's handshake under [tls]. What it throws is the connection's refusal, and the connection is closed then. */
    suspend fun acceptTls(
        tls: LinuxServerTls,
        arrival: Arrival,
    ) {
        shakeHands(arrival) { LinuxTlsEnd.Server.of(tls, config.bufferFactory) }
        handOver(SocketOperation.Accept)
    }
}
