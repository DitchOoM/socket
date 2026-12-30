@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.Arrival
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Real quiche on a virtual clock: a session whose streams nobody read ends and is swept, and the connection's receive window and
 * its stream count are what they were, so the next session on the connection does the same again. The window holds one session's
 * bytes and the stream limit one session's streams: a second session gets through only on what the first gave back (without the
 * sweep the second session's writes stay short of window for ever). The peer finishes what it writes, so the session's end resets
 * nothing: only the sweep returns the server's share.
 */
class WebTransportSweepVirtualTest {
    private val streams = 4
    private val perStreamBytes = 12 * 1024

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(streams.toUInt())))
            .withFlowControl(
                FlowControl.Default
                    .withInitialMaxData(64.KiB)
                    .withInitialMaxStreamDataBidiLocal(64.KiB)
                    .withInitialMaxStreamDataBidiRemote(64.KiB)
                    .withMaxConnectionWindow((FlowWindow.of(64.KiB) as FlowWindow.Made.Ok).window)
                    .withMaxStreamWindow((FlowWindow.of(64.KiB) as FlowWindow.Made.Ok).window),
            )

    @Test
    fun theWindowAndTheStreamCountComeBackAfterASessionOfUnreadStreamsEndedAndWasSwept() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val rounds = 2
            val serverOpened = IntArray(rounds)
            val serverDone = BooleanArray(rounds)
            var serverRound = 0
            val written = IntArray(rounds)
            val go = List(rounds) { CompletableDeferred<Unit>() }
            val clientDone = BooleanArray(rounds)
            val begin = CompletableDeferred<Unit>()

            val serving =
                launch {
                    server.serveHttp3(
                        options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                        onWebTransport = { offer ->
                            val round = serverRound++
                            offer.accept {
                                // Opens its streams and reads none of them: what the client writes on them is never read here.
                                repeat(streams) {
                                    val opened = assertIs<StreamOpen.Opened<WebTransportStream>>(open()).stream
                                    val hello = BufferFactory.deterministic().allocate(1.bytes)
                                    hello.writeByte(1)
                                    hello.resetForRead()
                                    opened.write(hello)
                                    hello.freeIfNeeded()
                                    serverOpened[round]++
                                }
                                awaitEnd()
                            }
                            serverDone[round] = true
                        },
                        onRequest = { respond(h3Head(Status.NotFound)) },
                    )
                }
            val clientRun =
                launch {
                    client.overHttp3(webTransport = WebTransportUse.On()) {
                        begin.await()
                        repeat(rounds) { round ->
                            val connected =
                                withSession(WebTransportRequest(Authority("localhost"), "/wt$round")) {
                                    val session = this
                                    coroutineScope {
                                        launch {
                                            acceptEach { arrival ->
                                                val stream = (arrival as Arrival.Confirmed).stream
                                                val bytes = BufferFactory.deterministic().allocate(perStreamBytes.bytes)
                                                repeat(perStreamBytes) { bytes.writeByte(7) }
                                                bytes.resetForRead()
                                                // Finished: the end of the session resets no direction whose FIN QUIC took, so the server alone gives these bytes back.
                                                stream.write(bytes)
                                                stream.send.closeWrite()
                                                bytes.freeIfNeeded()
                                                written[round]++
                                                // This side wants nothing the server sends on the stream: its receiving direction is stopped now.
                                                stream.receive.stop(WebTransportAppErrorCode(0u))
                                                session.awaitEnd()
                                            }
                                        }
                                        go[round].await()
                                        close()
                                    }
                                }
                            assertEquals(Outcome.Ok, connected.fold({ Outcome.Ok }, { it }), "round $round")
                            clientDone[round] = true
                        }
                    }
                }

            begin.complete(Unit)

            fun state() =
                "serverRound=$serverRound written=${written.toList()} opened=${serverOpened.toList()} clientDone=${clientDone.toList()} serverDone=${serverDone.toList()}"
            try {
                for (round in 0 until rounds) {
                    // Within a limit of virtual time: a round that is short of window or of streams never gets its bytes written.
                    try {
                        pair.runUntil(within = 30.seconds) { written[round] == streams }
                    } catch (e: IllegalStateException) {
                        throw IllegalStateException("round $round writing: ${state()}", e)
                    }
                    assertEquals(streams, serverOpened[round], "round $round: the server's streams were all opened")
                    pair.runFor(200.milliseconds)
                    go[round].complete(Unit)
                    try {
                        pair.runUntil(within = 30.seconds) { clientDone[round] && serverDone[round] }
                    } catch (e: IllegalStateException) {
                        throw IllegalStateException("round $round ending: ${state()}", e)
                    }
                }
            } finally {
                clientRun.cancel()
                serving.cancel()
                endBoth(pair, client, server)
            }
        }
}
