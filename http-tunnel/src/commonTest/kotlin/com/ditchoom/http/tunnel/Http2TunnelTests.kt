@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.Origin
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.tunnel.testkit.ConnectSetting
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.WireCode
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** What is HTTP/2's own about a tunnel: RFC 8441's SETTINGS gate, the stream's reset codes, what a plain CONNECT is not. */
class Http2TunnelTests {
    @Test
    fun aServerThatDidNotEnableExtendedConnectIsARefusalAndNothingWasSent() =
        inTest {
            val rigs = Http2TunnelRigs(ConnectSetting.Withheld)
            val rig = rigs.create()
            val refused = assertIs<TunnelOpen.Refused>(rig.opener.open(rig.request))
            assertEquals(TunnelRefusal.ExtendedConnectNotEnabled, refused.why)
            assertEquals("", rig.peer.request, "RFC 8441 section 3: a client MUST NOT use the method then: no HEADERS were read")
            rigs.dispose()
        }

    @Test
    fun aPlainConnectIsNotSupportedOverHttp2() =
        inTest {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val refused = assertIs<TunnelOpen.Refused>(rig.opener.open(TunnelRequest.Connect(Authority("example.org:443"))))
            assertEquals(TunnelRefusal.NotSupported, refused.why)
            rigs.dispose()
        }

    @Test
    fun theRequestIsOneStreamWithoutEndStream() =
        inTest {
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
        inTest {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            assertIs<H2PipeStream>(stream).reset(H2StreamCode(H2Code.InternalError))
            val end = server.readEach { }
            val reset = assertIs<End.PeerReset>(end)
            assertEquals(H2Code.InternalError.wire, (reset.code as WireCode).wire)
            rigs.dispose()
        }

    // RFC 9113 sections 5.1 and 6.4: RST_STREAM moves the stream to closed in BOTH directions, so an h2 reset is not a
    // ResettableSendStream (which leaves the other direction alone).
    @Test
    fun aResetEndsBothDirectionsOurWritesFailAndOurReadsEndWeReset() =
        inTest {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<H2PipeStream>(assertIs<TunnelOpen.Opened>(opening.await()).stream)
            stream.reset(H2StreamCode(H2Code.Cancel))
            val write = stream.write { writeText("late") }
            assertEquals(H2Code.Cancel, assertIs<End.WeReset>(write.fold({ null }, { it })).code)
            val ours = stream.readEach { }
            assertEquals(H2Code.Cancel, assertIs<End.WeReset>(ours).code)
            // The peer's direction is gone too: it reads the reset with our code.
            val reset = assertIs<End.PeerReset>(server.readEach { })
            assertEquals(H2Code.Cancel.wire, (reset.code as WireCode).wire)
            rigs.dispose()
        }

    @Test
    fun resettingTwiceKeepsTheFirstCode() =
        inTest {
            val rigs = Http2TunnelRigs()
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<H2PipeStream>(assertIs<TunnelOpen.Opened>(opening.await()).stream)
            stream.reset(H2StreamCode(H2Code.InternalError))
            stream.reset(H2StreamCode(H2Code.Cancel))
            assertEquals(H2Code.InternalError, assertIs<End.WeReset>(stream.readEach { }).code)
            assertEquals(H2Code.InternalError.wire, (assertIs<End.PeerReset>(server.readEach { }).code as WireCode).wire)
            rigs.dispose()
        }

    // One connection for requests and tunnels: an opener made over a connection uses it as it is, and does not end it.
    @Test
    fun anOpenerOverAGivenConnectionOpensOnItAndLeavesItRunningWhenClosed() =
        inTest {
            val own = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val link = ScriptedLink()
            val peer = Http2Peer(link, own)
            val owner = ConnectionScope(own)
            val connection =
                owner
                    .connectHttp2(ScriptedTransport(link), Origin.Https("example.com"))
                    .fold({ it }, { fail("no connection: $it") })
            val opener = Http2Tunnels(connection, own)
            val opening =
                async { opener.open(TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)) }
            val server = peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            opener.close()
            stream.write { writeText("still here") }.fold({ }, { fail("write failed: $it") })
            stream.closeWrite().fold({ }, { fail("closeWrite failed: $it") })
            val text = StringBuilder()
            assertIs<End.PeerFinished>(server.readEach { text.append(readString()) })
            assertEquals("still here", text.toString())
            owner.shutdown(Shutdown.Immediate).let { }
            own.cancel()
        }
}
