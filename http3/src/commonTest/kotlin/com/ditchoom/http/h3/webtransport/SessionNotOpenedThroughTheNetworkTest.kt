@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.Url
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Code
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * One case of [SessionNotOpened] each, as a client over HTTP/3 reaches it through the fake connection: the server's CONNECT stream and control stream
 * are scripted, and nothing is mocked above them. Cases that other tests drive are named where: `PeerSessionLimit` and the reset of a CONNECT with
 * `H3_REQUEST_REJECTED` ([WebTransportConnectRetryTests]), `SessionLimitReached` ([WebTransportToldFactsTests]), `ConnectDeadlinePassed` ([WebTransportConnectWaitTests]), `PinsAfterTheHandshake`
 * (`Http3WebTransportFacadeTest`), `NotEnabledLocally` and `PeerDoesNotSupport` (the loopback suite and `Http3WebTransportDatagramNegotiationTests`),
 * `DialCheckNotPossible` and `PlatformFailed` (the browser's fake: `WebTransportSurfaceSmokeTest`, `BrowserSessionEndJsTest`), `NotKnown.Unnamed`
 * (`SessionNotOpenedTest`), and the offer's five (`Http3WebTransportFacadeTest`, over real QUIC).
 */
class SessionNotOpenedThroughTheNetworkTest {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val ok = wireOf(headersOf(":status" to "200"))

    private class Rig(
        val client: Http3Connection,
        val rig: WebTransportRig,
        val peer: ConnectStreamPeer,
        val stream: FakeStream,
        private val datagrams: FakeDatagrams,
    ) {
        fun end() {
            datagrams.endWith(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError))
            rig.end()
        }
    }

    private suspend fun TestScope.rig(
        control: List<Http3Frame> =
            listOf(
                Http3Frame.Settings(
                    listOf(
                        Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                        Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                        Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
                    ),
                ),
            ),
    ): Rig {
        val peer = ConnectStreamPeer()
        val stream = FakeStream(0, peer)
        val datagrams = FakeDatagrams()
        val (rig, client) = clientRig(bidi = listOf(stream), datagrams = datagrams)
        val bytes = control.flatMap { wireOf(it) }
        rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + bytes)))
        runCurrent()
        return Rig(client, rig, peer, stream, datagrams)
    }

    private fun request(
        path: String = "/a",
        protocols: List<String> = emptyList(),
        answerWait: Deadline = Deadline.Within(15.seconds),
    ) = WebTransportRequest(Authority("h.test"), path, protocols, answerWait = answerWait)

    private suspend fun Rig.connect(request: WebTransportRequest = request()): SessionNotOpened =
        client.connectWebTransport(request).why().also { end() }

    @Test
    fun aServerThatAnswersWithAnErrorIsRefusedWithItsStatus() =
        recordedTest {
            val r = rig()
            r.peer.send(wireOf(headersOf(":status" to "404")))
            assertEquals(SessionNotOpened.Refused(com.ditchoom.http.Status(404)), r.connect())
        }

    @Test
    fun aServerThatResetsTheConnectEndsItWithTheResetAndItsCode() =
        recordedTest {
            val r = rig()
            r.peer.resetWith(Http3ErrorCode.REQUEST_CANCELLED)
            val reset = assertIs<End.PeerReset>(assertIs<SessionNotOpened.Ended>(r.connect()).end)
            assertSame(H3Code.RequestCancelled, reset.code)
        }

    @Test
    fun aServerWhoseSettingsLackWebTransportCannotWebTransport() =
        recordedTest {
            val r = rig(control = listOf(Http3Frame.Settings(listOf(Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L)))))
            assertIs<SessionNotOpened.CannotWebTransport.PeerDoesNotSupport>(r.connect())
        }

    @Test
    fun aServerThatSaidGoodbyeTakesNoNewSession() =
        recordedTest {
            val settings =
                Http3Frame.Settings(
                    listOf(
                        Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                        Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                        Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
                    ),
                )
            val r = rig(control = listOf(settings, Http3Frame.GoAway(0)))
            assertSame(SessionNotOpened.CannotWebTransport.ConnectionGoingAway, r.connect())
        }

    @Test
    fun aServerWhoseSettingsNeverComeLeavesTheSessionWithoutSettings() =
        recordedTest {
            val r = rig(control = emptyList())
            val answer = async { r.client.connectWebTransport(request()).why() }
            runCurrent()
            advanceTimeBy(60.seconds)
            runCurrent()
            assertSame(SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed, answer.await())
            r.end()
        }

    @Test
    fun aProtocolThatCannotBeEncodedIsABadSetupAndNothingIsSent() =
        recordedTest {
            val r = rig()
            val why = assertIs<SessionNotOpened.BadSetup.ProtocolUnencodable>(r.connect(request(protocols = listOf("bad\u0007"))))
            assertEquals("bad\u0007", why.name)
        }

    @Test
    fun aServerThatChoseAProtocolThatWasNotOfferedBrokeTheRules() =
        recordedTest {
            val r = rig()
            r.peer.send(wireOf(headersOf(":status" to "200", WebTransportProtocols.PROTOCOL_FIELD to "\"x\"")))
            val why = assertIs<SessionNotOpened.NotKnown.ProtocolMismatch>(r.connect(request(protocols = listOf("a"))))
            assertEquals("x", why.answered)
        }

    @Test
    fun aSessionAskedOfAnOwnerThatEndedHasNoConnectionAndNamesTheOwner() =
        recordedTest {
            val r = rig()
            r.peer.send(ok)
            val onTest = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val holder = ConnectionScope(this, TransportConfig.Default.leaked().withEndWork(onTest))
            val _ = holder.shutdown(Shutdown.Immediate)
            val why =
                holder.connectWebTransport(r.client.webTransportEngine(), Url.Https("https://h.test/held")).fold({
                    error("a session on an ended owner")
                }, { it })
            val none = assertIs<SessionNotOpened.NoConnection>(why)
            assertIs<ScopeEnd>(assertIs<com.ditchoom.transport.ScopeEnded>(none.why).by)
            r.end()
        }
}
