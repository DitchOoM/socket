package com.ditchoom.socket.http3

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.connectQuic
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A client's options for HTTP/3: the server may open its control, QPACK and push streams, which are
 * unidirectional, and no bidirectional stream, which an HTTP/3 server never opens (RFC 9114 §6); and a
 * stream the library resets itself carries an HTTP/3 code. A caller's own [IncomingStreams.Accept] and
 * [QuicAbortCodes] are kept. For [WebTransportTransport.On] datagrams are on and the client accepts bidirectional
 * streams too, which a server opens for a WebTransport session.
 */
internal fun QuicOptions.forHttp3Client(transport: WebTransportTransport = WebTransportTransport.Off): QuicOptions =
    withHttp3AbortCodes().withWebTransportDatagrams(transport).let {
        when (it.incomingStreams) {
            is IncomingStreams.Accept -> it
            IncomingStreams.ByRole, IncomingStreams.Refuse ->
                it.copy(incomingStreams = IncomingStreams.Accept(bidirectional = transport.clientBidirectionalLimit()))
        }
    }

/**
 * A server's options for HTTP/3: clients may open request streams and their control and QPACK streams, and
 * a stream the library resets itself carries an HTTP/3 code. A caller's own [IncomingStreams.Accept] and
 * [QuicAbortCodes] are kept. For [WebTransportTransport.On] datagrams are on.
 */
internal fun QuicOptions.forHttp3Server(transport: WebTransportTransport = WebTransportTransport.Off): QuicOptions =
    withHttp3AbortCodes().withWebTransportDatagrams(transport).let {
        when (it.incomingStreams) {
            is IncomingStreams.Accept -> it
            IncomingStreams.ByRole, IncomingStreams.Refuse -> it.copy(incomingStreams = IncomingStreams.Accept())
        }
    }

/**
 * The library's own stream resets in HTTP/3's code space (RFC 9114 §8.1): a handler that threw is
 * `H3_INTERNAL_ERROR`, a write cut short `H3_REQUEST_CANCELLED`, a refused frame `H3_FRAME_ERROR`, and a
 * direction left unread `H3_NO_ERROR`. QUIC's defaults are not HTTP/3 codes.
 */
private fun QuicOptions.withHttp3AbortCodes(): QuicOptions =
    if (abortCodes == QuicAbortCodes()) copy(abortCodes = HTTP3_ABORT_CODES) else this

private val HTTP3_ABORT_CODES =
    QuicAbortCodes(
        handlerFailed = QuicAppErrorCode(Http3ErrorCode.INTERNAL_ERROR),
        writeCut = QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED),
        brokenFrame = QuicAppErrorCode(Http3ErrorCode.FRAME_ERROR),
        leftUnread = QuicAppErrorCode(Http3ErrorCode.NO_ERROR),
    )

/**
 * Connects to [hostname]:[port] over QUIC with the `h3` ALPN, bootstraps HTTP/3 (RFC 9114) and runs
 * [block] with the [Http3Connection]; answers [block]'s value, or why no connection was made, as
 * [connectQuic] does. No outcome of the connect is an exception.
 *
 * Bootstrapping opens the client control + QPACK encoder/decoder unidirectional streams and sends the
 * client SETTINGS. The QUIC connection closes when [block] ends: gracefully after a return, at once
 * after a throw.
 *
 * [quicOptions] defaults to the `h3` ALPN; keep [ApplicationProtocol.H3] in [QuicOptions.applicationProtocols] or the server
 * won't negotiate HTTP/3. The server may open unidirectional streams whatever
 * [QuicOptions.incomingStreams] says, unless it says [IncomingStreams.Accept]: HTTP/3 needs them.
 *
 * Server push (RFC 9114 §4.6) is opt-in via [maxPushId] (default -1 = disabled): set it >= 0 to send
 * MAX_PUSH_ID and consume server pushes through [Http3Connection.pushes].
 */
suspend fun <R> withHttp3Connection(
    hostname: String,
    port: Int = 443,
    quicOptions: QuicOptions = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
    connectionOptions: TransportConfig = TransportConfig.Default,
    timeout: Duration = 15.seconds,
    maxPushId: Long = -1,
    block: suspend Http3Connection.() -> R,
): QuicConnect<R> =
    connectQuic(hostname, port, quicOptions.forHttp3Client(), connectionOptions, timeout) { connection ->
        connection.withHttp3(connectionOptions, maxPushId, block)
    }

/**
 * Bootstraps the HTTP/3 client role (RFC 9114) over [this] connection and runs [block] with it. HTTP/3
 * handles every stream the peer opens on the connection, so the connection is HTTP/3's from here: it
 * closes when [block] ends, gracefully after a return and at once after a throw. Connect with
 * [IncomingStreams.Accept] for unidirectional streams, or the server's control stream never arrives.
 *
 * @throws com.ditchoom.socket.quic.QuicStreamsAlreadyHandledException when another call handles the
 *   connection's streams.
 */
suspend fun <R> QuicConnection.withHttp3(
    connectionOptions: TransportConfig = TransportConfig.Default,
    maxPushId: Long = -1,
    block: suspend Http3Connection.() -> R,
): R = runHttp3Client(QuicLink(this, connectionOptions), connectionOptions, maxPushId, block)

/** The client role over [link], whose connection closes when [block] ends. */
internal suspend fun <R> runHttp3Client(
    link: QuicLink,
    connectionOptions: TransportConfig,
    maxPushId: Long,
    block: suspend Http3Connection.() -> R,
): R =
    try {
        coroutineScope {
            var ending = BlockEnding.Threw
            try {
                Http3Connection.bootstrap(this, link, connectionOptions, maxPushId).block().also { ending = BlockEnding.Returned }
            } finally {
                withContext(NonCancellable) { link.close(ending) }
            }
        }
    } finally {
        // After the scope: every reader of the connection has returned its buffers by now.
        link.releasePool()
    }
