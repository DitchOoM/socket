@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Url
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.InternalIoApi
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.StreamWrite
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** What the owner of a session on somebody else's connection reports of it, where the session's end is made by hand. */
class WebTransportHeldSessionTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    /** The ask to wind down could not be written, so the session was given up and the peer never asked: that is no clean end, and the report says why. */
    @Test
    fun aSessionGivenUpBecauseItsCapsuleCouldNotBeWrittenIsNoCleanEnd() =
        recordedTest {
            assertIs<DeadlinePassed>(failedBecauseOf(Gone.DeadlinePassed(bytesTaken = 0)))
            assertIs<Busy>(failedBecauseOf(NotNow.SenderBusy))
        }

    /** A graceful end of a held session's owner while the CONNECT stream refuses writes with [refusal]: why the report says it is unfinished. */
    private suspend fun TestScope.failedBecauseOf(refusal: StreamWrite.NotWritten): Failure {
        val peer = ConnectStreamPeer()
        val stream = FakeStream(0, peer)
        val datagrams = FakeDatagrams()
        val (rig, client) = clientRig(bidi = listOf(stream), datagrams = datagrams)
        val settings =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                    Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                    Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
                ),
            )
        rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(settings))))
        peer.send(wireOf(headersOf(":status" to "200")))
        val onTest = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val holder = ConnectionScope(this, TransportConfig.Default.leaked().withEndWork(onTest))
        holder.connectWebTransport(client.webTransportEngine(), Url.Https("https://h.test/held")).fold({ }, { error("$it") })
        stream.send.refuseWith = refusal
        val left = assertIs<ShutdownReport.Incomplete>(holder.shutdown(Shutdown.Graceful(5.seconds))).unfinished.single()
        assertIs<WebTransportSessionCut>(left).let { }
        datagrams.endWith(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError))
        rig.end()
        return assertIs<UnfinishedWhy.CloseFailed>(left.why).failure
    }
}
