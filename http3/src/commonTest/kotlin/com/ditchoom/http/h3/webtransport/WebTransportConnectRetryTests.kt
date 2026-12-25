@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.peerStream
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Layer 1: a CONNECT a server resets with `H3_REQUEST_REJECTED` (RFC 9114 §8.1: not processed, safe to send again) is sent
 * again once every session this connection ended has put its end on the wire, up to a cap; any other answer is final.
 */
class WebTransportConnectRetryTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val ok = wireOf(headersOf(":status" to "200"))
    private val rejected = Http3ErrorCode.REQUEST_REJECTED

    private class Rig(
        val client: Http3Connection,
        val rig: WebTransportRig,
        val peers: List<ConnectStreamPeer>,
        val streams: List<FakeStream>,
        private val datagrams: FakeDatagrams,
    ) {
        /** The connection ends: no more peer streams or datagrams. */
        fun end() {
            datagrams.endWith(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError))
            rig.end()
        }

        /** How many CONNECTs reached the peer of CONNECT stream [index]. */
        fun connectsOn(index: Int): Int = peers[index].did.count { it is EndpointDid.Wrote }
    }

    // A client whose server allows one session and whose successive CONNECT streams are scripted, one peer each.
    private suspend fun TestScope.rig(connects: Int): Rig {
        val peers = List(connects) { ConnectStreamPeer() }
        val streams = peers.mapIndexed { i, peer -> FakeStream(i * 4L, peer) }
        val datagrams = FakeDatagrams()
        val (rig, client) = clientRig(bidi = streams, datagrams = datagrams)
        val settings =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                    Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                    Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
                ),
            )
        rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(settings))))
        return Rig(client, rig, peers, streams, datagrams)
    }

    private fun request(path: String) = WebTransportRequest(Authority("h.test"), path)

    @Test
    fun aRejectedConnectWaitsForTheEarlierSessionsEndAndIsSentAgain() =
        recordedTest {
            val r = rig(3)
            r.peers[0].send(ok)
            val first = assertIs<WebTransportConnect.Established<WebTransportSession>>(r.client.connectWebTransport(request("/a")))
            // The first session's close capsule and FIN are held on their way out: it has ended but is still finishing.
            val gate = CompletableDeferred<Unit>()
            r.streams[0].send.writeGate = gate
            val closing = async { first.value.close() }
            runCurrent()
            assertEquals(0, r.rig.sessions.size, "an ended session no longer counts against the limit")
            r.peers[1].resetWith(rejected)
            r.peers[2].send(ok)

            val second = async { r.client.connectWebTransport(request("/b")) }
            runCurrent()
            assertEquals(1, r.connectsOn(1), "the CONNECT went out and the server rejected it")
            assertTrue(!second.isCompleted, "it waits for the first session's end to reach the wire")
            assertEquals(0, r.connectsOn(2))

            gate.complete(Unit)
            runCurrent()
            closing.await()
            val established = assertIs<WebTransportConnect.Established<WebTransportSession>>(second.await())
            assertEquals(1, r.connectsOn(2), "the CONNECT was sent again, once")
            established.value.close()
            r.end()
        }

    @Test
    fun aRejectedConnectWithNoSessionFinishingIsSentAgainAtOnce() =
        recordedTest {
            val r = rig(2)
            r.peers[0].resetWith(rejected)
            r.peers[1].send(ok)

            val connected = assertIs<WebTransportConnect.Established<WebTransportSession>>(r.client.connectWebTransport(request("/a")))
            assertEquals(1, r.connectsOn(0))
            assertEquals(1, r.connectsOn(1))
            connected.value.close()
            r.end()
        }

    @Test
    fun afterTheCapThePeersSessionLimitIsReportedAndNothingMoreIsSent() =
        recordedTest {
            val r = rig(5)
            r.peers.forEach { it.resetWith(rejected) }

            val answer = assertIs<WebTransportConnect.Failed>(r.client.connectWebTransport(request("/a")))
            assertEquals(WebTransportConnectFailure.PeerSessionLimit(attempts = 4), answer.failure)
            assertEquals(listOf(1, 1, 1, 1, 0), r.peers.indices.map { r.connectsOn(it) }, "the first CONNECT and three sends again")
            assertEquals(0, r.rig.sessions.size)
            r.end()
        }

    @Test
    fun aResetWithAnotherCodeIsNotSentAgain() =
        recordedTest {
            val r = rig(2)
            r.peers[0].resetWith(Http3ErrorCode.REQUEST_CANCELLED)
            r.peers[1].send(ok)

            val answer = assertIs<WebTransportConnect.Failed>(r.client.connectWebTransport(request("/a")))
            assertEquals(WebTransportConnectFailure.StreamReset(Http3ErrorCode.REQUEST_CANCELLED), answer.failure)
            assertEquals(0, r.connectsOn(1))
            r.end()
        }

    @Test
    fun aNon2xxAnswerIsNotSentAgain() =
        recordedTest {
            val r = rig(2)
            r.peers[0].send(wireOf(headersOf(":status" to "503")))
            r.peers[1].send(ok)

            val answer = assertIs<WebTransportConnect.Failed>(r.client.connectWebTransport(request("/a")))
            assertEquals(503, assertIs<WebTransportConnectFailure.Rejected>(answer.failure).status.code)
            assertEquals(0, r.connectsOn(1))
            r.end()
        }

    @Test
    fun cancellingTheWaitLeavesNothingCountedAndSendsNothingMore() =
        recordedTest {
            val r = rig(3)
            r.peers[0].send(ok)
            val first = assertIs<WebTransportConnect.Established<WebTransportSession>>(r.client.connectWebTransport(request("/a")))
            val gate = CompletableDeferred<Unit>()
            r.streams[0].send.writeGate = gate
            val closing = async { first.value.close() }
            runCurrent()
            r.peers[1].resetWith(rejected)
            r.peers[2].send(ok)
            val second = async { r.client.connectWebTransport(request("/b")) }
            runCurrent()
            assertTrue(!second.isCompleted)

            second.cancel()
            runCurrent()
            assertEquals(0, r.rig.sessions.size, "the rejected CONNECT's session is not in the table")
            assertEquals(0, r.connectsOn(2), "no CONNECT after the cancellation")

            gate.complete(Unit)
            runCurrent()
            closing.await()
            val third = assertIs<WebTransportConnect.Established<WebTransportSession>>(r.client.connectWebTransport(request("/c")))
            assertEquals(1, r.connectsOn(2), "the limit has room: nothing was counted")
            third.value.close()
            r.end()
        }
}
