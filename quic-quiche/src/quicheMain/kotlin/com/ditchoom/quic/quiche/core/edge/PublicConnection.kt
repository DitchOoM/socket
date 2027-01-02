@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.loop.Published
import com.ditchoom.io.ownWork
import com.ditchoom.io.within
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.BesideTheVpn
import com.ditchoom.quic.EncodedDatagramNegotiation
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.ManagedMemoryStaged
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.PeerRoom
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.quic.QuicName
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.conn.Negotiation
import com.ditchoom.quic.quiche.core.conn.UndeliveredAtEnd
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.CloseWords
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.toPublic
import com.ditchoom.quic.quiche.trace.CloserPlace
import com.ditchoom.quic.quiche.trace.closeCallers
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.StagedMemory
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.Tallied
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * This connection as the public [QuicConnection], once its handshake completed; a connection that ended since is handed
 * out all the same. Raises the end of a connection whose handshake never completed.
 */
internal suspend fun CoreConnection.public(): CoreQuicConnection {
    established()
    return settledPublic()
}

/** [settled], waiting until the handshake settled something. */
internal suspend fun CoreConnection.settledPublic(): CoreQuicConnection =
    settled(edge.handshake.filterIsInstance<HandshakeRecord.Settled>().first())

/**
 * This connection as the public [QuicConnection], with what its handshake settled: at completion, or for a server connection at its
 * client's accepted 0-RTT, which settles the protocol and the resumption before the handshake completes.
 */
internal fun CoreConnection.settled(by: HandshakeRecord.Settled): CoreQuicConnection =
    CoreQuicConnection(this, by.facts(), codes, by.datagrams)

/** [settled], for a server that accepts 0-RTT. */
internal fun CoreConnection.settledEarly(by: HandshakeRecord.Settled): CoreEarlyQuicConnection = CoreEarlyQuicConnection(settled(by))

private fun HandshakeRecord.Settled.facts() = QuicHandshakeFacts(applicationProtocol, resumption, leaf.toPublic(), migration)

/** A [CoreConnection] as the public [QuicConnection]: its streams in their public shapes, and its outcomes as values. */
@Published
internal class CoreQuicConnection(
    private val core: CoreConnection,
    override val handshake: QuicHandshakeFacts,
    private val codes: QuicAbortCodes,
    /** What the handshake settled of datagrams: the endpoint is handed out only when the peer agreed to them. */
    private val negotiation: Negotiation,
) : QuicConnection,
    ObservableQuicLink,
    PeerRoom,
    BesideTheVpn,
    Tallied by core.ledgers {
    private val streams = PublicStreams(core, codes)

    override val remotePort: Int get() = core.remoteAddress.port.number

    override val name: QuicName get() = core.counts.facts.name()

    override fun heldBack(): Duration = core.conn.heldBack()

    override fun givesRoom(): Boolean = core.conn.givesRoom()

    override fun isBesideVpn(): Boolean = core.edge.watch.isBesideVpn()

    override fun observe(
        watch: Watch.On,
        at: Where.Link,
        slowStep: SlowStep,
    ) {
        val memory = core.bufferFactory
        core.edge.watch.observe(watch, at, memory, core.clocks.marks)
        if (memory is StagedMemory) watch.offer(ManagedMemoryStaged(memory.injected.toString(), at))
        core.handlers.observe(watch, at, slowStep)
        core.hearsOfItsLoop(watch, at)
    }

    override fun threw(
        cause: Throwable,
        received: Long,
        sent: Long,
    ) = core.edge.watch.threw(cause, received, sent)

    /** The streams opened in the plain form, which the connection's block cuts when it ends. */
    private val plain = PlainStreams()

    /** How many plain-form streams the connection lists for its block's end. */
    internal fun plainListed(): Int = plain.listed()

    override val identity: QuicConnectionIdentity get() = core.identity
    override val bufferFactory: BufferFactory get() = core.bufferFactory
    override val datagrams: DatagramNegotiation =
        when (negotiation) {
            Negotiation.Negotiated -> DatagramNegotiation.Negotiated(core.coreDatagrams)
            Negotiation.None -> DatagramNegotiation.NotNegotiated
        }

    @InternalQuicApi
    override val encodedDatagrams: EncodedDatagramNegotiation =
        when (negotiation) {
            Negotiation.Negotiated -> EncodedDatagramNegotiation.Negotiated(core.coreDatagrams)
            Negotiation.None -> EncodedDatagramNegotiation.NotNegotiated
        }
    override val dispatcher: CoroutineDispatcher get() = core.handlers.dispatcher()

    /** What a throw out of one of this connection's stream blocks cuts when the block does not say: its owner's [OnThrow]. */
    private val ownership = AtomicReference(Ownership(OnThrow.Cut, NoLayerAbove))

    @InternalQuicApi
    override fun ownedWith(onThrow: OnThrow) = changeOwnership { Ownership(onThrow, it.layer) }

    /** The protocol over this connection, which says its goodbye before a graceful close and adds what it left to the report. */
    @InternalQuicApi
    override fun layerAbove(layer: QuicLayerAbove) = changeOwnership { Ownership(it.onThrow, layer) }

    private inline fun changeOwnership(next: (Ownership) -> Ownership) {
        while (true) {
            val seen = ownership.load()
            if (ownership.compareAndSet(seen, next(seen))) return
        }
    }

    @InternalQuicApi
    override fun onEnded(action: () -> Unit) = core.onEnded(action)

    @InternalQuicApi
    override fun blockEnded() = plain.blockEnded()

    @InternalQuicApi
    override fun whenAcknowledged(
        streams: List<QuicStreamId>,
        within: Duration,
        heard: (List<QuicStreamId>) -> Unit,
    ) = core.whenAcknowledged(streams, within, heard)

    @InternalQuicApi
    override fun peerStreamsSoFar(heard: (Long) -> Unit) = core.peerStreamsSoFar(heard)

    /**
     * Runs [block] as a served connection's block. When it ends, the plain-form streams still open are cut, and the
     * connection closes by how the block ended ([ConnectionBlockEnd]): gracefully after a return; gracefully with NO_ERROR within
     * the options' close linger after a cancellation, which is no failure of the handler; at once with the handler's
     * failure code after a throw.
     */
    suspend fun <R> asBlock(block: suspend (QuicConnection) -> R): R {
        var end: ConnectionBlockEnd = ConnectionBlockEnd.Threw
        try {
            return block(this).also { end = ConnectionBlockEnd.Returned }
        } finally {
            val how = end.settled()
            withContext(NonCancellable) {
                plain.blockEnded()
                when (how) {
                    ConnectionBlockEnd.Returned -> closeAtBlockEnd(UnfinishedWhy.Immediate)
                    // The work will never finish: its streams were cut above, the connection ends gracefully with NO_ERROR.
                    ConnectionBlockEnd.Cancelled -> closeAtBlockEnd(UnfinishedWhy.Cut)
                    ConnectionBlockEnd.Threw -> closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Cut)
                }
            }
        }
    }

    override fun changeStandbyLink(link: StandbyLink): StandbyLinkChange = core.changeStandbyLink(link)

    override val answering: StateFlow<PeerAnswering> get() = core.edge.answers.asRead()

    override fun life(): QuicConnectionLife =
        when (val end = core.end()) {
            is EdgeEnd.Open -> QuicConnectionLife.Open
            is EdgeEnd.Ended -> QuicConnectionLife.Ended(publicEndOf(end.end), end.network)
        }

    /** The end, once a lent channel the connection rode is free again; one that a thread is still inside is told to the observer. */
    override suspend fun awaitQuicEnd(): QuicConnectionEnd {
        val ended =
            core.edge.closed
                .await()
                .end
        core.hold.tellOnce(core.hold.letGo(core.clocks)) { core.edge.watch.reported(listOf(LentChannelStillHeld(linkName()))) }
        return publicEndOf(ended)
    }

    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> =
        bidirectional(wait).also { it.fold({ stream -> plain.opened(stream) }, { }) }

    @InternalQuicApi
    override suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): Outcome<R, StreamNotOpened> =
        placed {
            val stream = bidirectional(wait).orReturn { return@placed Outcome.failed(it) }
            Outcome.ok(
                owning(
                    onThrow,
                    cancelled = { stream.abandonAfterAcked(codes.writeCut) },
                    cut = { stream.abandon(codes.handlerFailed) },
                    finish = { stream.complete() },
                ) { block(stream).also { stream.complete() } },
            )
        }

    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> =
        sendOnly(wait).also { it.fold({ stream -> plain.opened(stream) }, { }) }

    @InternalQuicApi
    override suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): Outcome<R, StreamNotOpened> =
        placed {
            val stream = sendOnly(wait).orReturn { return@placed Outcome.failed(it) }
            Outcome.ok(
                owning(
                    onThrow,
                    cancelled = { stream.resetAfterAcked(codes.writeCut) },
                    cut = { stream.cut(codes.handlerFailed) },
                    finish = { stream.complete() },
                ) { block(stream).also { stream.complete() } },
            )
        }

    override suspend fun acceptEach(each: suspend (QuicStream) -> Unit): End = eachBidirectional { confirmed(it, each) }

    override suspend fun acceptUniEach(each: suspend (QuicReceiveStream) -> Unit): End = eachReceiveOnly { confirmed(it, each) }

    /** Every bidirectional stream the peer opens, as it arrives: only a server that accepts 0-RTT has an early one, and hands it to its app. */
    suspend fun eachBidirectional(each: suspend (com.ditchoom.io.Arrival<QuicStream>) -> Unit): End =
        accepting(Handled.Bidirectional, StreamOnThrow.Inherit) { incoming ->
            when (incoming) {
                is CoreBidiStream -> each(arrivalOf(incoming, incoming.receive))
                is CoreReceiveStream -> raise(Raised.NoSuchDirection(incoming.id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
            }
        }

    /** As [eachBidirectional], for the receive-only streams. */
    suspend fun eachReceiveOnly(each: suspend (com.ditchoom.io.Arrival<QuicReceiveStream>) -> Unit): End =
        accepting(Handled.Unidirectional, StreamOnThrow.Inherit) { incoming ->
            when (incoming) {
                is CoreReceiveStream -> each(arrivalOf(incoming, incoming))
                is CoreBidiStream -> raise(Raised.NoSuchDirection(incoming.id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
            }
        }

    /**
     * Hands the stream of [arrival] to [each] once its bytes can be no replay. The wait is the stream's own coroutine's, so no other stream waits
     * with it; a connection whose handshake never completed has no stream to hand over.
     */
    private suspend fun <S> confirmed(
        arrival: com.ditchoom.io.Arrival<S>,
        each: suspend (S) -> Unit,
    ) = when (arrival) {
        is com.ditchoom.io.Arrival.Confirmed -> each(arrival.stream)
        is com.ditchoom.io.Arrival.Early -> arrival.confirmed().fold({ each(it) }, { })
    }

    override suspend fun acceptEachStreamBlock(
        onThrow: StreamOnThrow,
        handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
    ): End =
        // An early stream is handed over at once and its reads wait for the handshake to be confirmed (or end with the
        // connection), so a handler never reads unconfirmed bytes.
        accepting(Handled.Both, onThrow) { stream ->
            when (stream) {
                is CoreBidiStream -> handler(stream)
                is CoreReceiveStream -> handler(stream)
            }
        }

    /** The streams the peer opens of [kinds], each handed to [each] as [handle] says; answers how the connection ended. */
    private suspend fun accepting(
        kinds: Handled,
        onThrow: StreamOnThrow,
        each: suspend (CoreIncoming) -> Unit,
    ): End =
        when (
            val handled =
                core.acceptEachStream(
                    kinds,
                    streams::incoming,
                    { it.handlerFailed(codes.handlerFailed) },
                ) { handle(it, onThrow, each) }
        ) {
            is StreamsHandled.Ended -> publicEndOf(handled.end).asEnd()
            is StreamsHandled.AlreadyHandling -> raise(Raised.StreamsHandled, QuicCloseCircumstance.Ended)
        }

    /** [stream] as the app is handed it: confirmed, or an early handle that gives the stream once its handshake is waited for or its replay accepted. */
    private fun <S : CoreIncoming> arrivalOf(
        stream: S,
        receive: CoreReceiveStream,
    ): com.ditchoom.io.Arrival<S> =
        when (receive.arrival) {
            Arrival.Confirmed ->
                com.ditchoom.io.Arrival
                    .Confirmed(stream)
            Arrival.Early -> CoreEarlyArrival(stream, core, receive)
        }

    override suspend fun close(
        code: QuicAppErrorCode,
        reason: String,
        within: Duration,
    ): ShutdownReport =
        ended(CloseAsker.App, Shutdown.Graceful(within), UnfinishedWhy.Immediate) {
            core.close(CloseChoice.Graceful(limitOf(within), DrainUntil.Acknowledged, appWords(code, reason)), it)
        }

    override suspend fun abort(
        code: QuicAppErrorCode,
        reason: String,
    ) {
        ended(CloseAsker.App, Shutdown.Immediate, UnfinishedWhy.Immediate) { core.close(CloseChoice.Immediate(appWords(code, reason)), it) }
    }

    @InternalQuicApi
    override suspend fun closeAs(
        how: Shutdown,
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport = ended(by, how, why) { core.close(coreChoiceOf(how, why), it) }

    @InternalQuicApi
    override suspend fun closeAtBlockEnd(why: UnfinishedWhy): ShutdownReport =
        ended(CloseAsker.App, Shutdown.Graceful(), why) { core.closeAsConfigured(it) }

    /** Closes as [close] says, waits until the connection ended, quiche freed it and what every queue held is in the book, and answers what it left undelivered. */
    private suspend fun ended(
        by: CloseAsker,
        how: Shutdown,
        why: UnfinishedWhy,
        close: suspend (CloseAsker) -> CloseOutcome,
    ): ShutdownReport =
        if (core.edge.isRecorded) {
            closeCallers.closing { endedAt(it, by, how, why, close) }
        } else {
            endedAt(CloserPlace.ItsOwn, by, how, why, close)
        }

    /** As [ended]; the caller goes on at [place]. */
    private suspend fun endedAt(
        place: CloserPlace,
        by: CloseAsker,
        how: Shutdown,
        why: UnfinishedWhy,
        close: suspend (CloseAsker) -> CloseOutcome,
    ): ShutdownReport {
        // The layer above ends first: its goodbye, then every request it carries, within the close's own limit.
        if (how is Shutdown.Graceful) core.clocks.monotonic.within(how.within, { }) { ownership.load().layer.finish() }
        val outcome = close(by)
        core.book.everyEndIsIn()
        // The last wait: from here on the caller's own code runs where this one woke it.
        core.edge.freed.await(place)
        return reportOf(outcome, by, how, why, core.hold.letGo(core.clocks))
    }

    /** One report, whoever asked and however often. Confirmed only when the end was read out and its stream accounts (QUIC's acks) are empty: else HandedOver. */
    private fun reportOf(
        outcome: CloseOutcome,
        by: CloseAsker,
        how: Shutdown,
        asked: UnfinishedWhy,
        letGo: LetGo,
    ): ShutdownReport {
        val ended =
            when (val end = core.edge.end()) {
                is EdgeEnd.Ended -> end
                EdgeEnd.Open -> return handedOver()
            }
        val left = core.unfinishedOf(ended, outcome.whyUnfinished(ended, how, asked), linkName(), ownership.load().layer)
        val unfinished = left.plusHeld(letGo) { linkName() }
        // An owner that asked tells what its end left itself; this tells what a close the app (or the library) asked left.
        if (by !is CloseAsker.Owner) {
            core.edge.watch.reported(left)
            core.hold.tellOnce(letGo) { core.edge.watch.reported(listOf(LentChannelStillHeld(linkName()))) }
        }
        val unseen = if (ended.held.undelivered is UndeliveredAtEnd.NotRead) 1 else 0
        return shutdownReportOf(unfinished, unseen)
    }

    private fun coreChoiceOf(
        how: Shutdown,
        why: UnfinishedWhy,
    ): CloseChoice =
        when (how) {
            is Shutdown.Graceful ->
                CloseChoice.Graceful(limitOf(how.within), DrainUntil.Acknowledged)
            is Shutdown.Immediate ->
                CloseChoice.Immediate(
                    if (why is UnfinishedWhy.Cut) QuicError.ApplicationError(codes.handlerFailed.value) else QuicError.NoError,
                )
        }

    /** What this connection's facts are named by: its watched name, else one from its session. */
    private fun linkName(): Where.Link =
        when (val named = name) {
            is QuicName.Named -> named.link
            QuicName.Unnamed -> Where.Link("quic#${core.identity.session.hex}")
        }

    override suspend fun stats(): QuicStatsRead = core.stats()

    private suspend inline fun bidirectional(wait: Deadline): Outcome<CoreBidiStream, StreamNotOpened> = streams.openBoth(core, wait)

    private suspend inline fun sendOnly(wait: Deadline): Outcome<CoreSendStream, StreamNotOpened> = streams.openSending(core, wait)

    /**
     * Runs [handler] on [stream], then completes the stream it returned from. A throw is [onThrow]'s: the stream is reset
     * ([OnThrow.Cut]), finished as if the handler had returned ([OnThrow.Finish]), or the connection is cut
     * ([StreamOnThrow.CutConnection]); a cancelled handler resets its stream once what it wrote is acknowledged.
     */
    private suspend fun handle(
        stream: CoreIncoming,
        onThrow: StreamOnThrow,
        handler: suspend (CoreIncoming) -> Unit,
    ) {
        streamCode(
            thrown = { failure ->
                told(
                    failure,
                    onThrow,
                    cancelled = { stream.handlerCancelled(codes.writeCut) },
                    // The acceptor ends the stream, once it reported the failure.
                    cut = {},
                    finish = {
                        when (stream) {
                            is CoreBidiStream -> stream.complete()
                            is CoreReceiveStream -> stream.complete()
                        }
                    },
                )
            },
            body = {
                handler(stream)
                when (stream) {
                    is CoreBidiStream -> stream.complete()
                    is CoreReceiveStream -> stream.complete()
                }
            },
        )
    }

    /**
     * What a throw [failure] out of a stream's block does, as the owner's rule says: a cancellation runs [cancelled]; otherwise
     * [cut] resets the stream, [finish] ends it as if the block had returned, or the connection is cut as well. Answers whether
     * the throw goes on to the caller: every one does but a finished stream's.
     */
    private suspend inline fun told(
        failure: Throwable,
        onThrow: StreamOnThrow,
        cancelled: () -> Unit,
        cut: () -> Unit,
        finish: suspend () -> Unit,
    ): Boolean {
        if (failure is CancellationException) {
            cancelled()
            return true
        }
        return when (resolved(onThrow)) {
            Thrown.CutsStream -> {
                cut()
                true
            }
            Thrown.FinishesStream -> {
                finish()
                false
            }
            Thrown.CutsConnection -> {
                cut()
                abort(codes.handlerFailed)
                true
            }
        }
    }

    /** What [onThrow] cuts, with the connection's own [OnThrow] where it says [StreamOnThrow.Inherit]. */
    private fun resolved(onThrow: StreamOnThrow): Thrown =
        when (onThrow) {
            is StreamOnThrow.Inherit -> resolved(ownership.load().onThrow)
            is OnThrow.Cut -> Thrown.CutsStream
            is OnThrow.Finish -> Thrown.FinishesStream
            is StreamOnThrow.CutConnection -> Thrown.CutsConnection
        }

    /**
     * Runs [block], which owns a stream and completes it. A throw is [onThrow]'s, as [handle] says, and the throw goes on;
     * a cancellation runs [cancelled], which resets the stream once what it wrote is acknowledged; [cut] resets it now.
     */
    private suspend inline fun <R> owning(
        onThrow: StreamOnThrow,
        cancelled: () -> Unit,
        cut: () -> Unit,
        finish: suspend () -> Unit,
        block: suspend () -> R,
    ): R = streamCodeThrough(thrown = { failure -> told(failure, onThrow, cancelled, cut, finish) }, body = block)

    /** Runs [block] on this connection's lane of its endpoint's handler pool, or on [ownWork] once the endpoint stopped. */
    private suspend fun <R> placed(block: suspend () -> R): R =
        when (val entry = core.handlers.enter()) {
            is LaneEntry.Entered ->
                try {
                    withContext(core.handlers.placingBlock(entry.lane, core.ops) + HandlerSite.Unnamed) { block() }
                } finally {
                    core.handlers.left()
                }
            is LaneEntry.Refused -> withContext(ownWork) { block() }
        }
}

/** The longest limit a graceful close is given: a longer one is this long. */
private val LONGEST_LIMIT = 365.days

/** [within] as a graceful close's limit. */
private fun limitOf(within: Duration): Long = within.coerceIn(Duration.ZERO, LONGEST_LIMIT).inWholeNanoseconds

/** What an application's own close tells the peer: always an application's code, never one of QUIC's. */
private fun appWords(
    code: QuicAppErrorCode,
    reason: String,
) = CloseWords(QuicError.ApplicationError(code.value), reason)

/** What a throw out of a stream's block or handler cuts, once the connection's own choice is resolved. */
private enum class Thrown { CutsStream, FinishesStream, CutsConnection }

/** What an owner and a protocol above a connection set on it: the throw rule of its stream blocks, and the layer that ends before it. */
private class Ownership(
    val onThrow: OnThrow,
    val layer: QuicLayerAbove,
)
