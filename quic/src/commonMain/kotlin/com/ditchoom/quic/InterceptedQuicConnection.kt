@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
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
import com.ditchoom.transport.Releases
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.TransportConfig

/**
 * [this] connection as [config]'s interceptors see its stream opens: the same connection when [config] has none (nothing is
 * wrapped, so nothing is paid), else one whose every [QuicConnection.open] and [QuicConnection.openUni] (and their
 * block forms) runs through them, once per open and never per packet or byte. Everything else is the connection's own. A stream they
 * opened and do not answer is cut with [codes], as one its connection's block leaves open is.
 */
internal fun QuicConnection.interceptedBy(
    config: TransportConfig,
    codes: QuicAbortCodes,
): QuicConnection {
    val chain = config.interceptorChain
    return if (chain === Interceptors.None) this else InterceptedQuicConnection(this, chain, codes, config.releases)
}

/** The connection under the interceptors [interceptedBy] put around it: what a protocol that opens its own streams uses. */
@InternalQuicApi
fun QuicConnection.withoutInterceptors(): QuicConnection = if (this is InterceptedQuicConnection) inner else this

private class InterceptedQuicConnection(
    val inner: QuicConnection,
    private val chain: Interceptors,
    private val codes: QuicAbortCodes,
    private val closing: Releases,
) : QuicConnection by inner {
    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened> = through("bidirectional", ::cut) { inner.open(wait) }

    override suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): Outcome<R, StreamNotOpened> = through("bidirectional", { }) { inner.openStreamBlock(wait, onThrow, block) }

    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened> =
        through("send", { it.reset(codes.writeCut) }) { inner.openUni(wait) }

    override suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): Outcome<R, StreamNotOpened> = through("send", { }) { inner.openSendStreamBlock(wait, onThrow, block) }

    private fun cut(stream: QuicStream) {
        stream.reset(codes.writeCut)
        stream.stop(codes.leftUnread)
    }

    /** [open] through the interceptors; [cut] ends a stream they do not answer, and is nothing for a block's value, whose stream has ended. */
    private suspend fun <S> through(
        what: String,
        cut: (S) -> Unit,
        open: suspend () -> Outcome<S, StreamNotOpened>,
    ): Outcome<S, StreamNotOpened> =
        StreamOpening(
            closing,
            inner,
            cut,
            open,
        ).through(chain, OpenCall(OpenKind.StreamOpen, OpenTarget.Named("$what ${inner.identity}"), ReplaySafety.Safe))

    override fun toString(): String = "Intercepted($inner)"
}

/** One stream open as the interceptors wrap it: nothing is sent by it, so a failed one is repeated when its failure may pass. */
private class StreamOpening<S>(
    closing: Releases,
    private val connection: QuicConnection,
    private val cut: (S) -> Unit,
    private val open: suspend () -> Outcome<S, StreamNotOpened>,
) : OpenAttempt<Outcome<S, StreamNotOpened>, S>(closing) {
    override suspend fun open(): Outcome<S, StreamNotOpened> = open.invoke()

    override fun split(answer: Outcome<S, StreamNotOpened>): CallResult<S> =
        answer.fold({ CallResult.ok(it) }, { CallResult.failed(it.asFailure(connection.handshake.applicationProtocol)) })

    override fun join(value: S): Outcome<S, StreamNotOpened> = Outcome.ok(value)

    override suspend fun release(value: S) = cut(value)

    override fun foreign(failure: Failure): Outcome<S, StreamNotOpened> = Outcome.failed(StreamNotOpened.Intercepted(failure))

    /** A stream that waited out its deadline at the peer's limit may be opened again; a connection that ended may not. */
    override fun repeat(why: Failure): Repeat = if (why === StreamNotOpened.DeadlinePassed) Repeat.Always else Repeat.Never
}
