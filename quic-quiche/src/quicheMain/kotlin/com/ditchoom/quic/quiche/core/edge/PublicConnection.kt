package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.IoDsl
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.ManagedMemoryStaged
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseOutcome
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicDatagrams
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicName
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.StreamOpen
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.toPublic
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.StagedMemory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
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

/** A [CoreConnection] as the public [QuicConnection]: its streams in their public shapes, and its outcomes as values. */
internal class CoreQuicConnection(
    private val core: CoreConnection,
    override val handshake: QuicHandshakeFacts,
    private val codes: QuicAbortCodes,
) : QuicConnection,
    ObservableQuicLink {
    private val streams = PublicStreams(core, codes)

    override val remotePort: Int get() = core.remoteAddress.port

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

    /**
     * Runs [block] as this connection's block. When it ends, the plain-form streams still open are cut, and the
     * connection closes: gracefully after a return, at once after a throw or a cancellation.
     */
    suspend fun <R> asBlock(block: suspend (QuicConnection) -> R): R {
        var returned = Returned.No
        try {
            return block(this).also { returned = Returned.Yes }
        } finally {
            withContext(NonCancellable) {
                plain.blockEnded()
                when (returned) {
                    Returned.Yes -> close(QuicCloseChoice.Graceful())
                    Returned.No -> close(QuicCloseChoice.Immediate())
                }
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
    override suspend fun <R> openStreamBlock(block: @IoDsl suspend QuicStream.() -> R): StreamOpen<R> =
        placed {
            bidirectional().fold(
                { stream ->
                    StreamOpen.opened(owning({ stream.abandon(codes.handlerFailed) }) { block(stream).also { stream.complete() } })
                },
                { StreamOpen.notOpened(it) },
            )
        }

    override suspend fun openSendStream(): StreamOpen<QuicSendStream> = sendOnly().also { it.fold(plain::opened) { } }

    @InternalQuicApi
    override suspend fun <R> openSendStreamBlock(block: @IoDsl suspend QuicSendStream.() -> R): StreamOpen<R> =
        placed {
            sendOnly().fold(
                { stream ->
                    StreamOpen.opened(owning({ stream.reset(codes.handlerFailed) }) { block(stream).also { stream.complete() } })
                },
                { StreamOpen.notOpened(it) },
            )
        }

    override suspend fun handleStreamsBlock(handler: @IoDsl suspend QuicIncomingStream.() -> Unit): QuicConnectionEnd =
        when (val handled = core.handleStreams(HandlerResetCode(codes.handlerFailed), streams::incoming) { handle(it, handler) }) {
            is StreamsHandled.Ended -> publicEndOf(handled.end)
            is StreamsHandled.AlreadyHandling -> raise(Raised.StreamsHandled, QuicCloseCircumstance.Ended)
        }

    override suspend fun close(choice: QuicCloseChoice): QuicCloseOutcome =
        when (val outcome = core.close(coreChoiceOf(choice))) {
            is CloseOutcome.Drained -> QuicCloseOutcome.Drained
            is CloseOutcome.LimitReached -> QuicCloseOutcome.LimitReached
            is CloseOutcome.Immediate -> QuicCloseOutcome.Immediate
            is CloseOutcome.EndedFirst -> QuicCloseOutcome.EndedFirst(publicEndOf(outcome.end))
            is CloseOutcome.NotAsked -> QuicCloseOutcome.EndedFirst(awaitEnd())
        }.also {
            core.edge.freed.await()
            core.hold.letGo()
        }

    override suspend fun stats(): QuicStatsRead = core.stats()

    private suspend inline fun bidirectional(): StreamOpen<CoreBidiStream> = streams.openBoth(core)

    private suspend inline fun sendOnly(): StreamOpen<CoreSendStream> = streams.openSending(core)

    /** Runs [handler] on [stream], then completes the stream it returned from; one it throws from is reset by its caller. */
    private suspend fun handle(
        stream: CoreIncoming,
        handler: suspend (QuicIncomingStream) -> Unit,
    ) {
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
    }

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

/** Whether a block that owns a stream returned. */
private enum class Returned { No, Yes }

/** Runs [block], which owns a stream; when it throws, [abandon] gives the stream up before the throw goes on. */
private inline fun <R> owning(
    abandon: () -> Unit,
    block: () -> R,
): R {
    var returned = Returned.No
    try {
        return block().also { returned = Returned.Yes }
    } finally {
        when (returned) {
            Returned.Yes -> Unit
            Returned.No -> abandon()
        }
    }
}

/** The longest limit a graceful close is given: a longer one is this long. */
private val LONGEST_LIMIT = 365.days

private fun coreChoiceOf(choice: QuicCloseChoice): CloseChoice =
    when (choice) {
        is QuicCloseChoice.Graceful ->
            CloseChoice.Graceful(choice.limit.coerceIn(Duration.ZERO, LONGEST_LIMIT).inWholeNanoseconds, DrainUntil.Acknowledged)
        is QuicCloseChoice.Immediate -> CloseChoice.Immediate(choice.error)
    }
