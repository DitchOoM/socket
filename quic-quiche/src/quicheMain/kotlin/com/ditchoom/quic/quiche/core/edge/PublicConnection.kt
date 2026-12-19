@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.IoDsl
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.ManagedMemoryStaged
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicDatagrams
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.quic.QuicLeft
import com.ditchoom.quic.QuicName
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamUnfinished
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.StreamOpen
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.toPublic
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.StagedMemory
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.Unfinished
import com.ditchoom.transport.UnfinishedWhy
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

/**
 * This connection as the public [QuicConnection] once what its handshake settles is known: at completion, or for a server
 * connection at its client's accepted 0-RTT, which settles the protocol and the resumption before the handshake completes.
 */
internal suspend fun CoreConnection.settledPublic(): CoreQuicConnection {
    val settled = edge.handshake.filterIsInstance<HandshakeRecord.Settled>().first()
    return CoreQuicConnection(this, QuicHandshakeFacts(settled.applicationProtocol, settled.resumption, settled.leaf.toPublic()), codes)
}

/** A connection's streams in their public shapes. */
internal class PublicStreams(
    private val connection: CoreConnection,
    private val codes: QuicAbortCodes,
) {
    fun sending(half: SendHalf) = CoreSendStream(connection, half, codes)

    fun both(
        stream: BidiStream,
        arrival: Arrival,
    ): CoreBidiStream = both(stream.send, stream.receive, arrival)

    /** The two halves of a stream this side opened, wrapped without a [BidiStream] to hold them between. */
    fun both(
        sendHalf: SendHalf,
        receiveHalf: ReceiveHalf,
        arrival: Arrival,
    ): CoreBidiStream {
        val send = CoreSendStream(connection, sendHalf, codes)
        return CoreBidiStream(send, CoreReceiveStream(connection, receiveHalf, arrival, codes, send.outbox))
    }

    fun incoming(stream: IncomingStream): CoreIncoming =
        when (stream) {
            is IncomingStream.Bidirectional -> both(stream.stream, stream.arrival)
            is IncomingStream.ReceiveOnly -> CoreReceiveStream(connection, stream.receive, stream.arrival, codes, NoRoomSource)
        }
}

/** More datagrams than this left unsent are told as this many: a report counts them in an `Int`. */
private const val DATAGRAM_COUNT_CAP = 1_000_000_000L

/** A [CoreConnection] as the public [QuicConnection]: its streams in their public shapes, and its outcomes as values. */
@Published
internal class CoreQuicConnection(
    private val core: CoreConnection,
    override val handshake: QuicHandshakeFacts,
    private val codes: QuicAbortCodes,
) : QuicConnection,
    ObservableQuicLink {
    private val streams = PublicStreams(core, codes)

    override val remotePort: Int get() = core.remoteAddress.port.number

    override val name: QuicName get() = core.counts.facts.name()

    @OptIn(InternalSocketApi::class)
    override fun observe(
        watch: Watch.On,
        at: Where.Link,
        slowStep: SlowStep,
    ) {
        val memory = core.bufferFactory
        core.edge.watch.observe(watch, at, memory)
        if (memory is StagedMemory) watch.offer(ManagedMemoryStaged(memory.injected.toString(), at))
        core.handlers.observe(watch, at, slowStep)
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
    override val datagrams: QuicDatagrams get() = core.coreDatagrams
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
    override fun onEnded(action: () -> Unit) {
        core.edge.closed.invokeOnCompletion { action() }
    }

    @InternalQuicApi
    override fun blockEnded() = plain.blockEnded()

    /**
     * Runs [block] as a served connection's block. When it ends, the plain-form streams still open are cut, and the
     * connection closes: gracefully after a return, at once with an error after a throw or a cancellation.
     */
    suspend fun <R> asBlock(block: suspend (QuicConnection) -> R): R {
        var returned = false
        try {
            return block(this).also { returned = true }
        } finally {
            withContext(NonCancellable) {
                plain.blockEnded()
                if (returned) close(Shutdown.Graceful()) else closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Cut)
            }
        }
    }

    override fun changeStandbyLink(link: StandbyLink): StandbyLinkChange = core.changeStandbyLink(link)

    override fun life(): QuicConnectionLife =
        when (val end = core.end()) {
            is EdgeEnd.Open -> QuicConnectionLife.Open
            is EdgeEnd.Ended -> QuicConnectionLife.Ended(publicEndOf(end.end), end.network)
        }

    /** The end, once a lent channel the connection rode is free again: the next connect on it succeeds at once. */
    override suspend fun awaitEnd(): QuicConnectionEnd =
        publicEndOf(
            core.edge.closed
                .await()
                .end,
        ).also { core.hold.letGo() }

    override suspend fun openStream(): StreamOpen<QuicStream> = bidirectional().also { it.fold(plain::opened) { } }

    @InternalQuicApi
    override suspend fun <R> openStreamBlock(
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): StreamOpen<R> =
        placed {
            bidirectional().fold(
                { stream ->
                    StreamOpen.opened(
                        owning(
                            onThrow,
                            cancelled = { stream.abandonAfterAcked(codes.writeCut) },
                            cut = { stream.abandon(codes.handlerFailed) },
                            finish = { stream.complete() },
                        ) { block(stream).also { stream.complete() } },
                    )
                },
                { StreamOpen.notOpened(it) },
            )
        }

    override suspend fun openSendStream(): StreamOpen<QuicSendStream> = sendOnly().also { it.fold(plain::opened) { } }

    @InternalQuicApi
    override suspend fun <R> openSendStreamBlock(
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): StreamOpen<R> =
        placed {
            sendOnly().fold(
                { stream ->
                    StreamOpen.opened(
                        owning(
                            onThrow,
                            cancelled = { stream.resetAfterAcked(codes.writeCut) },
                            cut = { stream.reset(codes.handlerFailed) },
                            finish = { stream.complete() },
                        ) { block(stream).also { stream.complete() } },
                    )
                },
                { StreamOpen.notOpened(it) },
            )
        }

    override suspend fun handleStreamsBlock(
        onThrow: StreamOnThrow,
        handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
    ): QuicConnectionEnd =
        when (val handled = core.handleStreams(HandlerResetCode(codes.handlerFailed), streams::incoming) { handle(it, onThrow, handler) }) {
            is StreamsHandled.Ended -> publicEndOf(handled.end)
            is StreamsHandled.AlreadyHandling -> raise(Raised.StreamsHandled, QuicCloseCircumstance.Ended)
        }

    override suspend fun close(how: Shutdown): ShutdownReport = closeAs(how, CloseAsker.App, UnfinishedWhy.Immediate)

    override suspend fun abort(error: QuicError) {
        ended(CloseChoice.Immediate(error), CloseAsker.App, Shutdown.Immediate, UnfinishedWhy.Immediate)
    }

    @InternalQuicApi
    override suspend fun closeAs(
        how: Shutdown,
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport = ended(coreChoiceOf(how, why), by, how, why)

    /** Closes as [choice] says, waits until the connection ended and quiche freed it, and answers what it left undelivered. */
    private suspend fun ended(
        choice: CloseChoice,
        by: CloseAsker,
        how: Shutdown,
        why: UnfinishedWhy,
    ): ShutdownReport {
        // The layer above ends first: its goodbye, then every request it carries, within the close's own limit.
        if (how is Shutdown.Graceful) ownership.load().layer.let { layer -> withTimeoutOrNull(how.within) { layer.finish() } }
        val outcome = core.close(choice, by)
        core.edge.freed.await()
        core.hold.letGo()
        return reportOf(outcome, by, how, why)
    }

    /** What the ended connection left undelivered, as its own [QuicUnfinished]: one report, whoever asked and however often. */
    private fun reportOf(
        outcome: CloseOutcome,
        by: CloseAsker,
        how: Shutdown,
        asked: UnfinishedWhy,
    ): ShutdownReport {
        val end = core.edge.end()
        if (end !is EdgeEnd.Ended) return ShutdownReport.Clean
        val ended: EdgeEnd.Ended = end
        val undelivered = ended.held.undelivered
        val datagrams =
            core.counts.datagramsDroppedAtClose
                .coerceAtMost(DATAGRAM_COUNT_CAP)
                .toInt()
        val why =
            when (outcome) {
                is CloseOutcome.Drained -> UnfinishedWhy.Cut
                is CloseOutcome.LimitReached -> UnfinishedWhy.LimitReached
                is CloseOutcome.Immediate ->
                    when (how) {
                        is Shutdown.Graceful -> UnfinishedWhy.Overtaken
                        is Shutdown.Immediate -> asked
                    }
                is CloseOutcome.EndedFirst -> UnfinishedWhy.PeerGone(publicEndOf(outcome.end).asEnd())
                is CloseOutcome.NotAsked -> UnfinishedWhy.PeerGone(publicEndOf(ended.end).asEnd())
            }
        val streams =
            List(undelivered.size) { i ->
                val written = undelivered.written(i)
                val sent = undelivered.sent(i)
                val acked = undelivered.acked(i)
                QuicStreamUnfinished(undelivered.stream(i), (written - sent).bytes, (sent - acked).bytes, acked.bytes)
            }
        // The layer's own account of what it left, told first: it is the upper layer's word. It is shown what the connection holds.
        val layer = ownership.load().layer.owed(linkName(), why, QuicLeft(streams, datagrams))
        val unfinished =
            if (undelivered.size == 0 && datagrams == 0) layer else layer + QuicUnfinished(linkName(), why, streams, datagrams)
        // An owner that asked tells what its end left itself; this tells what a close the app (or the library) asked left.
        if (by !is CloseAsker.Owner) core.edge.watch.reported(unfinished)
        return if (unfinished.isEmpty()) ShutdownReport.Clean else shutdownReportOf(unfinished)
    }

    private fun coreChoiceOf(
        how: Shutdown,
        why: UnfinishedWhy,
    ): CloseChoice =
        when (how) {
            is Shutdown.Graceful ->
                CloseChoice.Graceful(
                    how.within.coerceIn(Duration.ZERO, LONGEST_LIMIT).inWholeNanoseconds,
                    DrainUntil.Acknowledged,
                )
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

    private suspend inline fun bidirectional(): StreamOpen<CoreBidiStream> = streams.openBoth(core)

    private suspend inline fun sendOnly(): StreamOpen<CoreSendStream> = streams.openSending(core)

    /**
     * Runs [handler] on [stream], then completes the stream it returned from. A throw is [onThrow]'s: the stream is reset by
     * the caller ([OnThrow.Cut]), finished as if the handler had returned ([OnThrow.Finish]), or the connection is cut
     * ([StreamOnThrow.CutConnection]); a cancelled handler resets its stream once what it wrote is acknowledged.
     */
    private suspend fun handle(
        stream: CoreIncoming,
        onThrow: StreamOnThrow,
        handler: suspend (QuicIncomingStream) -> Unit,
    ) {
        streamCode(
            thrown = { failure ->
                told(
                    failure,
                    onThrow,
                    cancelled = { if (stream is CoreBidiStream) stream.abandonAfterAcked(codes.writeCut) },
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
                when (stream) {
                    is CoreBidiStream -> {
                        handler(stream)
                        stream.complete()
                    }
                    is CoreReceiveStream -> {
                        handler(stream)
                        stream.complete()
                    }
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
                abort(QuicError.ApplicationError(codes.handlerFailed.value))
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

    /** Runs [block] on this connection's lane of its endpoint's handler pool, or on the default dispatcher once the endpoint stopped. */
    private suspend fun <R> placed(block: suspend () -> R): R =
        when (val entry = core.handlers.enter()) {
            is LaneEntry.Entered ->
                try {
                    withContext(core.handlers.placingBlock(entry.lane, core.ops) + HandlerSite.Unnamed) { block() }
                } finally {
                    core.handlers.left()
                }
            is LaneEntry.Refused -> withContext(Dispatchers.Default) { block() }
        }
}

/**
 * Opens a bidirectional stream of [core] in its public shape, or answers why none was opened. Inline, as [openSending]
 * is: an open is one suspend frame, its caller's, and one boxed [StreamOpen].
 */
internal suspend inline fun PublicStreams.openBoth(core: CoreConnection): StreamOpen<CoreBidiStream> =
    core.opening(StreamKind.Bidirectional, kotlinx.coroutines.currentCoroutineContext()).settled(
        { id -> StreamOpen.opened(both(core.halves.openedSend(id), core.halves.openedReceive(id), Arrival.Confirmed)) },
        { StreamOpen.notOpened(notOpened(it)) },
    )

/** Opens a stream of [core] this side only sends on, in its public shape, or answers why none was opened. */
internal suspend inline fun PublicStreams.openSending(core: CoreConnection): StreamOpen<CoreSendStream> =
    core.opening(StreamKind.Unidirectional, kotlinx.coroutines.currentCoroutineContext()).settled(
        { id -> StreamOpen.opened(sending(core.halves.openedSendOnly(id))) },
        { StreamOpen.notOpened(notOpened(it)) },
    )

/** What a refused open is to its caller: the connection's end or a passed bound as a value, or a failure of the open's own, which raises. */
internal fun notOpened(answer: OpenAnswer.Failed): StreamOpen.NotOpened =
    when (val failure = answer.failure) {
        is OpFailure.DeadlinePassed -> StreamOpen.NotOpened.DeadlinePassed
        is Raised.ConnEnded -> StreamOpen.NotOpened.ConnectionEnded(publicEndOf(failure.end))
        is Raised.PastClose -> StreamOpen.NotOpened.ConnectionEnded(publicEndOf(failure.end))
        is Raised.WriteRefused, is Raised.ReadRefused, is Raised.Thrown, is Raised.StreamClosed, is Raised.ReadInProgress,
        is Raised.NoSuchDirection, is Raised.NotNative, is Raised.FactoryNotNative, is Raised.RouteUnresolved,
        is Raised.LoopsClosed, is Raised.StreamsHandled, is Raised.SocketRefused, is Raised.SpecLayoutRefused,
        is Raised.NetworkRefused, is Raised.RadioUnavailable, is Raised.AccessDenied, is Raised.ChainRefused,
        -> raise(failure, answer.during)
    }

/** The longest limit a graceful close is given: a longer one is this long. */
private val LONGEST_LIMIT = 365.days

/** What a throw out of a stream's block or handler cuts, once the connection's own choice is resolved. */
private enum class Thrown { CutsStream, FinishesStream, CutsConnection }

/** What an owner and a protocol above a connection set on it: the throw rule of its stream blocks, and the layer that ends before it. */
private class Ownership(
    val onThrow: OnThrow,
    val layer: QuicLayerAbove,
)

/** No protocol above the connection: nothing to say before its close, nothing owed. */
private object NoLayerAbove : QuicLayerAbove {
    override suspend fun finish() = Unit

    override fun owed(
        at: Where.Link,
        why: UnfinishedWhy,
        left: QuicLeft,
    ): List<Unfinished> = emptyList()
}
