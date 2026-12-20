@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.io.StreamOpen
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenAttempt
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.TransportConfig

/**
 * [this] connection as [config]'s interceptors see its stream opens: the same connection when [config] has none (nothing is
 * wrapped, so nothing is paid), else one whose every [QuicConnection.open] and [QuicConnection.openUni] (and their
 * block forms) runs through them, once per open and never per packet or byte. Everything else is the connection's own.
 */
internal fun QuicConnection.interceptedBy(config: TransportConfig): QuicConnection {
    val chain = config.interceptorChain
    return if (chain === Interceptors.None) this else InterceptedQuicConnection(this, chain)
}

/** The connection under the interceptors [interceptedBy] put around it: what a protocol that opens its own streams uses. */
@InternalQuicApi
fun QuicConnection.withoutInterceptors(): QuicConnection = if (this is InterceptedQuicConnection) inner else this

private class InterceptedQuicConnection(
    val inner: QuicConnection,
    private val chain: Interceptors,
) : QuicConnection by inner {
    override suspend fun open(wait: Deadline): StreamOpen<QuicStream> = through("bidirectional") { inner.open(wait) }

    override suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): StreamOpen<R> = through("bidirectional") { inner.openStreamBlock(wait, onThrow, block) }

    override suspend fun openUni(wait: Deadline): StreamOpen<QuicSendStream> = through("send") { inner.openUni(wait) }

    override suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): StreamOpen<R> = through("send") { inner.openSendStreamBlock(wait, onThrow, block) }

    private suspend fun <S> through(
        what: String,
        open: suspend () -> StreamOpen<S>,
    ): StreamOpen<S> =
        StreamOpening(
            inner,
            open,
        ).through(chain, OpenCall(OpenKind.StreamOpen, OpenTarget.Named("$what ${inner.identity}"), ReplaySafety.Safe))

    override fun toString(): String = "Intercepted($inner)"
}

/** One stream open as the interceptors wrap it: nothing is sent by it, so a failed one is repeated when its failure may pass. */
private class StreamOpening<S>(
    private val connection: QuicConnection,
    private val open: suspend () -> StreamOpen<S>,
) : OpenAttempt<StreamOpen<S>, S>() {
    override suspend fun open(): StreamOpen<S> = open.invoke()

    override fun split(answer: StreamOpen<S>): CallResult<S> =
        answer.fold({ CallResult.ok(it) }, { CallResult.failed(it.asFailure(connection.handshake.applicationProtocol)) })

    override fun join(value: S): StreamOpen<S> = StreamOpen.Opened(value)

    override fun foreign(failure: Failure): StreamOpen<S> = StreamOpen.NotOpened.Intercepted(failure)

    /** A stream that waited out its deadline at the peer's limit may be opened again; a connection that ended may not. */
    override fun repeat(why: Failure): Repeat = if (why is QuicStreamRefused) Repeat.Always else Repeat.Never
}
