@file:OptIn(
    com.ditchoom.quic.InternalQuicApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.http.h3.client

import com.ditchoom.address.Dialed
import com.ditchoom.buffer.MiB
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.underHttp3
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.carrying
import com.ditchoom.http.h3.webtransport.routing
import com.ditchoom.http.h3.webtransport.transport
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * A client's options for HTTP/3: the server may open its control, QPACK and push streams, which are
 * unidirectional, and no bidirectional stream, which an HTTP/3 server never opens (RFC 9114 §6); and a
 * stream the library resets itself carries an HTTP/3 code. A caller's own [IncomingStreams.Accept] and
 * [QuicAbortCodes] are kept. For [WebTransportTransport.On] datagrams are on and the client accepts bidirectional
 * streams too, which a server opens for a WebTransport session.
 *
 * The connection may bring [CALLS_WINDOW] before anything is read, unless the caller chose a window: a stream's window for each of 100 calls,
 * so an answer nobody reads stops no other call. Not with WebTransport, whose server opens streams of its own: how many of those are
 * unread is the server's doing, and the connection's window is what bounds them, as on a server.
 */
internal fun QuicClientOptions.forHttp3Client(transport: WebTransportTransport = WebTransportTransport.Off): QuicClientOptions =
    withAbortCodes(abortCodes.ofHttp3()).withDatagrams(datagrams.carrying(transport)).withCallsWindow(transport).let {
        when (it.incomingStreams) {
            is IncomingStreams.Accept -> it
            IncomingStreams.ByRole, IncomingStreams.Refuse ->
                it.withIncomingStreams(IncomingStreams.Accept(bidirectional = transport.clientBidirectionalLimit()))
        }
    }

private val CALLS_WINDOW = 100.MiB

private fun QuicClientOptions.withCallsWindow(transport: WebTransportTransport): QuicClientOptions =
    when (transport) {
        WebTransportTransport.On -> this
        WebTransportTransport.Off ->
            if (flowControl.initialMaxData == FlowControl.Default.initialMaxData) {
                withFlowControl(flowControl.withInitialMaxData(minOf(CALLS_WINDOW, flowControl.maxConnectionWindow.size)))
            } else {
                this
            }
    }

/**
 * A server's options for HTTP/3: clients may open request streams and their control and QPACK streams, and
 * a stream the library resets itself carries an HTTP/3 code. A caller's own [IncomingStreams.Accept] and
 * [QuicAbortCodes] are kept. For [WebTransportTransport.On] datagrams are on.
 */
internal fun QuicServerOptions.forHttp3Server(transport: WebTransportTransport = WebTransportTransport.Off): QuicServerOptions =
    withAbortCodes(abortCodes.ofHttp3()).withDatagrams(datagrams.carrying(transport)).let {
        when (it.incomingStreams) {
            is IncomingStreams.Accept -> it
            IncomingStreams.ByRole, IncomingStreams.Refuse -> it.withIncomingStreams(IncomingStreams.Accept())
        }
    }

/**
 * The library's own stream resets in HTTP/3's code space (RFC 9114 §8.1): a handler that threw is
 * `H3_INTERNAL_ERROR`, a write cut short `H3_REQUEST_CANCELLED`, a refused frame `H3_FRAME_ERROR`, and a
 * direction left unread `H3_NO_ERROR`. QUIC's defaults are not HTTP/3 codes.
 */
private fun QuicAbortCodes.ofHttp3(): QuicAbortCodes = if (this == QuicAbortCodes.Default) HTTP3_ABORT_CODES else this

private val HTTP3_ABORT_CODES =
    QuicAbortCodes.Default
        .withHandlerFailed(QuicAppErrorCode(Http3ErrorCode.INTERNAL_ERROR))
        .withWriteCut(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED))
        .withBrokenFrame(QuicAppErrorCode(Http3ErrorCode.FRAME_ERROR))
        .withLeftUnread(QuicAppErrorCode(Http3ErrorCode.NO_ERROR))

// HTTP/3 opens on an owner (`ConnectionScope`), as QUIC does: `connectHttp3`, in three forms. The plain form answers the connection,
// which ends with the owner (or at once through its own `close(how)`); the block form on the owner runs a block on it and ends it
// with the block; the block form with no owner makes one for the block.

/**
 * Connects to [origin] over QUIC, run by [engine], with the `h3` ALPN, bootstraps HTTP/3 (RFC 9114) and answers the connection,
 * or why there is none, as [connectQuic] does. The connection belongs to this owner: its shutdown, graceful or not, ends it
 * (a graceful end takes no new request and waits for the ones in flight, within its limit), and a connection that ended by itself
 * leaves the owner. [onThrow] is what a throw out of one of its stream blocks cuts. [TransportConfig.connectTimeout] of [config]
 * bounds the connect. Close every [Http3Response]: a response left open keeps its request in flight, and a graceful end waits for it.
 *
 * Bootstrapping opens the client control + QPACK encoder/decoder unidirectional streams and sends the client SETTINGS. The
 * server may open unidirectional streams whatever [QuicOptions.incomingStreams] says, unless it says [IncomingStreams.Accept]: HTTP/3
 * needs them.
 *
 * Server push (RFC 9114 §4.6) is not supported: no MAX_PUSH_ID is sent, and a server that pushes anyway ends the connection
 * with `H3_ID_ERROR`.
 *
 * With [WebTransportUse.On] the client advertises WebTransport, turns QUIC datagrams on and lets the server open bidirectional
 * streams, so [Http3Connection.connectWebTransport] can open sessions.
 */
@ExperimentalHttpApi
public suspend fun ConnectionScope.connectHttp3(
    engine: QuicEngine,
    origin: Origin.Https,
    quicOptions: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    webTransport: WebTransportUse = WebTransportUse.Off,
): Outcome<Http3Connection, Failure> =
    connectQuic(engine, origin.dial, H3, quicOptions.forHttp3Client(webTransport.transport()), config.underHttp3(), onThrow)
        .fold(
            { connection -> bootstrapped(connection, config, webTransport, Dialed.Target(origin.dial)) },
            { Outcome.failed(it) },
        )

/**
 * [connectHttp3] on this owner, then [block] with the connection as its receiver. When [block] ends the requests still in flight
 * are cut with `H3_REQUEST_CANCELLED` (a response is valid while its block runs) and the connection closes: gracefully after a
 * return or a cancellation, as [onThrow] says after a throw (which goes on to the caller). The failure is only the connect's;
 * [block] did not run then.
 */
@ExperimentalHttpApi
public suspend fun <R> ConnectionScope.connectHttp3(
    engine: QuicEngine,
    origin: Origin.Https,
    quicOptions: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    webTransport: WebTransportUse = WebTransportUse.Off,
    block: @IoDsl suspend Http3Connection.() -> R,
): Outcome<R, Failure> =
    connectHttp3(engine, origin, quicOptions, config, onThrow, webTransport)
        .fold({ connection -> Outcome.ok(connection.ran(onThrow, block)) }, { Outcome.failed(it) })

/** [connectHttp3] with an owner of its own for [block]: the connection ends when [block] does. The owner's [config] and [onThrow] are the connect's. */
@ExperimentalHttpApi
public suspend fun <R> connectHttp3(
    engine: QuicEngine,
    origin: Origin.Https,
    quicOptions: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    webTransport: WebTransportUse = WebTransportUse.Off,
    block: @IoDsl suspend Http3Connection.() -> R,
): Outcome<R, Failure> =
    connectionScope(config, onThrow) {
        connectHttp3(engine, origin, quicOptions, config, onThrow, webTransport, block)
    }

/** How a connection's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/** Runs [block] as this connection's block: when it ends, the requests still in flight are cut and the connection closes as the block's end says. */
private suspend fun <R> Http3Connection.ran(
    onThrow: OnThrow,
    block: @IoDsl suspend Http3Connection.() -> R,
): R {
    var ending = BlockEnding.Cancelled
    try {
        return block().also { ending = BlockEnding.Returned }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        ending = BlockEnding.Threw
        throw t
    } finally {
        withContext(NonCancellable) {
            cutRequestsInFlight()
            when (ending) {
                BlockEnding.Returned, BlockEnding.Cancelled -> close(Shutdown.Graceful())
                BlockEnding.Threw ->
                    when (onThrow) {
                        OnThrow.Cut -> link.connection.closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Cut)
                        OnThrow.Finish -> close(Shutdown.Graceful())
                    }
            }
        }
    }
}

/**
 * Bootstraps the HTTP/3 client role over [connection], which the owner already holds, in a scope of its own that ends with the
 * connection. A connection that ended during the bootstrap is closed and answered as a connect that failed.
 */
internal suspend fun bootstrapped(
    connection: QuicConnection,
    config: TransportConfig,
    webTransport: WebTransportUse,
    dialed: Dialed,
): Outcome<Http3Connection, Failure> {
    val link = QuicLink(connection, config)
    val job = SupervisorJob()
    val scope = CoroutineScope(job + connection.dispatcher + CoroutineName("h3-client"))
    // After the connection's end, every reader of it has returned its buffers once the scope's children are done.
    job.invokeOnCompletion { link.releasePool() }
    connection.onEnded { job.complete() }
    try {
        return Outcome.ok(Http3Connection.bootstrap(scope, link, config, webTransport.routing(link, config)))
    } catch (e: CancellationException) {
        withContext(NonCancellable) { connection.closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Immediate) }
        throw e
    } catch (e: Http3TransportException) {
        withContext(NonCancellable) { connection.closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Immediate) }
        return Outcome.failed(NotOpened(TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text("HTTP/3 setup: $e")), dialed))
    }
}

/** The one protocol an HTTP/3 endpoint offers. */
internal val H3: Alpn = Alpn(Http3Alpn)
