@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.quic.InternalQuicApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.AfterGivingUp
import com.ditchoom.http.h3.ConnectionAborted
import com.ditchoom.http.h3.CriticalStreamGuard
import com.ditchoom.http.h3.CriticalStreamType
import com.ditchoom.http.h3.DecoderStreamWrite
import com.ditchoom.http.h3.Discarded
import com.ditchoom.http.h3.FieldSectionsUnanswered
import com.ditchoom.http.h3.FrameHeads
import com.ditchoom.http.h3.GoAwayId
import com.ditchoom.http.h3.GoAwayReceived
import com.ditchoom.http.h3.H3Origin
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3Layer
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.PriorityField
import com.ditchoom.http.h3.QpackDecoder
import com.ditchoom.http.h3.QpackDecoderDriver
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackDecoderStream
import com.ditchoom.http.h3.QpackEncoderDriver
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackInstructionReader
import com.ditchoom.http.h3.QpackSectionRead
import com.ditchoom.http.h3.QpackStream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ReceiveAbandoned
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.h3.RequestStreamReader
import com.ditchoom.http.h3.RequestsInFlight
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.SettingsReceived
import com.ditchoom.http.h3.StreamFrames
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.abandonIfStalled
import com.ditchoom.http.h3.abandonStalledStream
import com.ditchoom.http.h3.addQpackTo
import com.ditchoom.http.h3.alreadyGone
import com.ditchoom.http.h3.checkFieldSectionSendable
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.http.h3.client.sizeOrMax
import com.ditchoom.http.h3.client.validatePeerSettings
import com.ditchoom.http.h3.endOnOurBug
import com.ditchoom.http.h3.isMalformedInput
import com.ditchoom.http.h3.loweringFrom
import com.ditchoom.http.h3.requestAnswered
import com.ditchoom.http.h3.requestStarted
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.toHttp3StreamId
import com.ditchoom.http.h3.tooManyGivenUp
import com.ditchoom.http.h3.tunnel.CONNECT_UDP
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.tunnel.UdpTunnels
import com.ditchoom.http.h3.typed
import com.ditchoom.http.h3.webtransport.StreamRouted
import com.ditchoom.http.h3.webtransport.WebTransportAdvertisement
import com.ditchoom.http.h3.webtransport.WebTransportEndpoint
import com.ditchoom.http.h3.webtransport.WebTransportRouting
import com.ditchoom.http.h3.webtransport.WebTransportStreamRouter
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.placing
import com.ditchoom.http.h3.wireType
import com.ditchoom.http.server.EarlyAnswer
import com.ditchoom.http.server.EarlyRequests
import com.ditchoom.http.tell
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicPathUse
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.handled
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

/**
 * The **server** side of an HTTP/3 connection (RFC 9114 §3.2) — the production counterpart to the
 * client [Http3Connection], run once per accepted QUIC connection by [bindHttp3].
 *
 * [serve] opens the server control unidirectional stream (its first frame is the server SETTINGS),
 * optionally the QPACK encoder/decoder streams when [qpackCapacity] > 0, then routes peer-initiated
 * streams: the client control stream's SETTINGS sizes the QPACK encoder; the client QPACK streams
 * drive the decoder/encoder; and each client **bidirectional** stream is one request — decoded into an
 * [Http3ServerRequest], paired with an [Http3ServerResponse], and handed to [onRequest]. After the
 * handler returns, any unread request body is drained and the response is FIN'd.
 *
 * With [qpackCapacity] > 0 the server speaks dynamic QPACK (RFC 9204) in both directions: it decodes
 * requests through a [QpackDecoderDriver] fed by the client's encoder stream and compresses responses through
 * a [QpackEncoderDriver]. With capacity 0 (default) it stays static-table-only, which is always legal.
 *
 * This server never pushes (RFC 9114 §4.6): browsers do not accept it and neither endpoint here implements it. A client's
 * MAX_PUSH_ID is accepted and its value ignored (§7.2.7), and a CANCEL_PUSH or PRIORITY_UPDATE naming a push id is H3_ID_ERROR, since none was promised.
 */
@ExperimentalHttpApi
public class Http3ServerConnection internal constructor(
    private val scope: CoroutineScope,
    private val link: QuicLink,
    private val config: TransportConfig,
    private val qpackCapacity: ByteCount,
    private val onRequest: suspend Http3ServerExchange.() -> Responded,
    // Which requests that arrived as 0-RTT run before the handshake is confirmed; the rest wait for it.
    private val early: EarlyRequests = NoneEarly,
    // Whether client streams naming a WebTransport session are routed to it (draft-ietf-webtrans-http3-17 §4).
    private val webTransport: WebTransportRouting = WebTransportRouting.Off,
    // Answers each WebTransport CONNECT when [webTransport] is on.
    private val onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    // How long the server waits for its client, how large a head may be, and what it has for HTTP/3 alone.
    private val options: Http3Told = Http3Told(),
    // Makes the sockets of UDP tunnels when the options make this server a proxy.
    opener: UdpTargetOpener = UdpTargetOpener.Udp,
    relayOpener: UdpRelayOpener = UdpRelayOpener.Udp,
) {
    private val pool = link.pool
    private val handlers = HandlerRunner(config.workers)

    // Declared before [serverDecoder] because that initializer takes it. Reads `qpackDecoderStream`
    // (assigned later, when the uni stream opens) only inside `write`, which cannot run until the
    // connection is bootstrapped.
    private val decoderAcks =
        object : QpackDecoderStream(scope) {
            override suspend fun write(instruction: QpackDecoderInstruction) = writeQpackDecoderInstruction(instruction)

            override suspend fun broke(bug: Throwable): Nothing = link.endOnOurBug(scope, bug)

            override suspend fun ends(violation: Http3Violation) = abortConnection(Http3StreamException(violation))
        }

    private val serverDecoder: QpackDecoderDriver? =
        if (qpackCapacity > ByteCount.ZERO) {
            QpackDecoderDriver(
                QpackDecoder(qpackCapacity.inWholeBytes, options.head.maxHeadBytes.inWholeBytes, BLOCKED_STREAMS, options.head.maxFields),
                decoderAcks,
                link.watch,
            ) {
                Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(link.awaitEnd()))
            }
        } else {
            null
        }

    // A field section past the head's limit is refused for what its frame says, before any of it is taken.
    private val headStarts = FrameHeads(options.head.maxHeadBytes)

    // The client's SETTINGS, once they arrived: a WebTransport CONNECT is judged against them.
    private val clientSettings = CompletableDeferred<Http3Settings>()

    private val tunnels = UdpTunnels()

    // The UDP proxying of this connection, when the options turn it on.
    private val udpProxying: UdpProxying =
        when (val use = options.http3.udpProxy) {
            UdpProxyUse.Off -> UdpProxying.Off
            is UdpProxyUse.On ->
                UdpProxying.On(
                    UdpProxyServing(use, link, config, ClientSettings(link, clientSettings), tunnels, opener, relayOpener) {
                        abortConnection(Http3StreamException(it))
                    },
                )
        }

    // The client's SETTINGS_MAX_FIELD_SECTION_SIZE (RFC 9114 §4.2.2) once its SETTINGS arrived; until then, or when it
    // names none, what it will take is unbounded.
    @Volatile
    private var clientFieldSectionLimit: Long = Long.MAX_VALUE

    @Volatile
    private var serverEncoder: QpackEncoderDriver? = null
    private var qpackEncoderStream: H3Stream? = null
    private var qpackDecoderStream: H3Stream? = null
    private val encoderStreamWriteMutex = Mutex()
    // No decoderStreamWriteMutex: [decoderAcks] owns that stream's lock. See [QpackDecoderStream].

    // The largest MAX_PUSH_ID the client sent, or -1: this server never pushes, but a later one may not be lower (§7.2.7).
    private var clientMaxPushId: Long = -1

    // The push id of the client's last GOAWAY (§5.2), which a later one may not exceed; read only by the control reader.
    private var clientGoawayId: Long = Long.MAX_VALUE

    // RFC 9114 §6.2 / RFC 9204 §4.2: one control and one of each QPACK stream per peer. Every later
    // one is a connection error — see CriticalStreamGuard for what a duplicate actually breaks.
    private val criticalStreams = CriticalStreamGuard()

    // Connection-abort latch (RFC 9114 §8): a fatal connection-level violation closes the connection
    // exactly once. Guarded by abortMutex so concurrent stream handlers can't double-close.
    //
    // The latch IS the violation that tripped it (the client's [Http3Connection.connectionError] shape),
    // not a separate boolean beside it: "aborted" and "why" can then never disagree, and [serve] needs
    // the typed code to answer the streams that keep arriving after the CONNECTION_CLOSE.
    private val abortMutex = Mutex()

    @Volatile
    private var connectionError: Http3StreamException? = null

    // The requests in flight: a graceful end waits for them, and a close that did not wait lists them as unfinished.
    private val flights = RequestsInFlight()

    // The server's control stream, once it is open: where GOAWAY goes.
    private val controlOut = CompletableDeferred<ControlOut>()

    private val requests = RequestIds()
    private val goodbyeStarted = AtomicInt(0)

    /** The client's bidirectional streams being served, requests, sessions and tunnels alike, and since when there was none. */
    private val served = AtomicInt(0)
    private val quietSince = AtomicLong(config.clock.now().raw)
    private val goodbyeSettled = CompletableDeferred<Unit>()

    /** The server's control stream: open, or never opened because the role ended first. */
    private sealed interface ControlOut {
        class Open(
            val stream: H3Stream,
        ) : ControlOut

        data object NeverOpened : ControlOut
    }

    /** What the QUIC connection's close asks of this connection: the two GOAWAYs, then the requests in flight. */
    internal val layer = Http3Layer(flights, webTransport, tunnels) { sayGoodbye() }

    /**
     * Runs the HTTP/3 server role over its connection, and returns how the connection ended once it has. A connection
     * that ends before the server's own streams are open (a client that closed right after its handshake) ends the
     * role as any end does.
     */
    public suspend fun serve(): QuicConnectionEnd {
        try {
            link.openUniStream().also {
                writeControlStreamHeader(it)
                controlOut.complete(ControlOut.Open(it))
            }
            if (qpackCapacity > ByteCount.ZERO) {
                qpackEncoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_ENCODER) }
                qpackDecoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_DECODER) }
            }
        } catch (e: Http3TransportException) {
            when (e.failure) {
                is Http3TransportFailure.Gone.ConnectionEnded -> return e.failure.end
                is Http3TransportFailure.Gone.PeerStopped,
                is Http3TransportFailure.NotNow.ReadDeadlinePassed,
                is Http3TransportFailure.Gone.WriteDeadlinePassed,
                is Http3TransportFailure.Gone.WriteCut,
                Http3TransportFailure.NotNow.OpenDeadlinePassed,
                is Http3TransportFailure.Gone.ReadingStopped,
                is Http3TransportFailure.ReadRefused,
                is Http3TransportFailure.NotNow.SenderBusy,
                is Http3TransportFailure.NeverThis.TooLarge,
                -> throw e
            }
        }
        if (webTransport is WebTransportRouting.On || udpProxying is UdpProxying.On) {
            scope.launch { link.datagramRoutes.run { abortConnection(Http3StreamException(it)) } }
        }
        when (val wt = webTransport) {
            WebTransportRouting.Off -> Unit
            is WebTransportRouting.On -> wt.endpoint.routeEscalations { abortConnection(Http3StreamException(it)) }
        }
        link.connection.layerAbove(layer)
        return link.acceptEachStream(serverDecoder?.abandonments ?: ReceiveAbandoned.Nobody) { stream ->
            webTransport.placing(stream) { serveStream(stream) }
        }
    }

    /**
     * Tells the client this server is going away (RFC 9114 §5.2), in the two steps the RFC gives: a GOAWAY naming the largest
     * possible id, which refuses nothing; one round trip later, so the requests the client sent before it heard that have
     * arrived, a GOAWAY naming the first id this server did not see, from which every request is refused. The requests below it
     * run to their end. Once only: a second call waits for the first.
     */
    private suspend fun sayGoodbye() {
        if (!goodbyeStarted.compareAndSet(0, 1)) return goodbyeSettled.await()
        try {
            when (val control = controlOut.await()) {
                ControlOut.NeverOpened -> Unit
                is ControlOut.Open -> {
                    Http3StreamWriter.writeFrame(control.stream, Http3Frame.GoAway(LARGEST_REQUEST_ID))
                    roundTrip()
                    Http3StreamWriter.writeFrame(control.stream, Http3Frame.GoAway(requests.refuseTheRest()))
                }
            }
        } catch (_: Http3TransportException) {
            // The connection ended under the goodbye: there is nobody left to tell.
        } finally {
            goodbyeSettled.complete(Unit)
        }
    }

    /** Waits one round trip of the path that carries, on the config's clock: the time the RFC asks between the two GOAWAYs. Without such a path none. */
    private suspend fun roundTrip() {
        val read = link.connection.stats()
        if (read !is QuicStatsRead.Read) return
        val path = read.stats.paths.firstOrNull { it.use is QuicPathUse.Carries } ?: return
        val clock = config.clock
        clock.sleepUntil(Nanos(clock.now().raw + path.roundTrip.expected.inWholeNanoseconds))
    }

    /** The role is over, however it ended: a goodbye still waiting for a control stream that never opened has nobody to tell, and ends. */
    internal fun roleEnded() {
        controlOut.complete(ControlOut.NeverOpened)
    }

    /**
     * Ends the connection in order once it carried no request for [com.ditchoom.http.server.ServerWaits.idle]: the goodbye, then what the client sent
     * before it heard that, then the close. QUIC's own idle timeout is no such wait: a client that only sends PINGs keeps a connection for good.
     */
    internal suspend fun endWhenIdle() {
        val wait = options.waits.idle
        if (wait !is Deadline.Within) return
        val clock = config.clock
        var due = Nanos(quietSince.load()).after(wait.duration)
        while (true) {
            clock.sleepUntil(due)
            val now = clock.now()
            due = if (served.load() != 0) now.after(wait.duration) else Nanos(quietSince.load()).after(wait.duration)
            if (now.raw >= due.raw) return link.connection.close(QuicAppErrorCode(Http3ErrorCode.NO_ERROR), "idle").let { }
        }
    }

    /** Says the goodbye alone, as a server's `stopAccepting` does: the requests in flight go on. */
    internal suspend fun stopAccepting() = layer.sayGoodbye()

    /** One client-initiated stream, for its life: a request on a bidirectional stream, else a unidirectional one. */
    private suspend fun serveStream(stream: H3Stream) {
        try {
            // A connection this server has already aborted (RFC 9114 §8) serves nothing more. The
            // CONNECTION_CLOSE is what ends the connection, but until the peer has acted on it
            // streams keep arriving, and taking one would mean decoding it against QPACK state we
            // have already declared broken — a request whose field section references the dynamic
            // table then blocks on a Required Insert Count nothing will ever raise, and the client
            // waits for a response that cannot come. Answer with the connection's own code
            // instead, so the failure the client sees is the one that actually happened.
            connectionError?.let { return stream.resetQuietly(it.errorCode, ResetWhy.AfterAbort(it.errorCode)) }
            if (stream.streamId.isUnidirectional) {
                handleUniStream(stream)
            } else {
                if (!requests.takes(stream.streamId.id)) {
                    // Past the last GOAWAY: refused before any processing, so the client may send it again elsewhere (RFC 9114 §5.2).
                    return stream.resetQuietly(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.RejectedAfterGoAway)
                }
                served.addAndFetch(1).let { }
                try {
                    when (val wt = webTransport) {
                        WebTransportRouting.Off -> handleRequest(stream, stream.begins(options.headDuration))
                        is WebTransportRouting.On -> handleBidiStream(stream, wt.router)
                    }
                } finally {
                    // Before the count: whoever reads 0 there reads this time, or a later one.
                    quietSince.store(config.clock.now().raw)
                    served.addAndFetch(-1).let { }
                }
            }
        } catch (_: Http3StreamException) {
            // A single stream failing must not take the connection down.
        } catch (_: Http3TransportException) {
            // The client stopped this one stream (a request cancelled mid-response), or the connection
            // ended under its handler: the stream's or the connection's own end, never the connection's
            // failure. [serve] observes the end when every handler has returned.
        }
    }

    private suspend fun handleUniStream(stream: H3Stream) {
        // The control and QPACK streams carry this connection's own state, which an early request's field section may need:
        // an early one is read at once (it arrived with its replay accepted).
        // The type prefix and a control stream's frames are read in place by one reader; what it leaves stays with the
        // stream for the QPACK readers.
        val frames = Http3StreamReader(stream)
        try {
            val until = stream.begins(options.headDuration)
            val type = readStreamType(stream, frames, until)
            if (type != WebTransportWire.WT_UNI_STREAM_TYPE) webTransport.placed(stream)
            when (type) {
                Http3StreamType.CONTROL ->
                    claimCriticalStream(CriticalStreamType.CONTROL) {
                        handleControl(frames)
                    }
                // The client's QPACK encoder stream drives our decoder's dynamic table (RFC 9204 §4.3).
                Http3StreamType.QPACK_ENCODER ->
                    claimCriticalStream(CriticalStreamType.QPACK_ENCODER) {
                        // With no dynamic table the instructions are still read, against a table of no capacity: one
                        // that sets a capacity or inserts is the client's QPACK_ENCODER_STREAM_ERROR (RFC 9204 §4.3).
                        readClientEncoderInstructions(stream, serverDecoder ?: noTableDecoder())
                    }
                // The client's QPACK decoder stream acks our encoder's inserts/sections (§4.4).
                Http3StreamType.QPACK_DECODER ->
                    claimCriticalStream(CriticalStreamType.QPACK_DECODER) {
                        readClientDecoderInstructions(stream)
                    }
                // Only a server opens a push stream (RFC 9114 §6.2.2).
                Http3StreamType.PUSH -> abortConnection(Http3StreamException(Http3Violation.Streams.PushStreamFromClient))
                WebTransportWire.WT_UNI_STREAM_TYPE ->
                    when (val wt = webTransport) {
                        WebTransportRouting.Off -> drain(stream)
                        is WebTransportRouting.On -> routed(wt.router.route(stream, frames, options.headDuration, until))
                    }
                // Reserved/GREASE streams.
                else -> drain(stream)
            }
        } finally {
            frames.release()
        }
    }

    /**
     * A client bidirectional stream with WebTransport on: its first varint says whether it is a request or, as the 0x41
     * signal, a WebTransport stream (draft-17 §4.3). The look leaves the bytes with the stream for whichever reads it, and
     * is one wait with what is read after it: a client that says nothing is abandoned by name at the deadline.
     */
    private suspend fun handleBidiStream(
        stream: H3Stream,
        router: WebTransportStreamRouter,
    ) {
        val frames = Http3StreamReader(stream)
        val until = stream.begins(options.headDuration)
        try {
            val first =
                try {
                    stream.naming({ options.headDuration }) { frames.peekVarInt(until) }
                } catch (e: Http3TransportException) {
                    abandonIfStalled(stream, options.headDuration, e)
                    return
                }
            if (first == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
                frames.nextVarInt()
                return routed(router.route(stream, frames, options.headDuration, until))
            }
        } finally {
            frames.release()
        }
        webTransport.placed(stream)
        handleRequest(stream, until)
    }

    private suspend fun routed(routed: StreamRouted) {
        when (routed) {
            StreamRouted.Done -> Unit
            is StreamRouted.ConnectionError -> abortConnection(routed.error)
        }
    }

    /**
     * Read a client unidirectional stream's type prefix (RFC 9114 §6.2) under [config]'s read deadline —
     * the one read in [handleUniStream] that deadline governs. A client that opens a stream and never says
     * what it is must not be waited on forever, and giving up on it is named and told to the client
     * exactly as [handleRequest] does for a bidirectional stream: the failure is thrown as the
     * per-stream [Http3StreamException] that [serve] swallows, so the connection survives.
     *
     * This is the head of a peer-initiated stream — the read waiting for what the client already owes —
     * which is exactly the set of reads [TransportConfig.readPolicy] governs; [Http3Connection.route]
     * bounds its mirror of this read the same way, and [drain] and the QPACK pumps, on the far side of
     * that line, bound nothing.
     */
    private suspend fun readStreamType(
        stream: H3Stream,
        frames: Http3StreamReader,
        until: WaitEnd,
    ): Long =
        try {
            stream.naming({ options.headDuration }) { frames.nextVarInt(until) }
        } catch (e: Http3TransportException) {
            abandonIfStalled(stream, options.headDuration, e)
            throw e
        }

    /**
     * Feed the client's QPACK encoder-stream instructions into our [decoder] until the stream ends —
     * the server's counterpart of [Http3Connection.readPeerEncoderInstructions].
     */
    private suspend fun readClientEncoderInstructions(
        stream: H3Stream,
        decoder: QpackDecoderDriver,
    ) = readCriticalQpackStream(QpackStream.ENCODER) {
        val reader = QpackInstructionReader.encoder(stream, pool)
        while (true) {
            // No deadline, on purpose. config.readPolicy is a *caller-facing* policy — the request reads
            // want its 15s default — but this stream is idle by design between the client's header-block
            // insertions, so arming it here would make ordinary silence look like a failure. Liveness
            // belongs to the connection's idle timeout, which is what the client control stream relies on
            // by reading with no deadline.
            val instruction = reader.next()
            if (instruction == null) {
                // The client FINed its encoder stream. Not this pump's ordinary exit — RFC 9204 §4.2
                // gives it none: "The sender MUST NOT close either of these streams […] Closure of
                // either unidirectional stream type MUST be treated as a connection error of type
                // H3_CLOSED_CRITICAL_STREAM". This stream is the only thing keeping [decoder]'s dynamic
                // table equal to the client's encoder table.
                criticalStreamClosed(CriticalStreamType.QPACK_ENCODER)
                break
            }
            decoder.applyEncoderInstruction(instruction)
        }
    }

    /**
     * Feed the client's QPACK decoder-stream instructions into our encoder until the stream ends — the
     * server's counterpart of [Http3Connection.readPeerDecoderInstructions].
     */
    private suspend fun readClientDecoderInstructions(stream: H3Stream) =
        readCriticalQpackStream(QpackStream.DECODER) {
            val reader = QpackInstructionReader.decoder(stream)
            val noInsertsEncoder = QpackEncoderDriver(0.bytes) {}
            while (true) {
                // Read FIRST, then dispatch. `serverEncoder?.process(reader.next() ?: break)` reads like a
                // loop over instructions, but a safe call does not evaluate its argument when the receiver is
                // null — so with no encoder yet (the client advertised QPACK_MAX_TABLE_CAPACITY: 0, or its
                // SETTINGS have not arrived) nothing was read, nothing suspended, and `while (true)` spun at
                // 100% CPU for the life of the connection. A conformant client reaches that: §4.2 says both
                // endpoints open a decoder stream, whatever capacity they advertise.
                //
                // No deadline, for the same reason as the encoder pump above: the client acknowledges
                // only what our encoder inserted, so this stream is quiet whenever we are.
                val instruction = reader.next()
                if (instruction == null) {
                    // §4.2 again, and it names BOTH instruction streams: this one is what acknowledges our
                    // encoder's insertions, so the client closing it strands every dynamic entry we insert
                    // as un-acknowledged and the encoder eventually stops being able to evict.
                    criticalStreamClosed(CriticalStreamType.QPACK_DECODER)
                    break
                }
                // With no encoder these acknowledge insertions never made: read against a table that holds none, so
                // an increment or a section acknowledgment is the client's QPACK_DECODER_STREAM_ERROR (RFC 9204 §4.4).
                (serverEncoder ?: noInsertsEncoder).processDecoderInstruction(instruction)
            }
        }

    /**
     * Run a critical QPACK stream pump [body], turning what comes out of it into a *connection* abort —
     * the server's counterpart of [Http3Connection.readCriticalQpackStream]: the typed
     * [Http3StreamException] the [QpackInstructionReader] / [QpackDecoderDriver] / [QpackEncoderDriver] raises for a
     * bad instruction, and a read deadline expiring inside the pump. A clean end-of-stream
     * returns normally; cancellation propagates.
     */
    private suspend inline fun readCriticalQpackStream(
        qpackStream: QpackStream,
        body: () -> Unit,
    ) {
        try {
            body()
        } catch (e: Http3TransportException) {
            // A pump reads with no deadline, so none can pass; were one to reach this loop, a critical QPACK stream
            // dying must be a typed connection abort (RFC 9204 §4.2), not something the connection survives blind.
            // The connection ending, or the client stopping the stream, is [serveStream]'s to take.
            when (e.failure) {
                is Http3TransportFailure.NotNow.ReadDeadlinePassed ->
                    abortConnection(Http3StreamException(Http3Violation.QpackPumpDeadlineExpired(qpackStream, e)))
                is Http3TransportFailure.Gone.ConnectionEnded,
                is Http3TransportFailure.Gone.PeerStopped,
                is Http3TransportFailure.Gone.WriteDeadlinePassed,
                is Http3TransportFailure.Gone.WriteCut,
                Http3TransportFailure.NotNow.OpenDeadlinePassed,
                is Http3TransportFailure.Gone.ReadingStopped,
                is Http3TransportFailure.ReadRefused,
                is Http3TransportFailure.NotNow.SenderBusy,
                is Http3TransportFailure.NeverThis.TooLarge,
                -> throw e
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3StreamException) {
            // RFC 9204 §4.2: an error detected on the peer's QPACK instruction stream is a CONNECTION
            // error of that stream's type (§8.3 — QPACK_ENCODER_STREAM_ERROR / QPACK_DECODER_STREAM_ERROR),
            // never a per-stream one. The instruction stream is the only thing keeping this decoder's
            // dynamic table equal to the client's encoder table, so a refused instruction means the two
            // have already diverged: every later field section referencing the table decodes to the wrong
            // fields or blocks on a Required Insert Count that never arrives. Letting [serve]'s per-stream
            // catch swallow it — the arm that keeps ONE REQUEST from taking the connection down — would
            // leave the server serving requests off a table it knows is wrong. [Http3Connection] escalates
            // the same way; this is the server's half.
            abortConnection(e)
        }
    }

    /**
     * Read the client's control stream and enforce its framing rules (RFC 9114 §6.2.1 / §7.2.4),
     * mirroring the client [Http3Connection.handleControl]: the first frame MUST be SETTINGS (else
     * [Http3ErrorCode.MISSING_SETTINGS], or [Http3ErrorCode.CLOSED_CRITICAL_STREAM] when the critical
     * stream ends first); the SETTINGS are validated (duplicate / reserved-HTTP2 ids ⇒
     * [Http3ErrorCode.SETTINGS_ERROR]) and size our encoder. Subsequent frames are checked by
     * [readControlFrames]. Any violation is a *connection* error, so it [aborts the connection].
     */
    private suspend fun handleControl(reader: Http3StreamReader) {
        try {
            when (val first = reader.nextFrame()) {
                // The control stream is critical; the peer ending it before SETTINGS is fatal (§6.2.1).
                null ->
                    abortConnection(Http3StreamException(Http3Violation.Streams.ControlStreamEndedBeforeSettings))
                !is Http3Frame.Settings ->
                    abortConnection(Http3StreamException(Http3Violation.Settings.FirstControlFrameNotSettings(first.wireType)))
                else -> {
                    // Reject duplicate / reserved-HTTP2 setting ids (H3_SETTINGS_ERROR) before using them.
                    val clientSettings = validatePeerSettings(first.entries)
                    clientFieldSectionLimit = clientSettings.maxFieldSectionSize.sizeOrMax
                    link.watch.tell { SettingsReceived(it, H3Role.Server, clientSettings) }
                    this.clientSettings.complete(clientSettings)
                    if (qpackCapacity > ByteCount.ZERO) {
                        val clientMax = clientSettings.qpackMaxTableCapacity
                        if (clientMax > 0.bytes) {
                            // Until it is here answers are written without a dynamic table: who waits for the settings waits for no more.
                            @Suppress("TOLD_TOO_EARLY")
                            serverEncoder =
                                QpackEncoderDriver(
                                    clientMax,
                                    clientSettings.qpackBlockedStreams,
                                    remembersNoMore = { n -> link.watch.tell { FieldSectionsUnanswered(it, H3Role.Server, n) } },
                                ) { writeQpackEncoderInstruction(it) }
                                    .also { it.setCapacity(minOf(qpackCapacity, clientMax)) }
                        }
                    }
                    readControlFrames(reader)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3TransportException) {
            // The connection ended with the control stream still open — the connection's close, not a
            // control-stream violation. [servePeerStreams] ends this reader.
            throw e
        } catch (e: Http3StreamException) {
            abortConnection(e)
        } catch (e: Throwable) {
            if (!isMalformedInput(e) && !alreadyGone(e)) link.endOnOurBug(scope, e) // our own bug, not the peer's control stream
            abortConnection(Http3StreamException(Http3Violation.ControlStreamError(e)))
        }
    }

    /**
     * Read the client control frames after SETTINGS, enforcing §7.2.4 sequencing. MAX_PUSH_ID is accepted and its value
     * ignored (§7.2.7: this server never pushes); GOAWAY (client graceful shutdown, §5.2) is accepted; CANCEL_PUSH names a push never promised
     * (§7.2.3); GREASE/unknown frames are ignored (§9).
     * A reserved HTTP/2 frame, a second SETTINGS, a PUSH_PROMISE, or a request-stream frame (DATA/HEADERS)
     * on the control stream is [Http3ErrorCode.FRAME_UNEXPECTED] — thrown for [handleControl] to abort on.
     */
    private suspend fun readControlFrames(reader: Http3StreamReader) {
        while (true) {
            val frame = reader.reading(StreamFrames.Known).nextFrame()
            // A peer that only repeats these is given up as one that sends only unknown frames.
            if (frame != null) reader.ignore(frame)
            when (frame) {
                // The client closed its control stream. RFC 9114 §6.2.1: "If either control stream is
                // closed at any point, this MUST be treated as a connection error of type
                // H3_CLOSED_CRITICAL_STREAM." Breaking here silently would leave this server with no way
                // to ever receive a MAX_PUSH_ID, a GOAWAY, or a CANCEL_PUSH again.
                null -> {
                    criticalStreamClosed(CriticalStreamType.CONTROL)
                    break
                }
                // MAX_PUSH_ID is client→server (§7.2.7); this server never pushes, so its value is ignored, but it cannot go down.
                is Http3Frame.MaxPushId -> {
                    if (frame.pushId <
                        clientMaxPushId
                    ) {
                        throw Http3StreamException(Http3Violation.Ids.MaxPushIdDecreased(clientMaxPushId, frame.pushId))
                    }
                    clientMaxPushId = frame.pushId
                }
                // A client's GOAWAY (§5.2) names a push id and never raises it.
                is Http3Frame.GoAway -> {
                    clientGoawayId = frame.loweringFrom(clientGoawayId)
                    link.watch.tell { GoAwayReceived(it, H3Role.Server, GoAwayId(clientGoawayId)) }
                }
                // CANCEL_PUSH (§7.2.3) withdraws a push this server promised; it promises none, so any push id is the client's error.
                is Http3Frame.CancelPush -> throw Http3StreamException(Http3Violation.Ids.CancelPushNotPromised(frame.pushId))
                // PRIORITY_UPDATE (RFC 9218 §7.1): a client's new priority for a request, applied to its response.
                is Http3Frame.PriorityUpdateRequest -> {
                    val id = frame.prioritizedElementId
                    // Only a client-initiated bidirectional stream carries a request: ids 0, 4, 8, ...
                    if (id < 0 || id % 4 != 0L) throw Http3StreamException(Http3Violation.Ids.PriorityUpdateIdInvalid(frame.wireType, id))
                    when (val parsed = PriorityField.parse(frame.priorityFieldValue)) {
                        is PriorityField.Parsed.Priority -> flights.update(id, parsed.priority)
                        // A field that is no Dictionary is ignored (RFC 8941 §4.2), leaving the priority as it was.
                        PriorityField.Parsed.Malformed -> Unit
                    }
                }
                // A pushed response's priority (RFC 9218 §7.1): no push was made, so any id is the client's error.
                is Http3Frame.PriorityUpdatePush ->
                    throw Http3StreamException(Http3Violation.Ids.PriorityUpdateIdInvalid(frame.wireType, frame.prioritizedElementId))
                // GREASE/unknown frames are ignored (§9); a reserved HTTP/2 type is FRAME_UNEXPECTED (§7.1).
                is Http3Frame.Unknown -> throw Http3StreamException(Http3Violation.Placement.ReservedHttp2Frame(frame.type))
                // PUSH_PROMISE is a request-stream frame and never valid on the control stream (§7.2.5).
                is Http3Frame.PushPromise ->
                    throw Http3StreamException(Http3Violation.Placement.PushPromiseOnControlStream)
                // SETTINGS may appear only once, as the first frame; a second is a violation (§7.2.4).
                is Http3Frame.Settings ->
                    throw Http3StreamException(Http3Violation.Placement.SecondSettingsFrame)
                // DATA/HEADERS are request-stream frames and are never valid on the control stream (§4.1).
                is Http3Frame.Data, is Http3Frame.Headers ->
                    throw Http3StreamException(
                        Http3Violation.Placement.UnexpectedFrame(frame.wireType, Http3FrameContext.CONTROL_STREAM),
                    )
            }
        }
    }

    /**
     * Run [handle] as the reader of this connection's one [type] stream, or abort the connection when
     * the client has already opened one (RFC 9114 §6.2 / RFC 9204 §4.2 — `H3_STREAM_CREATION_ERROR`).
     *
     * The abort has to happen here rather than by throwing: [serve]'s per-stream `catch` deliberately
     * swallows an [Http3StreamException] so one stream cannot take the connection down, which is right
     * for a request and wrong for this — a duplicate critical stream *is* a connection error.
     */
    private suspend fun claimCriticalStream(
        type: CriticalStreamType,
        handle: suspend () -> Unit,
    ) {
        val duplicate = criticalStreams.claim(type)
        if (duplicate != null) return abortConnection(Http3StreamException(duplicate))
        handle()
    }

    /**
     * The reader of this connection's [type] stream saw end-of-stream — the server's half of
     * [Http3Connection.criticalStreamClosed], and the same two RFC sentences.
     *
     * RFC 9114 §6.2.1: *"If either control stream is closed at any point, this MUST be treated as a
     * connection error of type H3_CLOSED_CRITICAL_STREAM."* RFC 9204 §4.2, of the QPACK instruction
     * streams: *"Closure of either unidirectional stream type MUST be treated as a connection error of
     * type H3_CLOSED_CRITICAL_STREAM."* Both say "either", which is why the rule is one rule and not a
     * per-role one: this server enforces it on the streams the client opens, exactly as the client
     * enforces it on ours.
     *
     * Aborts rather than throwing: [serve]'s per-stream `catch` swallows an [Http3StreamException] so
     * one request cannot take the connection down, which is right for a request and wrong for this — the
     * same reason [claimCriticalStream] aborts. Not [abandonStalledStream] either: nothing stalled, and
     * STOP_SENDING is meaningless on a stream the client has already closed.
     *
     * The connection ending under the reader never reaches here: that read raises the connection's end
     * as an [Http3TransportException], which [serveStream] takes as the connection's end (see
     * [CriticalStreamGuard.peerClosed]).
     */
    private suspend fun criticalStreamClosed(type: CriticalStreamType) {
        abortConnection(Http3StreamException(criticalStreams.peerClosed(type)))
    }

    /**
     * Record a fatal connection-level violation (RFC 9114 §8) and close the connection exactly once,
     * sending a CONNECTION_CLOSE carrying [Http3StreamException.errorCode] as the application error code
     * ([QuicLink.closeWithError]). Idempotent — a second violation, or a close that fails because the
     * connection is already gone, is ignored.
     */
    private suspend fun abortConnection(error: Http3StreamException) {
        abortMutex.withLock {
            if (connectionError != null) return
            connectionError = error
        }
        link.watch.tell { ConnectionAborted(it, H3Role.Server, error.violation) }
        try {
            link.closeWithError(error.errorCode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!alreadyGone(e)) throw e
            // Connection already torn down — the violation is still recorded via the latch.
        }
    }

    /** Read one request off a client bidi [stream], its head [until] the head's wait is over, run [onRequest], then drain the body + FIN. */
    private suspend fun handleRequest(
        stream: H3Stream,
        until: WaitEnd,
    ) {
        // An early request's HEADERS are read at once — whether it may run before the handshake is
        // confirmed depends on what they say ([early]); what runs on it is held below until then.
        // The request is in flight from its stream's arrival: a graceful end waits for its handler. A CONNECT leaves flight below:
        // a WebTransport session lives as long as its connection, and has its own drain.
        stream.joinFlight(flights)
        val reader = RequestStreamReader(stream, headStarts)
        try {
            val streamId = stream.streamId.toHttp3StreamId()
            val section =
                stream.naming({ options.headDuration }) {
                    decodeSection(readRequestHeaders(reader, until).encodedFieldSection, streamId, reader)
                }
            val asked = Http3MessageRules.request(section)
            section.releasingOnFailure {
                link.watch.requestStarted(H3Role.Server, stream, section)
                // The response goes out as the request's Priority header says (RFC 9218 §5), unless a PRIORITY_UPDATE said better.
                stream.settlePriority(PriorityField.of(section.fields))
            }
            // CONNECT, plain (RFC 9114 §4.4) or extended (RFC 9220): the protocols served over it are WebTransport and UDP proxying,
            // each when the options turn it on. Any other CONNECT, which names its target in :authority, else it was refused above, is
            // answered 501, the stream ended.
            val plain =
                when (asked) {
                    is Http3MessageRules.Request.Plain -> asked
                    is Http3MessageRules.Request.Connect -> {
                        // A CONNECT's head is read as text, whole (a session's or a tunnel's, rare): its fields are copied to the heap, the section given back.
                        val all = section.asList()
                        section.release()
                        stream.leaveFlightToHandler()
                        awaitHandshakeConfirmed(stream)
                        serveConnect(stream, reader, all, asked.authority)
                        return
                    }
                }
            val request =
                section.releasingOnFailure {
                    val method = typed(":method") { Method(pseudo(section.pseudo, ":method")) }
                    val path = typed(":path") { RequestTarget(pseudo(section.pseudo, ":path")) }
                    Http3ServerRequest(
                        head = typed(":path") { RequestHead(method, path, HttpVersion.Http3, section.fields) },
                        scheme = typed(":scheme") { Scheme(pseudo(section.pseudo, ":scheme")) },
                        authority = plain.authority,
                        headerFields = section.fields,
                        reader = reader,
                        readTimeout = options.contentDuration,
                        decodeFields = { decodeSection(it, streamId, reader) },
                        bound = plain.bound,
                        memory = link.bufferFactory,
                    )
                }
            try {
                val response =
                    Http3ServerResponse(stream) { head, sectionFields -> encodeSection(head, sectionFields, streamId) }
                val exchange = H3ServerExchange(request, response, config.writePolicy, link.bufferFactory)
                val responded =
                    handled(threw = { thrown ->
                        // A violation the handler met reading the request is answered below as reactToRequestError says, which also
                        // ends the response by reset or by the connection's end.
                        if (thrown !is Http3StreamException) cutShort(stream, Http3ErrorCode.INTERNAL_ERROR, ResetWhy.HandlerFailed)
                        throw thrown
                    }, cancelled = { cutShort(stream, Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled) }) {
                        if (stream.origin is H3Origin.Early &&
                            early.answer(request.head) == EarlyAnswer.Wait
                        ) {
                            awaitHandshakeConfirmed(stream)
                        }
                        handlers.onWorkers { exchange.onRequest() }
                    }
                // The handler returned: the response is complete. Draining an unread body can surface a connection-level
                // violation the handler never read (a reserved-HTTP2 / unexpected frame ⇒ FRAME_UNEXPECTED, or a malformed
                // trailing field section ⇒ QPACK_DECOMPRESSION_FAILED). Route it through reactToRequestError rather
                // than swallowing it, so the connection still aborts (RFC 9114 §7.1 / RFC 9204 §2.2);
                // a benign teardown failure (peer reset, connection already gone) is ignored.
                try {
                    request.drain()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Http3StreamException) {
                    reactToRequestError(stream, e)
                } catch (_: Http3TransportException) {
                    // The stream or the connection ended, or its read deadline passed, under a body nobody reads.
                }
                // A response the handler streamed is ended by its return; one it answered or reset has ended itself.
                if (responded !is Responded.Reset) {
                    try {
                        response.close()
                    } catch (e: CancellationException) {
                        // The request was abandoned while its end went out: whether the FIN left is not known, so the stream is reset, as for a handler.
                        cutShort(stream, Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                        throw e
                    } catch (_: Throwable) {
                        // a close that fails leaves the stream reset, which the peer reads
                    }
                }
            } finally {
                request.release()
            }
        } catch (e: Http3TransportException) {
            // readRequestHeaders waiting for HEADERS that never come: a client that opens a stream and says
            // nothing must not be waited on forever. The stall is named and told to the client (RESET_STREAM +
            // STOP_SENDING carrying H3_REQUEST_CANCELLED, RFC 9114 §4.1.1); one stream's stall is not the
            // connection's. Any other transport failure is the stream's or the connection's own end.
            abandonIfStalled(stream, options.headDuration, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3StreamException) {
            reactToRequestError(stream, e)
            throw e
        } finally {
            reader.release()
            stream.leaveFlightToHandler()
            serverEncoder?.streamOver(stream.streamId.toHttp3StreamId())
        }
    }

    /**
     * Ends a request whose handler did not return: the response's sending side is reset with [errorCode], so the client
     * sees the cut and never a FIN that makes the partial body look complete (RFC 9114 §4.1, §8.1), and the request's
     * receiving side is stopped with it, so the client stops sending a body nobody reads (§4.1). A response already
     * finished keeps its FIN. [errorCode] is `H3_INTERNAL_ERROR` for a handler that threw and `H3_REQUEST_CANCELLED` for a
     * handler whose coroutine was cancelled, which is the request being abandoned, not this server failing. Runs to its end
     * when the handler was cancelled.
     */
    private suspend fun cutShort(
        stream: H3Stream,
        errorCode: Long,
        why: ResetWhy,
    ) = withContext(NonCancellable) { stream.resetQuietly(errorCode, why) }

    /**
     * Hold a request that arrived as 0-RTT until the handshake is confirmed (RFC 8470 §3); raises the
     * connection's end if the handshake fails instead.
     */
    private suspend fun awaitHandshakeConfirmed(stream: H3Stream) {
        when (val origin = stream.origin) {
            H3Origin.Confirmed -> Unit
            is H3Origin.Early -> {
                link.watch.tell {
                    Waiting(
                        Where.Stream(it, stream.streamId.id),
                        WaitingFor.HandshakeConfirmation,
                        options.headDuration,
                    )
                }
                origin.handle.confirmed().fold(
                    { },
                    { throw Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(link.awaitEnd())) },
                )
            }
        }
    }

    /**
     * Read frames off a request [reader] until its first HEADERS frame (RFC 9114 §4.1), mirroring the
     * client [Http3Connection.readResponseHead]. GREASE/unknown extension frames before HEADERS are
     * ignored (§9); a reserved HTTP/2 type, a DATA-before-HEADERS, or any other request-stream frame is
     * an invalid sequence ⇒ [Http3ErrorCode.FRAME_UNEXPECTED]. A stream that ends first is
     * [Http3ErrorCode.REQUEST_INCOMPLETE].
     */
    private suspend fun readRequestHeaders(
        reader: Http3StreamReader,
        until: WaitEnd,
    ): Http3Frame.Headers =
        when (val frame = reader.nextFrame(until)) {
            null ->
                throw Http3StreamException(Http3Violation.Message.StreamEndedBeforeHeaders(Http3FrameContext.BEFORE_REQUEST_HEADERS))
            is Http3Frame.Headers -> frame
            // The reader passed over GREASE/unknown frames (§9); a reserved HTTP/2 type is FRAME_UNEXPECTED (§7.1).
            is Http3Frame.Unknown -> throw Http3StreamException(Http3Violation.Placement.ReservedHttp2Frame(frame.type))
            // DATA before HEADERS, SETTINGS, GOAWAY, … on a request stream — an invalid sequence (§4.1).
            else ->
                throw Http3StreamException(Http3Violation.Placement.UnexpectedFrame(frame.wireType, Http3FrameContext.REQUEST_HEAD))
        }

    /** Serves an Extended CONNECT by the protocol its `:protocol` names, when that is on; any other is refused. */
    private suspend fun serveConnect(
        stream: H3Stream,
        reader: Http3StreamReader,
        fields: List<QpackHeaderField>,
        authority: Authority,
    ) {
        val protocol =
            when (val named = pseudoNamed(fields, ":protocol")) {
                Pseudo.Absent -> return refuseConnect(stream)
                is Pseudo.Present -> named.value
            }
        val encode: suspend (List<QpackHeaderField>) -> SectionToSend = {
            encodeSection(it, Fields.Empty, stream.streamId.toHttp3StreamId())
        }
        val proxying = udpProxying
        if (protocol == CONNECT_UDP && proxying is UdpProxying.On) return proxying.serving.serve(stream, reader, fields, authority, encode)
        val served =
            when (val wt = webTransport) {
                WebTransportRouting.Off -> ConnectServed.NotWebTransport
                is WebTransportRouting.On ->
                    WebTransportServing(
                        wt.endpoint,
                        config,
                        ClientSettings(link, clientSettings),
                    ) { offer -> handlers.onWorkers { onWebTransport(offer) } }
                        .serve(stream, reader, fields, authority, protocol, encode)
            }
        if (served == ConnectServed.NotWebTransport) refuseConnect(stream)
    }

    /** Answers a CONNECT with `501` and ends the stream's sending direction with the response. */
    private suspend fun refuseConnect(stream: H3Stream) {
        encodeSection(listOf(QpackHeaderField(":status", "501")), Fields.Empty, stream.streamId.toHttp3StreamId())
            .sendOn(stream, SendEnd.Finish)
        stream.watch.requestAnswered(H3Role.Server, stream, 501)
    }

    /**
     * React to a violation while reading a request, per its scope (RFC 9114 §8) — mirroring the client
     * [Http3Connection.reactToResponseError]. An invalid frame *sequence*
     * ([Http3ErrorCode.FRAME_UNEXPECTED]), a malformed *frame* ([Http3ErrorCode.FRAME_ERROR], §7.1), and a
     * QPACK field-section decode failure ([Http3ErrorCode.QPACK_DECOMPRESSION_FAILED], RFC 9204 §2.2 — the
     * latter irrecoverably, since the dynamic table desynchronizes) are all *connection* errors, so the
     * whole connection is [aborted][abortConnection] with the code. A malformed *message*
     * ([Http3ErrorCode.MESSAGE_ERROR], §4.1.2) is stream-scoped, so only this request stream is reset.
     * Best-effort — a failure because the stream/connection is already gone is ignored.
     */
    private suspend fun reactToRequestError(
        stream: H3Stream,
        error: Http3StreamException,
    ) {
        try {
            when (error.errorCode) {
                Http3ErrorCode.FRAME_UNEXPECTED,
                Http3ErrorCode.FRAME_ERROR,
                Http3ErrorCode.QPACK_DECOMPRESSION_FAILED,
                -> abortConnection(error)
                else ->
                    if (error.violation is Http3Violation.Abuse.NothingButIgnored) {
                        stream.reset(error.errorCode, ResetWhy.LeftUnread)
                        streamGivenUp()
                    } else {
                        stream.reset(error.errorCode, ResetWhy.MessageMalformed(error.violation))
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!alreadyGone(e)) throw e
            // Already torn down.
        }
    }

    /** This side read a stream no further because the client sent too much to ignore on it: past what [StreamsGivenUp][com.ditchoom.http.h3.StreamsGivenUp] allows, the connection ends. */
    private suspend fun streamGivenUp() {
        if (link.givenUp.count() == AfterGivingUp.ConnectionEnds) abortConnection(Http3StreamException(tooManyGivenUp()))
    }

    /** Encode a field section through the dynamic encoder (when present) or the static codec. */
    private suspend fun encodeSection(
        head: List<QpackHeaderField>,
        fields: Fields,
        streamId: Http3StreamId,
    ): SectionToSend {
        // A section the client would refuse, for what it holds (§10.3) or for its size (§4.2.2), is not sent.
        Http3MessageRules.checkSendable(head, fields, request = false)
        checkFieldSectionSendable(head, fields, clientFieldSectionLimit)
        val encoder = serverEncoder
        return if (encoder != null) {
            // The dynamic table keys its entries by text: only here is a String made of a value.
            val all =
                ArrayList<QpackHeaderField>(head.size + fields.size).also {
                    it.addAll(head)
                    fields.addQpackTo(it)
                }
            encoder.encodeSection(all, streamId, pool)
        } else {
            val size = QpackFieldSectionCodec.wireSizeOf(head, fields)
            SectionToSend(
                pool.allocate(size.bytes).also {
                    QpackFieldSectionCodec.encodeWith(it, head, fields)
                    it.resetForRead()
                },
            )
        }
    }

    /** Decode a field section through the dynamic decoder (when present) or the static codec. */
    private suspend fun decodeSection(
        section: ReadBuffer,
        streamId: Http3StreamId,
        reader: Http3StreamReader,
    ): ReceivedSection {
        val decoder = serverDecoder
        if (decoder != null) return decoder.decodeSection(section, streamId, pool, link.bufferFactory, reader)
        return when (val read = staticOnlyDecoder.read(section, pool, link.bufferFactory)) {
            is QpackSectionRead.Fields -> read.section
            is QpackSectionRead.TooLarge -> throw Http3StreamException(read.violation)
            // No table holds no insertion to wait for: a section that needs one is refused as it is (RFC 9204 §2.1.2).
            is QpackSectionRead.Blocked -> {
                staticOnlyDecoder.unblocked()
                throw Http3StreamException(Http3Violation.Qpack.QpackBlockedStreamsExceeded(0))
            }
        }
    }

    /** Control stream: the type prefix `0x00` immediately followed by the SETTINGS frame. */
    private suspend fun writeControlStreamHeader(control: H3Stream) {
        val entries =
            mutableListOf(
                Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, qpackCapacity.inWholeBytes),
                Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, if (qpackCapacity > ByteCount.ZERO) BLOCKED_STREAMS else 0L),
                Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, options.head.maxHeadBytes.inWholeBytes),
            )
        when (val wt = webTransport) {
            WebTransportRouting.Off ->
                if (udpProxying is UdpProxying.On) {
                    entries += Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L)
                    entries += Http3Setting(Http3SettingId.H3_DATAGRAM, 1L)
                }
            // Both of a proxy's settings are among a session's.
            is WebTransportRouting.On ->
                entries += WebTransportAdvertisement.server(wt.endpoint.sessionLimit, WebTransportEndpoint.LocalReliableReset)
        }
        val settings = Http3Frame.Settings(entries)
        Http3StreamWriter.writeStreamType(control, Http3StreamType.CONTROL)
        Http3StreamWriter.writeFrame(control, settings)
    }

    private suspend fun writeStreamType(
        stream: H3Stream,
        type: Long,
    ) = Http3StreamWriter.writeStreamType(stream, type)

    private suspend fun writeQpackEncoderInstruction(instruction: QpackEncoderInstruction) {
        val stream = qpackEncoderStream ?: return
        Http3StreamWriter.writeEncoderInstruction(stream, encoderStreamWriteMutex, instruction)
    }

    private suspend fun writeQpackDecoderInstruction(instruction: QpackDecoderInstruction): DecoderStreamWrite {
        // Reported, not a silent early return: [serve] assigns the stream before it collects any peer
        // stream, so this is unreachable today — but it is unreachable by statement order, not by
        // construction, and the owner must not advance its count for bytes that never left. Unlike the
        // client's swallowed close, this one would happen on a LIVE connection.
        val stream = qpackDecoderStream ?: return DecoderStreamWrite.NotSent(DecoderStreamWrite.NotSentReason.StreamNotOpen)
        Http3StreamWriter.writeDecoderInstruction(stream, instruction)
        return DecoderStreamWrite.Sent
    }

    /**
     * Read and discard a client unidirectional stream this server does not interpret — a reserved/GREASE
     * type (RFC 9114 §6.2/§9), or a WebTransport stream with WebTransport disabled, until the client ends
     * or resets it. The point is flow control: nothing else will read those bytes, and unread bytes hold
     * the client's window for that stream shut.
     *
     * **No deadline**, for the reason the QPACK pumps have none: every stream reaching here is idle
     * *by design*. A conformant client opens both QPACK streams whatever capacity either side advertised
     * (RFC 9204 §4.2) and, having advertised `QPACK_MAX_TABLE_CAPACITY: 0`, then never sends an
     * instruction on them; a reserved stream may carry nothing at all. Under
     * [TransportConfig.readPolicy] that ordinary silence would pass the read's deadline, the drain would
     * end, and the window it exists to keep open would fill and stay full. Liveness here belongs to the
     * connection's idle timeout.
     *
     * Ending is therefore the client's to decide, and a FIN or a RESET_STREAM returns normally. Note this
     * is deliberately **not** [abandonStalledStream]'s arm — that names a stall and sends STOP_SENDING,
     * which on a critical stream is the wrong remedy (RFC 9204 §4.2 has closing one be a connection
     * error, not something to ask the client for).
     *
     * What reaches this function — GREASE, a reserved type, WebTransport with WebTransport disabled — really may
     * end whenever the client likes; a critical stream's ending is the business of the QPACK and control readers.
     */
    private suspend fun drain(stream: H3Stream) {
        if (stream.discardToEnd() == Discarded.TooLong) streamGivenUp()
    }

    /** The decoder of a server that keeps no dynamic table: static references and literals, which a section with no insertion count needs. */
    private val staticOnlyDecoder = QpackDecoder(0, options.head.maxHeadBytes.inWholeBytes, 0, options.head.maxFields)

    /** A decoder of no dynamic table, for a client's encoder stream on a server that keeps none (RFC 9204 §4.3). */
    private fun noTableDecoder() =
        QpackDecoderDriver(QpackDecoder(0, options.head.maxHeadBytes.inWholeBytes, 0, options.head.maxFields), decoderAcks) {
            Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(link.awaitEnd()))
        }

    private fun pseudo(
        fields: List<QpackHeaderField>,
        name: String,
    ): String =
        fields.firstOrNull { it.name == name }?.value
            ?: throw Http3StreamException(Http3Violation.PseudoHeaders.MissingPseudoHeader(name))

    /** A pseudo-header a section may or may not carry. */
    private sealed interface Pseudo {
        data object Absent : Pseudo

        class Present(
            val value: String,
        ) : Pseudo
    }

    /** Like [pseudo] but answers [Pseudo.Absent] instead of throwing when the pseudo-header is missing. */
    private fun pseudoNamed(
        fields: List<QpackHeaderField>,
        name: String,
    ): Pseudo {
        for (field in fields) if (field.name == name) return Pseudo.Present(field.value)
        return Pseudo.Absent
    }

    public companion object {
        /** The largest client-initiated bidirectional stream id: the first GOAWAY names it, so it refuses nothing (RFC 9114 §5.2). */
        private const val LARGEST_REQUEST_ID: Long = (1L shl 62) - 4

        /** Blocked-streams we permit the client's encoder to create when dynamic QPACK is on. */
        private const val BLOCKED_STREAMS: Long = 100
    }
}
