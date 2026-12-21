package com.ditchoom.http.h2

import com.ditchoom.http.Authority
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Extended CONNECT (RFC 8441): the server's SETTINGS_ENABLE_CONNECT_PROTOCOL (§3), the `:protocol` head (§4), and the stream as
 * a byte tunnel (DATA both ways, END_STREAM as each side's finish, RST_STREAM as the abrupt end).
 */
class ExtendedConnectTest {
    private val enable = 0x8 to 1L

    private fun connect(vararg fields: Pair<String, String>) =
        ExtendedConnect(
            ProtocolName.WebSocket,
            Scheme.Https,
            Authority("example.com"),
            RequestTarget("/chat"),
            fieldsOf(*fields),
        )

    private fun opened(
        rig: Rig,
        content: MessageContent = MessageContent.None,
        name: String = "t",
    ): Pair<H2Stream, Recorded> {
        val events = Recorded(rig.log, name)
        val open = rig.client.tunnel(connect("sec-websocket-version" to "13"), content, events)
        return assertIs<H2TunnelOpen.Opened>(open).stream to events
    }

    @Test
    fun theConnectProtocolIsUnknownUntilTheServersSettingsAreRead() {
        // §3: the parameter's initial value is 0, but a client MUST NOT use the method before it has the SETTINGS to know.
        val rig = Rig(hello = ByteArray(0))
        assertEquals(H2ConnectProtocol.Unknown, rig.client.connectProtocol())
        assertEquals(H2TunnelOpen.NotYetKnown, rig.client.tunnel(connect(), MessageContent.None, Recorded(rig.log, "t")))
        rig.feed(settings(enable))
        assertEquals(H2ConnectProtocol.Enabled, rig.client.connectProtocol())
    }

    @Test
    fun aServerThatDoesNotSendTheParameterHasNotEnabledTheMethod() {
        val rig = Rig()
        assertEquals(H2ConnectProtocol.Disabled, rig.client.connectProtocol())
        rig.frames()
        assertEquals(H2TunnelOpen.NotEnabled, rig.client.tunnel(connect(), MessageContent.None, Recorded(rig.log, "t")))
        assertTrue(rig.frames().none { it.type == HEADERS }, "nothing is sent for a refused tunnel")
    }

    @Test
    fun aServerThatSendsZeroHasNotEnabledIt() {
        val rig = Rig(hello = settings(0x8 to 0L) + settingsAck)
        assertEquals(H2ConnectProtocol.Disabled, rig.client.connectProtocol())
    }

    @Test
    fun theHeadCarriesProtocolSchemePathAndAuthorityAndLeavesTheStreamOpen() {
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        val (stream, _) = opened(rig, Scripted(emptyList()))
        val frames = rig.frames()
        val head = frames.single { it.type == HEADERS }
        assertEquals(stream.id, head.stream)
        // §4: no END_STREAM: the request is not over, DATA follows.
        assertEquals(END_HEADERS, head.flags)
        assertEquals(
            listOf(
                ":method" to "CONNECT",
                ":protocol" to "websocket",
                ":scheme" to "https",
                ":path" to "/chat",
                ":authority" to "example.com",
                "sec-websocket-version" to "13",
            ),
            rig.blocks.fields(head.payload),
        )
    }

    @Test
    fun a2xxOpensTheTunnelAndDataFlowsBothWaysUntilEachSideFinishes() {
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("ping"))
        val (stream, events) = opened(rig, content)
        val sent = rig.frames()
        // §4: the stream is the tunnel; the client's bytes are DATA, and its finish is END_STREAM.
        val data = sent.filter { it.type == DATA }
        assertEquals("ping", data.first().payload.decodeToString())
        assertTrue(sent.any { it.type == DATA && it.flags and END_STREAM != 0 }, "the content's end is END_STREAM: $sent")
        rig.feed(headers(stream.id, 0, status200))
        rig.feed(data(stream.id, "pong"))
        rig.feed(data(stream.id, "", END_STREAM))
        assertEquals(listOf("t head 200 []", "t piece pong"), rig.log.take(2))
        assertEquals(End.PeerFinished, events.end)
    }

    @Test
    fun aResetEndsBothDirectionsWithTheCodeAndTheEventsEndWeReset() {
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        val (stream, events) = opened(rig, Scripted(emptyList()))
        rig.frames()
        rig.feed(headers(stream.id, 0, status200))
        rig.client.reset(stream, H2Code.InternalError)
        assertEquals(H2Code.InternalError.wire, rig.resetCode(rig.frames(), stream.id))
        assertEquals(H2Code.InternalError.wire, (assertIs<End.WeReset>(events.end).code as H2Code).wire)
    }

    @Test
    fun theServersResetEndsTheTunnelWithItsCode() {
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        val (stream, events) = opened(rig, Scripted(emptyList()))
        rig.frames()
        rig.feed(headers(stream.id, 0, status200))
        rig.feed(frame(RST_STREAM, 0, stream.id, int32(0x8)))
        assertIs<End.PeerReset>(events.end)
    }

    @Test
    fun aNon2xxAnswerIsAnOrdinaryResponseTheCallerReadsAsARefusal() {
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        val (stream, events) = opened(rig, Scripted(emptyList()))
        rig.frames()
        rig.feed(headers(stream.id, END_STREAM, status("404")))
        assertTrue(rig.log.any { it.startsWith("t head 404") }, "${rig.log}")
        assertEquals(End.PeerFinished, events.end)
    }

    @Test
    fun theParameterTakesOnlyZeroOrOne() {
        // §3: values other than 0 and 1 are PROTOCOL_ERROR.
        val rig = Rig(hello = ByteArray(0))
        rig.frames()
        rig.feed(settings(0x8 to 2L))
        assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(rig.frames()))
    }

    @Test
    fun anEndpointMustNotTurnTheParameterOffAfterTurningItOn() {
        // §3: "MUST NOT send ... a value of 0 after previously sending a value of 1".
        val rig = Rig(hello = settings(enable) + settingsAck)
        rig.frames()
        rig.feed(settings(0x8 to 0L))
        assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(rig.frames()))
    }
}
