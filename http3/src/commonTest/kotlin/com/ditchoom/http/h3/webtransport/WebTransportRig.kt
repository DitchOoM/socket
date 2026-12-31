package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeSend
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.HandwrittenHttp3FrameCodec
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.NoDatagrams
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.varint
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.StreamOpen
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

// The rigs the WebTransport Layer 1 tests start from: a session table over a fake core connection, and an HTTP/3
// connection of either role with WebTransport streams routed, whose peer streams a test hands in one at a time.

/** A session table of [limit] over [connection], whose streams the table's sessions open. */
internal fun testSessions(
    connection: QuicConnection = FakeQuicConnection(),
    limit: WebTransportSessionLimit = WebTransportSessionLimit.WithoutFlowControl,
    config: TransportConfig = TransportConfig.Default.leaked(),
): WebTransportSessions = WebTransportSessions(limit, QuicLink(connection, config))

/** The wire bytes of [frame]. */
internal fun wireOf(frame: Http3Frame): List<Int> {
    val buf = FixtureBuffers.allocate(256.bytes)
    HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
    buf.resetForRead()
    return List(buf.remaining()) { buf.readByte().toInt() and 0xFF }
}

/** A HEADERS frame of [fields], QPACK static-only. */
internal fun headersOf(vararg fields: Pair<String, String>): Http3Frame.Headers {
    val list = fields.map { QpackHeaderField(it.first, it.second) }
    val size = QpackFieldSectionCodec.wireSize(list, EncodeContext.Empty).min
    val buf = FixtureBuffers.allocate(size.coerceAtLeast(1.bytes))
    QpackFieldSectionCodec.encode(buf, list, EncodeContext.Empty)
    buf.resetForRead()
    return Http3Frame.Headers(buf)
}

/** A GET request's HEADERS, as a client's first bytes on a request stream. */
internal fun getRequest(): List<Int> = wireOf(headersOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/"))

/** A unidirectional WebTransport stream's header for [session]. */
internal fun uniHeader(session: Long): List<Int> = varint(WebTransportWire.WT_UNI_STREAM_TYPE) + varint(session)

/** A bidirectional WebTransport stream's header for [session]. */
internal fun bidiHeader(session: Long): List<Int> = varint(WebTransportWire.WT_BIDI_STREAM_SIGNAL) + varint(session)

/** What a lent buffer held, taken. */
internal fun taken(buffer: ReadBuffer): List<Int> = List(buffer.remaining()) { buffer.readByte().toInt() and 0xFF }

/** The lent bytes of a read, taken in the block that lends them. */
internal fun taken(lent: Lent): List<Int> = List(lent.remaining) { lent.readByte().toInt() and 0xFF }

/** One HTTP/3 connection with WebTransport streams routed to [sessions]; [arrive] hands it a peer stream. */
internal class WebTransportRig(
    val connection: FakeQuicConnection,
    private val peerStreams: Channel<QuicIncomingStream>,
    val sessions: WebTransportSessions,
    val holds: WebTransportStreamHolds,
    val pool: BufferPool,
) {
    /** The peer opens [stream]. */
    fun arrive(stream: QuicIncomingStream) {
        peerStreams.trySend(stream)
    }

    /** The connection ends: no more peer streams. */
    fun end() {
        peerStreams.close()
    }

    /** A session admitted for the CONNECT stream [id], as a client does before its HEADERS leave or a server on them. */
    fun admitted(id: Long = 0): WebTransportSessionCore = (sessions.admit(QuicStreamId(id)) as SessionAdmit.Admitted).session
}

/** A server with WebTransport routing over a fake connection; [WebTransportRig.end] ends it. */
internal fun TestScope.serverRig(
    config: TransportConfig = TransportConfig.Default.leaked(),
    holds: WebTransportStreamHolds = WebTransportStreamHolds.Default,
    onRequest: suspend Http3ServerExchange.() -> Responded = { respond(h3Head(Status(200))) },
    bidi: List<QuicStream> = emptyList(),
    limit: WebTransportSessionLimit = WebTransportSessionLimit.WithoutFlowControl,
): WebTransportRig {
    val peerStreams = Channel<QuicIncomingStream>(Channel.UNLIMITED)
    val outgoing = ArrayDeque<QuicSendStream>(listOf(FakeSend(3, StalledStream(emptyList()))))
    val connection = FakeQuicConnection(outgoing, peerStreams.receiveAsFlow(), ArrayDeque(bidi))
    val link = QuicLink(connection, config)
    val sessions = WebTransportSessions(limit, link)
    val routing = WebTransportRouting.On(WebTransportEndpoint(sessions, holds, config))
    launch { Http3ServerConnection(this, link, config, 0.bytes, onRequest, webTransport = routing).serve() }
    return WebTransportRig(connection, peerStreams, sessions, holds, link.pool)
}

/** A client with WebTransport routing over a fake connection, whose bidirectional opens take [bidi]. */
internal suspend fun TestScope.clientRig(
    config: TransportConfig = TransportConfig.Default.leaked(),
    holds: WebTransportStreamHolds = WebTransportStreamHolds.Default,
    bidi: List<QuicStream> = emptyList(),
    datagrams: FakeDatagrams = NoDatagrams,
): Pair<WebTransportRig, Http3Connection> {
    val peerStreams = Channel<QuicIncomingStream>(Channel.UNLIMITED)
    val outgoing = ArrayDeque<QuicSendStream>(listOf(2L, 6L, 10L).map { FakeSend(it, StalledStream(emptyList())) })
    val connection = FakeQuicConnection(outgoing, peerStreams.receiveAsFlow(), ArrayDeque(bidi), datagrams = datagrams)
    val link = QuicLink(connection, config)
    val sessions = WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl, link)
    val routing = WebTransportRouting.On(WebTransportEndpoint(sessions, holds, config))
    val client = Http3Connection.bootstrap(this, link, config, routing)
    return WebTransportRig(connection, peerStreams, sessions, holds, link.pool) to client
}

/** An established session on a scripted CONNECT stream; the peer's FIN on [connect] ends it. */
internal class OpenSession(
    val core: WebTransportSessionCore,
    val connect: ConnectStreamPeer,
    /** The session once its block runs. */
    val control: Deferred<WebTransportSessionCore>,
    val end: Deferred<SessionOver>,
)

/** What a test session's block does with the peer's streams. */
internal sealed interface StreamsHandler

/** Accepts no stream: the peer's wait for one who does. */
internal data object NoHandler : StreamsHandler

/** Accepts the peer's streams, both kinds, until the session ends: [uni] and [bidi] are their blocks. */
internal class Handles(
    val uni: suspend (SessionReceiveStream) -> Unit = {},
    val bidi: suspend (SessionStream) -> Unit = {},
) : StreamsHandler

/** Runs [block] with the session, which ends as the block does. */
internal class Runs(
    val block: suspend (WebTransportSessionCore) -> Unit,
) : StreamsHandler

/** The block waits for the session's end, then until [release]: the app is not done with the session yet. */
internal class HoldsAfterEnd(
    val release: CompletableDeferred<Unit>,
) : StreamsHandler

/** Answers [session]'s CONNECT and runs it, its block handling the peer's streams as [handler] says. */
internal fun TestScope.open(
    session: WebTransportSessionCore,
    handler: StreamsHandler = NoHandler,
): OpenSession {
    val peer = ConnectStreamPeer()
    val control = CompletableDeferred<WebTransportSessionCore>()
    val stream = FakeStream(session.id.id, peer)
    val raw = RawStream.Both(stream.send, stream.receive)
    val pool = session.table.link.pool
    // A block form (Runs) is run as accept and connect run theirs: the app's unread streams are swept when it is done.
    val runner: suspend (suspend () -> Unit) -> SessionOver =
        if (handler is Runs) {
            { block -> session.runApp(raw, pool, TransportConfig.Default.leaked(), block) }
        } else {
            { block -> session.run(raw, pool, TransportConfig.Default.leaked(), block) }
        }
    val end =
        async {
            runner {
                control.complete(session)
                when (handler) {
                    NoHandler -> session.awaitEnd()
                    is HoldsAfterEnd -> {
                        session.awaitEnd()
                        handler.release.await()
                    }
                    is Handles ->
                        coroutineScope {
                            launch {
                                session.streams.acceptUniEach {
                                    handler.uni(
                                        (it as Arrival.Confirmed).stream as SessionReceiveStream,
                                    )
                                }
                            }
                            session.streams.acceptEach { handler.bidi((it as Arrival.Confirmed).stream as SessionStream) }
                        }
                    is Runs -> handler.block(session)
                }
            }
        }
    return OpenSession(session, peer, control, end)
}

/** A bidirectional stream this side opened in the session. */
internal suspend fun WebTransportSessionCore.openedBidi(): SessionStream =
    assertIs<StreamOpen.Opened<WebTransportStream>>(streams.openBidi(Deadline.UntilClosed)).stream as SessionStream

/** A unidirectional stream this side opened in the session. */
internal suspend fun WebTransportSessionCore.openedUni(): SessionSendStream =
    assertIs<StreamOpen.Opened<WebTransportSendStream>>(streams.openUni(Deadline.UntilClosed)).stream as SessionSendStream

/** The peer's close with nothing to say, which its FIN alone is too. */
internal val PeerClosedClean: SessionOver = SessionOver.peerClosed(0u, "")

/** An end, or a state that holds one, is told by its codes and texts, not by the object: [actual] tells what [expected] does. */
internal fun assertTells(
    expected: Any,
    actual: Any?,
    message: String? = null,
) = assertEquals(expected.toString(), actual.toString(), message)

/** Why a read, a write or a wait answered no value. */
internal fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("answered $it") }, { it })

/** The session a connect made. */
internal fun Outcome<Http3WebTransportSession, Failure>.session(): Http3WebTransportSession = fold({ it }, { fail("no session: $it") })

/** Why a connect made no session. */
internal fun Outcome<Http3WebTransportSession, Failure>.why(): WebTransportFailure = assertIs<WebTransportRejected>(failure()).failure
