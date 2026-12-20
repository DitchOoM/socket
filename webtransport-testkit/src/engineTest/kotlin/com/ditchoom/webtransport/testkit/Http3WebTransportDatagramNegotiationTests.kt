@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.webtransport.testkit

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.webtransport.WebTransportFailure
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Whether a WebTransport session carries datagrams, over the real HTTP/3 engine on quiche. A session exists only on a connection whose
 * peer carries them (RFC 9221 section 3, RFC 9297 section 2.1.1, and the WebTransport setting), so the two answers are a session
 * whose `datagrams` is negotiated, and a dial to a peer that does not carry them that is refused before any session.
 */
class Http3WebTransportDatagramNegotiationTests {
    private val rigs = ArrayList<Http3WebTransportRig>()

    private fun rig() = Http3WebTransportRig().also { rigs += it }

    @Test
    fun bothEndsOfASessionAreNegotiatedWithRoomToSend() =
        runTest {
            val sessions = rig().sessions()
            for (session in listOf(sessions.client, sessions.server)) {
                val answer = session.datagrams
                assertIs<DatagramNegotiation.Negotiated>(answer)
                assertTrue(answer.negotiated().maxPayload.inWholeBytes > 0, "a negotiated session has room for a datagram")
            }
        }

    @Test
    fun aPeerThatCarriesNoDatagramsIsRefusedBeforeAnySession() =
        runTest {
            assertEquals(WebTransportFailure.PeerDoesNotSupport, rig().plainServerDial())
        }

    @AfterTest
    fun closeSessions() {
        recordedBlocking { for (rig in rigs.toList()) rig.close() }
        rigs.clear()
    }
}
