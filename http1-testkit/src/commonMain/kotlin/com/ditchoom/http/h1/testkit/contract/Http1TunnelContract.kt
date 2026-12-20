package com.ditchoom.http.h1.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.ContentFramingMismatch
import com.ditchoom.http.h1.H1Frame
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.H1Violation
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.h1.TrailersNeedChunked
import com.ditchoom.http.h1.UpgradeMismatch
import com.ditchoom.http.h1.testkit.Http1ClientFactory
import com.ditchoom.http.h1.testkit.LoggedEngine
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The byte tunnel an HTTP/1.1 connection opens and then carries no HTTP on (RFC 9110 section 7.8 Upgrade, section 9.3.6 CONNECT):
 * it only opens the tunnel and checks the answer (101 for an Upgrade, 2xx for CONNECT), and knows nothing of what runs inside it.
 *
 * - an accepted Upgrade hands every later byte, and the connection's end, to the machine above;
 * - a refused one is an ordinary exchange and the machine above is never called;
 * - a CONNECT answered 2xx switches, and the bytes after the head are the tunnel's.
 *
 * An engine subclasses it once with a [Http1ClientFactory].
 */
abstract class Http1TunnelContract(
    private val clients: Http1ClientFactory,
) {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = clients.create(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedEngine(client, log))

    private fun get(target: String = "/") = requestHead(Method.Get, target, "Host" to "h")

    @Test
    fun anUpgradeHandsEveryLaterByteToTheMachineAbove() {
        val above = RecordingMachine(log)
        val head = requestHead(Method.Get, "/chat", "Host" to "h", "Connection" to "Upgrade", "Upgrade" to "websocket")
        assertEquals(Begun.Started, client.upgrade(head, RequestContent.None, events, above))
        h.room(Int.MAX_VALUE)
        h.discardOutput()
        h.feed("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\nframe")
        h.feed("more")
        h.lose()
        assertEquals(
            "head 101 [upgrade=websocket][connection=Upgrade] Framing.Switched;" +
                "message();exchange PeerFinished Failure/End/ByPeer/PeerFinished trailers=;" +
                "above opened;message(6672616d656d6f7265);above ended Failure/End/Broke/Lost(why=Other);" +
                "end(Failure/End/Broke/Lost(why=Other));",
            log.transcript(),
        )
    }

    @Test
    fun aRefusedUpgradeIsAnOrdinaryExchangeAndTheMachineAboveIsNeverCalled() {
        val above = RecordingMachine(log)
        client.upgrade(requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket"), RequestContent.None, events, above)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 426 Upgrade Required\r\nContent-Length: 2\r\n\r\nno")
        assertEquals(0, above.opened)
        assertEquals(Begun.Started, client.send(get(), RequestContent.None, events))
    }

    @Test
    fun aConnectTunnelSwitchesOn2xx() {
        val above = RecordingMachine(log)
        client.upgrade(requestHead(Method.Connect, "example.org:443", "Host" to "example.org:443"), RequestContent.None, events, above)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 200 Connection Established\r\n\r\n\u0016\u0003\u0001")
        h.lose()
        assertTrue(log.transcript().contains("above opened;message(160301);"), log.transcript())
    }
}
