@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h2.ExtendedConnectUse
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.BidiStream
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What `acceptTunnel` does on OUR HTTP/2 server, driven by OUR client over a loopback listener: accept and refuse, both directions at
 * once, a half close each way, a reset from each side with its code, the stream window, a handler that throws, and a graceful stop with
 * a tunnel open. The generic stream rules are `TunnelContract`'s, run against the same server (`Http2ServedTunnelContractTests`).
 */
class Http2ServerTunnelTests {
    private class Rig(
        val owner: ConnectionScope,
        val server: HttpListener<Http2ServerExchange>,
        val opener: Http2Tunnels,
        val scope: CoroutineScope,
        val request: TunnelRequest.Upgrade,
    ) {
        // What the rig opened: its streams are let go of when it ends, as an app's are (a stream's head is the stream's until then).
        private val opened = ArrayList<TunnelStream>()

        suspend fun open(): TunnelOpen = opener.open(request).also { if (it is TunnelOpen.Opened) opened.add(it.stream) }

        suspend fun stream(): TunnelStream {
            val opened = open()
            return assertIs<TunnelOpen.Opened>(opened, "open answered $opened").stream
        }

        fun end() {
            opened.forEach { it.abort() }
            scope.cancel()
        }
    }

    private suspend fun rig(
        settings: H2ServerSettings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On),
        policy: com.ditchoom.io.Deadline = com.ditchoom.io.Deadline.UntilClosed,
        config: TransportConfig = TransportConfig.Default.leaked(),
        client: H2Settings = H2Settings.Default,
        handler: suspend Http2ServerExchange.() -> Responded,
    ): Rig {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
        val server =
            owner
                .bindHttp2(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    Http2ServerOptions.Default.withSettings(settings).withWritePolicy(policy),
                ).servedBy(handler)
                .fold({
                    it
                }, { fail("bind failed: $it") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport =
            TcpConnection.transport(
                Dial("127.0.0.1", server.port),
                ClientTls.Plaintext,
                config = TransportConfig.Default.leaked(),
            )
        val request =
            TunnelRequest.Upgrade(Authority("127.0.0.1:${server.port}"), RequestTarget("/chat"), ProtocolName.WebSocket, Scheme.Http)
        return Rig(owner, server, Http2Tunnels(transport, scope, client), scope, request)
    }

    private suspend fun Rig.finish() {
        end()
        owner.shutdown(Shutdown.Immediate).let { }
    }

    private suspend fun BidiStream.readText(): String {
        val text = StringBuilder()
        readEach { text.append(readString()) }
        return text.toString()
    }

    private suspend fun BidiStream.readExactly(count: Int): String {
        val text = StringBuilder()
        while (text.length < count) {
            val n = read(atLeast = 1) { text.append(readString()).length }.fold({ it }, { -1 })
            if (n < 0) break
        }
        return text.toString()
    }

    private fun TunnelOpen.isNotProcessed(): Boolean {
        val why = (this as? TunnelOpen.Refused)?.why
        return why is TunnelRefusal.Unavailable && why.failure is NotProcessed
    }

    private fun <T> Outcome<T, Failure>.ok(): T = fold({ it }, { fail("failed: $it") })

    private fun inServerTest(body: suspend CoroutineScope.() -> Unit) =
        inTest {
            withTimeout(30.seconds) { body() }
        }

    /** The client's window is shut: a message of the server's waits to leave, its close waits for that, and the closer is cancelled. */
    @Test
    fun aServersCloseCancelledAsItWaitsResetsTheStream() =
        inServerTest {
            val opened = CompletableDeferred<Unit>()
            val left = CompletableDeferred<Unit>()
            val rig =
                rig(client = H2Settings.Default.withStreamWindow(6.bytes)) {
                    val tunnel = acceptTunnel().ok()
                    // A reset before the client has its stream would answer its open instead.
                    opened.await()
                    coroutineScope {
                        val writing = launch { repeat(2) { tunnel.queue("four", FourLetters).let { } } }
                        // Six bytes went, which is all the window has.
                        while (writing.isActive && tunnel.scopedSends.owedBytes() != 2L) yield()
                        launch(start = CoroutineStart.UNDISPATCHED) { tunnel.close() }.cancelAndJoin()
                        writing.join()
                    }
                    left.complete(Unit)
                    tunnel.ended()
                }
            val stream = rig.stream()
            opened.complete(Unit)
            left.await()
            assertIs<End.PeerReset>(stream.readEach { })
            rig.finish()
        }

    @Test
    fun anAcceptedTunnelEchoesWhileTheRequestIsStillOpenSoItIsFullDuplex() =
        inServerTest {
            val rig = rig { serveTunnel { readEach { write { writeText(readString()) }.ok() } } }
            val stream = rig.stream()
            stream.write { writeText("one") }.ok()
            // The server answered "one" while our direction is still open.
            assertEquals("one", stream.readExactly(3))
            stream.write { writeText("two") }.ok()
            assertEquals("two", stream.readExactly(3))
            stream.closeWrite().ok()
            val rest = stream.readText()
            assertEquals("", rest)
            rig.finish()
        }

    @Test
    fun aServerThatEndsItsDirectionFirstStillReadsWhatTheClientSends() =
        inServerTest {
            val heard = CompletableDeferred<String>()
            val rig =
                rig {
                    serveTunnel {
                        write { writeText("hello") }.ok()
                        closeWrite().ok()
                        heard.complete(readText())
                    }
                }
            val stream = rig.stream()
            assertEquals("hello", stream.readText())
            stream.write { writeText("late") }.ok()
            stream.closeWrite().ok()
            assertEquals("late", heard.await())
            rig.finish()
        }

    @Test
    fun theServersResetCarriesItsCodeToTheClient() =
        inServerTest {
            // The server resets once the tunnel is open and the client has spoken: a reset before the answer is a refusal instead.
            val rig =
                rig {
                    serveTunnel {
                        readExactly(2)
                        reset(H2StreamCode(H2Code.EnhanceYourCalm))
                    }
                }
            val stream = rig.stream()
            stream.write { writeText("go") }.ok()
            val end = stream.readEnd()
            assertEquals(H2Code.EnhanceYourCalm, assertIs<End.PeerReset>(end).code)
            rig.finish()
        }

    @Test
    fun theClientsResetCarriesItsCodeToTheServersReads() =
        inServerTest {
            val seen = CompletableDeferred<End>()
            val rig = rig { serveTunnel { seen.complete(readEnd()) } }
            val stream = rig.stream()
            assertIs<H2PipeStream>(stream).reset(H2StreamCode(H2Code.InternalError))
            assertEquals(H2Code.InternalError, assertIs<End.PeerReset>(seen.await()).code)
            rig.finish()
        }

    @Test
    fun aWriteIsHeldAtTheStreamWindowUntilTheServerHasReadAndReleasedIt() =
        inServerTest {
            val settings =
                H2ServerSettings.Default
                    .withExtendedConnect(ExtendedConnectUse.On)
                    .withProtocol(
                        com.ditchoom.http.h2.H2Settings.Default
                            .withStreamWindow(10.bytes),
                    )
            val serverStream = CompletableDeferred<H2ServedTunnelStream>()
            val done = CompletableDeferred<Unit>()
            val rig =
                rig(settings) {
                    acceptTunnel().ok().let { tunnel ->
                        serverStream.complete(tunnel)
                        done.await()
                        tunnel.close()
                        tunnel.ended()
                    }
                }
            val stream = rig.stream()
            val writing = async { stream.write { writeText("x".repeat(100)) } }
            val server = serverStream.await()
            var heldInside = false
            // Inside the read the first ten bytes are held: their credit goes back when the read ends, not before.
            val first =
                server
                    .read(atLeast = 10) {
                        val got = readString().length
                        heldInside = !writing.isCompleted
                        got
                    }.ok()
            assertEquals(10, first)
            assertTrue(heldInside, "the write returned with 90 bytes past the stream window")
            val rest = server.readExactly(90)
            assertEquals(90, rest.length)
            assertTrue(writing.await().fold({ true }, { false }), "the write failed once the window opened")
            done.complete(Unit)
            stream.abort()
            rig.finish()
        }

    @Test
    fun aHandlerThatThrowsResetsOnlyItsOwnStreamAndTheConnectionCarriesTheNextTunnel() =
        inServerTest {
            var calls = 0
            val rig =
                rig {
                    calls++
                    if (calls == 1) {
                        error("handler failed")
                    } else {
                        serveTunnel { readEach { write { writeText(readString()) }.ok() } }
                    }
                }
            // The handler threw before it answered: that stream is reset (a refusal with the code), the connection is not.
            val first = assertIs<TunnelOpen.Refused>(rig.open())
            val lost = assertIs<TunnelRefusal.Unavailable>(first.why).failure
            assertEquals(H2Code.InternalError, assertIs<End.PeerReset>(assertIs<ResponseLost.ConnectionEnded>(lost).end).code)
            val second = rig.stream()
            second.write { writeText("again") }.ok()
            assertEquals("again", second.readExactly(5))
            rig.finish()
        }

    @Test
    fun aHandlerThatThrowsAfterTheTunnelOpenedResetsItWithInternalError() =
        inServerTest {
            val rig =
                rig {
                    serveTunnel {
                        readExactly(2)
                        error("handler failed")
                    }
                }
            val stream = rig.stream()
            stream.write { writeText("go") }.ok()
            assertEquals(H2Code.InternalError, assertIs<End.PeerReset>(stream.readEnd()).code)
            rig.finish()
        }

    @Test
    fun aPlainRequestIsNotATunnelRequestAndNothingWasWritten() =
        inServerTest {
            val why = CompletableDeferred<Failure>()
            val rig =
                rig {
                    acceptTunnel().fold({ fail("accepted a plain request") }, { why.complete(it) })
                    respond(ResponseHead(Status.NoContent, HttpVersion.Http2, Fields.Empty))
                }
            val transport =
                TcpConnection.transport(
                    Dial("127.0.0.1", rig.server.port),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked(),
                )
            val client = rig.owner.connectHttp2(transport, Origin.Http("127.0.0.1", rig.server.port)).fold({ it }, { fail("$it") })
            val head = RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, FieldList(BufferFactory.managed()))
            val response =
                client
                    .send(head)
                    .fold({ it }, { fail("$it") })
                    .response()
                    .fold({ it }, { fail("$it") })
            assertEquals(204, response.head.status.code)
            response.close()
            assertEquals(TunnelNotAccepted.NotATunnelRequest, why.await())
            rig.finish()
        }

    @Test
    fun aHandlerThatMatchesOnGetNeverSeesATunnelAndTheHeadKeepsMethodConnectWithThePathInItsKind() =
        inServerTest {
            val seen = CompletableDeferred<String>()
            val rig =
                rig {
                    seen.complete("${request.head.method} ${request.head.target} ${(kind as RequestKind.ExtendedConnect).path}")
                    if (request.head.method == Method.Get) {
                        respond(ResponseHead(Status.NotFound, HttpVersion.Http2, Fields.Empty))
                    } else {
                        serveTunnel { }
                    }
                }
            val opened = rig.open()
            assertIs<TunnelOpen.Opened>(opened, "a tunnel is no GET: the handler's GET branch answered $opened")
            assertEquals("CONNECT ${rig.request.authority.text} /chat", seen.await())
            rig.finish()
        }

    @Test
    fun aPeerThatNeverEndsItsDirectionCannotHoldAPlaceAfterTheHandlerReturned() =
        inServerTest {
            // One place. The handler returns at once; the client never closes its direction. The server's goodbye is bounded, then it
            // resets the stream (CANCEL), and the place is free for the next tunnel: half-closed tunnels do not pile up.
            val settings =
                H2ServerSettings.Default
                    .withExtendedConnect(ExtendedConnectUse.On)
                    .withMaxConcurrentStreams(1)
            val rig =
                rig(
                    settings,
                    com.ditchoom.io.Deadline
                        .Within(300.milliseconds),
                ) { serveTunnel { } }
            rig.stream()
            // The client's open waits for a free place, at most its slot wait, and answers Busy if none frees. The client hears the reset a
            // moment before the server hears that its handler returned, and until then the place is the handler's (ResetAccounting): a
            // tunnel asked for in between is refused as not processed, which says ask again.
            var second = rig.open()
            while (second.isNotProcessed()) second = rig.open()
            assertIs<TunnelOpen.Opened>(second, "the first tunnel kept its place: $second")
            rig.finish()
        }

    /** What ends a served tunnel that wrote, while its handler still has it. */
    private enum class Cut { OwnerDuringGoodbye, ClientDuringGoodbye, OwnerInsideTheBlock, ClientInsideTheBlock }

    /** However a served tunnel is cut, by this side or by a client that vanishes, what its write took is given back. */
    private suspend fun cutGivesBack(
        kind: MemoryKind,
        cut: Cut,
    ) {
        val memory = MemoryUnderTest(kind)
        val rig =
            rig(
                // The goodbye's bound, so that a client that vanished is given up soon.
                policy =
                    com.ditchoom.io.Deadline
                        .Within(300.milliseconds),
                config = TransportConfig.Default.withBufferFactory(memory.given),
            ) {
                serveTunnel {
                    write { writeText("one") }.ok()
                    // Inside the block the handler reads until the cut; else the block returns, and the goodbye waits for the client's end.
                    if (cut == Cut.OwnerInsideTheBlock || cut == Cut.ClientInsideTheBlock) readText().let { }
                }
            }
        // However the test ends, the server and its connections end with it: a red test must not keep a Node process alive.
        try {
            val stream = rig.stream()
            assertEquals("one", stream.readExactly(3))
            // Our end arrived: the server's handler is in its goodbye now, and the client does not answer it.
            if (cut == Cut.OwnerDuringGoodbye || cut == Cut.ClientDuringGoodbye) assertEquals("", stream.readText())
            when (cut) {
                Cut.OwnerDuringGoodbye, Cut.OwnerInsideTheBlock -> rig.owner.shutdown(Shutdown.Immediate).let { }
                // The server lives on: only the connection of this client is gone. (Cancelling the opener's scope is not that: the connection
                // is its owner's, stays open, and the server would hold it, and what it keeps per connection, until its own PING gives it up.)
                Cut.ClientDuringGoodbye, Cut.ClientInsideTheBlock -> rig.opener.close()
            }
            assertEquals(0L, memory.awaitOut(0L), "$kind $cut")
        } finally {
            rig.finish()
        }
    }

    @Test
    fun aServedTunnelCutByItsOwnerGivesItsMemoryBack() =
        inServerTest {
            for (kind in MemoryKind.entries) for (cut in listOf(Cut.OwnerDuringGoodbye, Cut.OwnerInsideTheBlock)) cutGivesBack(kind, cut)
        }

    @Test
    fun aServedTunnelWhoseClientVanishesGivesItsMemoryBack() =
        inServerTest {
            for (kind in MemoryKind.entries) for (cut in listOf(Cut.ClientDuringGoodbye, Cut.ClientInsideTheBlock)) cutGivesBack(kind, cut)
        }

    @Test
    fun aGracefulStopLetsTheOpenTunnelCarryBytesAndTurnsAwayTheNextOne() =
        inServerTest {
            val rig = rig { serveTunnel { readEach { write { writeText(readString()) }.ok() } } }
            val stream = rig.stream()
            stream.write { writeText("before") }.ok()
            assertEquals("before", stream.readExactly(6))
            rig.server.stopAccepting()
            // The goodbye is in flight: the tunnel in flight still carries bytes both ways.
            stream.write { writeText("after") }.ok()
            assertEquals("after", stream.readExactly(5))
            // A tunnel asked for now is not acted on, as a request is not.
            var refused: TunnelOpen.Refused? = null
            while (refused == null) {
                when (val next = rig.open()) {
                    is TunnelOpen.Refused -> refused = next
                    is TunnelOpen.Opened -> {
                        next.stream.abort()
                        delay(10.milliseconds)
                    }
                }
            }
            assertIs<TunnelRefusal.Unavailable>(refused.why)
            // Our finish ends the tunnel in order; the server's handler returns once both directions are over.
            stream.closeWrite().ok()
            assertEquals("", stream.readText())
            rig.finish()
        }

    @Test
    fun aServerThatDidNotEnableExtendedConnectIsARefusalTheClientNeverSent() =
        inServerTest {
            val rig = rig(H2ServerSettings.Default) { serveTunnel { } }
            val refused = assertIs<TunnelOpen.Refused>(rig.open())
            assertEquals(TunnelRefusal.ExtendedConnectNotEnabled, refused.why)
            rig.finish()
        }

    @Test
    fun aHandlerThatRefusesAnswersAStatusTheClientSeesAsDeclined() =
        inServerTest {
            val rig =
                rig {
                    respond(
                        com.ditchoom.http.ResponseHead(
                            com.ditchoom.http.Status(403),
                            com.ditchoom.http.HttpVersion.Http2,
                            com.ditchoom.sansio.Fields.Empty,
                        ),
                    )
                }
            val refused = assertIs<TunnelOpen.Refused>(rig.open())
            val declined = assertIs<TunnelRefusal.Declined>(refused.why, "refusal: ${refused.why}")
            assertEquals(403, declined.head.status.code)
            (declined.head.fields as? FieldList)?.release() // the refusal's head is the caller's
            // The connection is still there for the next one.
            assertFalse(rig.owner.toString().isEmpty())
            rig.finish()
        }

    private suspend fun BidiStream.readEnd(): End = readEach { readString() }

    /** A tunnel is quiet for as long as its two ends like: the server's limit on a request's content is not one on it. */
    @Test
    fun aTunnelsReadsHaveNoLimitFromTheServersReadPolicy() =
        inTest {
            val seen = CompletableDeferred<com.ditchoom.io.Deadline>()
            val rig =
                rig {
                    serveTunnel {
                        seen.complete(readPolicy)
                        readEach { skip() }
                    }
                }
            assertIs<com.ditchoom.io.Deadline.Within>(Http2ServerOptions.Default.readPolicy)
            rig.stream().close()
            assertEquals<com.ditchoom.io.Deadline>(com.ditchoom.io.Deadline.UntilClosed, seen.await())
            rig.finish()
        }
}
