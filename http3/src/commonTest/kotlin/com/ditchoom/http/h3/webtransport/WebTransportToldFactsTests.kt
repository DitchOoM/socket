@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.ToldFacts
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.peerStream
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where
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
import kotlin.test.assertSame

/** The facts a client and a server of WebTransport tell their observer, each made by the real code path that owns it. */
class WebTransportToldFactsTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private class Client(
        val connection: Http3Connection,
        val rig: WebTransportRig,
        val peers: List<ConnectStreamPeer>,
        val streams: List<FakeStream>,
        private val datagrams: FakeDatagrams,
    ) {
        fun end() {
            datagrams.endWith(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError))
            rig.end()
        }
    }

    // A client whose server allows one session and whose successive CONNECT streams are scripted, one peer each.
    private suspend fun TestScope.client(
        told: ToldFacts,
        connects: Int,
        settings: List<Http3Setting> =
            listOf(
                Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
            ),
    ): Client {
        val peers = List(connects) { ConnectStreamPeer() }
        val streams = peers.mapIndexed { i, peer -> FakeStream(i * 4L, peer) }
        val datagrams = FakeDatagrams()
        val (rig, connection) = clientRig(config = told.config, bidi = streams, datagrams = datagrams)
        rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(Http3Frame.Settings(settings)))))
        return Client(connection, rig, peers, streams, datagrams)
    }

    private val ok = wireOf(headersOf(":status" to "200"))

    private fun request(path: String) = WebTransportRequest(Authority("h.test"), path)

    @Test
    fun aClientTellsItsSessionOpenedAtInfoWithItsRole() =
        recordedTest {
            val told = ToldFacts()
            val c = client(told, 1)
            c.peers[0].send(ok)
            val session = assertIs<WebTransportConnect.Established<WebTransportSession>>(c.connection.connectWebTransport(request("/a")))
            val opened = told.next<SessionOpened>()
            assertEquals(H3Role.Client, opened.role)
            assertEquals(Level.Info, opened.level)
            session.value.close()
            c.end()
        }

    @Test
    fun aConnectOverThePeersLimitIsToldAsNotSentAtWarning() =
        recordedTest {
            val told = ToldFacts()
            val c = client(told, 2)
            c.peers[0].send(ok)
            val first = assertIs<WebTransportConnect.Established<WebTransportSession>>(c.connection.connectWebTransport(request("/a")))
            assertIs<WebTransportConnect.Refused>(c.connection.connectWebTransport(request("/b")))
            val fact = told.next<SessionNotSent>()
            assertIs<WebTransportRefusal.SessionLimit>(fact.refusal)
            assertEquals(Level.Warning, fact.level)
            first.value.close()
            c.end()
        }

    @Test
    fun aConnectTheServerAnsweredWithAnErrorIsToldAsRejectedAtItsStream() =
        recordedTest {
            val told = ToldFacts()
            val c = client(told, 1)
            c.peers[0].send(wireOf(headersOf(":status" to "404")))
            assertIs<WebTransportConnect.Failed>(c.connection.connectWebTransport(request("/a")))
            val fact = told.next<SessionRejected>()
            assertIs<WebTransportConnectFailure.Rejected>(fact.failure)
            assertIs<Where.Stream>(fact.at)
            assertEquals(Level.Warning, fact.level)
            c.end()
        }

    @Test
    fun aConnectSentAgainAfterEarlierSessionsEndToldItWaitedForThem() =
        recordedTest {
            val told = ToldFacts()
            val c = client(told, 3)
            c.peers[0].send(ok)
            val first = assertIs<WebTransportConnect.Established<WebTransportSession>>(c.connection.connectWebTransport(request("/a")))
            val gate = CompletableDeferred<Unit>()
            c.streams[0].send.writeGate = gate
            val closing = async { first.value.close() }
            runCurrent()
            c.peers[1].resetWith(Http3ErrorCode.REQUEST_REJECTED)
            c.peers[2].send(ok)
            val second = async { c.connection.connectWebTransport(request("/b")) }
            runCurrent()
            val waiting = told.first { it is Waiting && it.waitingFor == WaitingFor.EarlierSessionsEnding } as Waiting
            gate.complete(Unit)
            runCurrent()
            closing.await()
            assertIs<WebTransportConnect.Established<WebTransportSession>>(second.await()).value.close()
            c.end()
        }

    @Test
    fun aServerTellsAConnectOverItsLimitRefusedByUs() =
        recordedTest {
            val told = ToldFacts()
            val table = testSessions(config = told.config)
            val config = told.config
            val first = ConnectStreamPeer()
            assertIs<SessionAdmit.Admitted>(table.admitConnect(H3Stream.both(FakeStream(0, first), FixtureBuffers, config)))
            assertSame(
                SessionAdmit.OverLimit,
                table.admitConnect(H3Stream.both(FakeStream(4, ConnectStreamPeer()), FixtureBuffers, config)),
            )
            val fact = told.next<SessionRefusedByUs>()
            assertEquals(WebTransportServerRefusal.OverSessionLimit(1u), fact.why)
            assertEquals(Level.Warning, fact.level)
            assertIs<Where.Stream>(fact.at)
        }
}
