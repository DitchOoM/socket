@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.tunnel.testkit.ConnectSetting
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.WireCode
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What is HTTP/2's own about a tunnel: RFC 8441's SETTINGS gate, the stream's reset codes, what a plain CONNECT is not. */
class Http2TunnelTests {
    @Test
    fun aServerThatDidNotEnableExtendedConnectIsARefusalAndNothingWasSent() =
        runBlocking {
            val rigs = Http2TunnelRigs(ConnectSetting.Withheld)
            val rig = rigs.create()
            val refused = assertIs<TunnelOpen.Refused>(rig.opener.open(rig.request))
            assertEquals(TunnelRefusal.ExtendedConnectNotEnabled, refused.why)
            assertEquals("", rig.peer.request, "RFC 8441 section 3: a client MUST NOT use the method then: no HEADERS were read")
            rigs.dispose()
        }

    @Test
    fun aPlainConnectIsNotSupportedOverHttp2() =
        runBlocking {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val refused = assertIs<TunnelOpen.Refused>(rig.opener.open(TunnelRequest.Connect(Authority("example.org:443"))))
            assertEquals(TunnelRefusal.NotSupported, refused.why)
            rigs.dispose()
        }

    @Test
    fun theRequestIsOneStreamWithoutEndStream() =
        runBlocking {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val opening =
                async { rig.opener.open(TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)) }
            rig.peer.accept()
            assertIs<TunnelOpen.Opened>(opening.await())
            // RFC 8441 section 4: the tunnel's stream is open in both directions: the HEADERS carry no END_STREAM.
            assertTrue(rig.peer.request.contains("endStream=false"), rig.peer.request)
            rigs.dispose()
        }

    @Test
    fun aResetWithACodeEndsTheServersReadsWithThatCode() =
        runBlocking {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            @Suppress("UNCHECKED_CAST")
            (stream as ResettableSendStream<H2StreamCode>).reset(H2StreamCode(H2Code.InternalError))
            val end = server.readEach { }
            val reset = assertIs<End.PeerReset>(end)
            assertEquals(H2Code.InternalError.wire, (reset.code as WireCode).wire)
            rigs.dispose()
        }
}
