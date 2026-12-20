@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.Http1TunnelRigs
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.read
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What is HTTP/1.1's own about a tunnel: the Upgrade request (RFC 9110 section 7.8), CONNECT (section 9.3.6), the protocol check. */
class Http1TunnelTests {
    private suspend fun head(link: ScriptedLink): String {
        val text = StringBuilder()
        while (!text.contains("\r\n\r\n")) {
            val step = link.clientWrites.receive()
            if (step is ScriptedLink.Written.Bytes) text.append(step.bytes.readText(step.bytes.remaining()))
        }
        return text.toString()
    }

    @Test
    fun anUpgradeRequestNamesTheProtocolAndAsksForTheSwitch() =
        runBlocking {
            val rigs = Http1TunnelRigs()
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            rig.peer.accept()
            assertIs<TunnelOpen.Opened>(opening.await())
            val request = rig.peer.request
            assertTrue(request.startsWith("GET /chat HTTP/1.1\r\n"), request)
            assertTrue(request.contains("host: example.com\r\n", ignoreCase = true), request)
            assertTrue(request.contains("connection: Upgrade\r\n", ignoreCase = true), request)
            assertTrue(request.contains("upgrade: websocket\r\n", ignoreCase = true), request)
            rigs.dispose()
        }

    @Test
    fun aConnectRequestAsksForAnAuthorityFormTargetAndAny2xxOpensTheTunnel() =
        runBlocking {
            val link = ScriptedLink()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val tunnels = Http1Tunnels(ScriptedTransport(link), scope)
            val opening = async { tunnels.open(TunnelRequest.Connect(Authority("example.org:443"))) }
            val request = head(link)
            assertTrue(request.startsWith("CONNECT example.org:443 HTTP/1.1\r\n"), request)
            link.peerSends("HTTP/1.1 200 Connection Established\r\n\r\n")
            assertIs<TunnelOpen.Opened>(opening.await())
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    @Test
    fun a101ThatNamesAnotherProtocolIsRefusedAndTheConnectionEnds() =
        runBlocking {
            val link = ScriptedLink()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val tunnels = Http1Tunnels(ScriptedTransport(link), scope)
            val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/"), ProtocolName.WebSocket)
            val opening = async { tunnels.open(request) }
            head(link)
            // RFC 9110 section 7.8: the client checks that the server switched to a protocol it offered.
            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: h2c\r\n\r\n")
            val refused = assertIs<TunnelOpen.Refused>(opening.await())
            val wrong = assertIs<TunnelRefusal.WrongProtocol>(refused.why)
            assertEquals(101, wrong.head.status.code)
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    @Test
    fun theServersFirstBytesAfterTheHeadAreTheTunnelsNotLost() =
        runBlocking {
            val link = ScriptedLink()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val tunnels = Http1Tunnels(ScriptedTransport(link), scope)
            val opening =
                async { tunnels.open(TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/"), ProtocolName.WebSocket)) }
            head(link)
            // Head and first tunnel bytes in one segment (RFC 9110 section 7.8: the server may send at once).
            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\nhello")
            val opened = assertIs<TunnelOpen.Opened>(opening.await())
            val text = opened.stream.read { readString() }.fold({ it }, { throw AssertionError("read failed: $it") })
            assertEquals("hello", text)
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
}
