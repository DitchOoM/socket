@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.ClientReset
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A tunnel's open, cancelled at every step it takes: the tunnel is its caller's, who ends it, or was ended by the open. */
class TunnelOpensLeaveNothingTests {
    private val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)

    /** One open of [tunnels]; what is [left] open is asked of the tunnel's peer. */
    private class Case(
        private val tunnels: TunnelOpener,
        private val request: TunnelRequest,
        private val left: () -> List<String>,
    ) : OpenCase<TunnelOpen> {
        override suspend fun open(): TunnelOpen = tunnels.open(request)

        override suspend fun close(opened: TunnelOpen) {
            when (opened) {
                is TunnelOpen.Opened -> opened.stream.abort()
                is TunnelOpen.Refused -> ((opened.why as? TunnelRefusal.Declined)?.head?.fields as? FieldList)?.release()
            }
        }

        override fun leftOpen(): List<String> = left()

        // A scripted link closes its channels once and ignores a second close, so this world cannot count one.
        override fun endedTwice(): List<String> = emptyList()
    }

    /** Counts the connections that run. */
    private class Counting(
        private val inner: Transport,
    ) : Transport by inner {
        var running = 0
            private set

        override suspend fun run(session: Driven): Failure {
            running++
            try {
                return inner.run(session)
            } finally {
                running--
            }
        }
    }

    @Test
    fun anHttp1Tunnel() =
        runTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val link = ScriptedLink()
                    val memory = CountedMemory()
                    backgroundScope
                        .launch(on) {
                            delay(GAP)
                            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n")
                            delay(GAP)
                            link.peerSends("Upgrade: websocket\r\n\r\nhello")
                        }.let { }
                    val transport = Counting(ScriptedTransport(link, memory))
                    Case(Http1Tunnels(transport, CoroutineScope(SupervisorJob() + on)), request) {
                        List(transport.running) { "a connection" } + List(memory.outstanding) { "a buffer" }
                    }
                }
            assertTrue(steps > 2, "$steps steps")
        }

    @Test
    fun anHttp1TunnelThatIsDeclined() =
        runTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val link = ScriptedLink()
                    val memory = CountedMemory()
                    backgroundScope
                        .launch(on) {
                            delay(GAP)
                            link.peerSends("HTTP/1.1 403 Forbidden\r\nx-why: no\r\ncontent-length: 0\r\n\r\n")
                        }.let { }
                    val transport = Counting(ScriptedTransport(link, memory))
                    Case(Http1Tunnels(transport, CoroutineScope(SupervisorJob() + on)), request) {
                        List(transport.running) { "a connection" } + List(memory.outstanding) { "a buffer" }
                    }
                }
            assertTrue(steps > 1, "$steps steps")
        }

    @Test
    fun anHttp2Tunnel() =
        runTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val link = ScriptedLink()
                    val peer = Http2Peer(link, CoroutineScope(backgroundScope.coroutineContext + on))
                    backgroundScope.launch(on) { peer.accept().let { } }.let { }
                    Case(Http2Tunnels(ScriptedTransport(link), CoroutineScope(SupervisorJob() + on)), request) {
                        val asked = peer.request.isNotEmpty()
                        if (asked &&
                            peer.clientReset() == ClientReset.None &&
                            !link.clientWrites.isClosedForSend
                        ) {
                            listOf("a stream")
                        } else {
                            emptyList()
                        }
                    }
                }
            assertTrue(steps > 2, "$steps steps")
        }

    private companion object {
        val GAP = 3.milliseconds
    }
}
