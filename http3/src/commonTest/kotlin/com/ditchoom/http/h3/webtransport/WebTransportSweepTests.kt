@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.peerStream
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Layer 1: whatever ends the app's use of a session (its block returned, threw, or was cancelled, or the session was closed), a
 * stream nobody read is stopped with `WT_SESSION_GONE` once, after the session has ended, so it gives back its bytes and window.
 */
class WebTransportSweepTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val gone = WebTransportWire.WT_SESSION_GONE

    private fun stopped(peer: ConnectStreamPeer) = peer.did.filterIsInstance<EndpointDid.Stopped>()

    private val onceGone = listOf<EndpointDid>(EndpointDid.Stopped(gone))

    // The core's run is what the server's accept and the client's connect both run a session with.
    @Test
    fun aBlockThatThrowsLeavesItsUnreadStreamsStopped() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, unread)))
            val bug = IllegalStateException("the application failed")
            val session =
                open(
                    rig.admitted(0),
                    Runs {
                        it.openStream()
                        throw bug
                    },
                )
            session.end.await()
            assertEquals(onceGone, stopped(unread))
            rig.end()
        }

    @Test
    fun aCancelledSessionLeavesItsUnreadStreamsStopped() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, unread)))
            val session =
                open(
                    rig.admitted(0),
                    Runs {
                        it.openStream()
                        awaitCancellation()
                    },
                )
            session.control.await()
            runCurrent()
            assertEquals(emptyList(), stopped(unread), "the app is still using the session")
            session.end.cancel()
            runCurrent()
            assertEquals(onceGone, stopped(unread))
            rig.end()
        }

    @Test
    fun aCloseThatIsCancelledWhileItWaitsStillLeavesTheUnreadStreamsStopped() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val connectPeer = ConnectStreamPeer().apply { send(wireOf(headersOf(":status" to "200"))) }
            val connect = FakeStream(0, connectPeer)
            val datagrams = FakeDatagrams()
            val (rig, client) = clientRig(bidi = listOf(connect, FakeStream(4, unread)), datagrams = datagrams)
            settingsArrive(rig)
            val established =
                assertIs<WebTransportConnect.Established<WebTransportSession>>(
                    client.connectWebTransport(WebTransportRequest("h.test", "/")),
                )
            val session = established.value
            assertIs<WebTransportStreamOpen.Opened<WebTransportStream>>(session.openStream())
            // The close capsule is held on its way out: the close waits for QUIC to take it.
            val gate = CompletableDeferred<Unit>()
            connect.send.writeGate = gate
            val closing = async { session.close() }
            runCurrent()
            closing.cancel()
            runCurrent()
            assertEquals(onceGone, stopped(unread))
            gate.complete(Unit)
            runCurrent()
            endClient(rig, datagrams)
        }

    @Test
    fun aClientBlockThatThrowsLeavesItsUnreadStreamsStopped() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val connectPeer = ConnectStreamPeer().apply { send(wireOf(headersOf(":status" to "200"))) }
            val datagrams = FakeDatagrams()
            val (rig, client) = clientRig(bidi = listOf(FakeStream(0, connectPeer), FakeStream(4, unread)), datagrams = datagrams)
            settingsArrive(rig)
            val bug = IllegalStateException("the application failed")
            val thrown =
                assertFailsWith<IllegalStateException> {
                    client.connectWebTransport<Unit>(WebTransportRequest("h.test", "/")) {
                        openStream()
                        throw bug
                    }
                }
            assertEquals(bug, thrown)
            assertEquals(onceGone, stopped(unread))
            endClient(rig, datagrams)
        }

    @Test
    fun aClientCallerThatIsCancelledLeavesItsUnreadStreamsStopped() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val connectPeer = ConnectStreamPeer().apply { send(wireOf(headersOf(":status" to "200"))) }
            val datagrams = FakeDatagrams()
            val (rig, client) = clientRig(bidi = listOf(FakeStream(0, connectPeer), FakeStream(4, unread)), datagrams = datagrams)
            settingsArrive(rig)
            val opened = CompletableDeferred<Unit>()
            val caller =
                async {
                    client.connectWebTransport<Unit>(WebTransportRequest("h.test", "/")) {
                        openStream()
                        opened.complete(Unit)
                        awaitCancellation()
                    }
                }
            opened.await()
            runCurrent()
            assertEquals(emptyList(), stopped(unread), "the app is still using the session")
            caller.cancel()
            runCurrent()
            assertEquals(onceGone, stopped(unread))
            endClient(rig, datagrams)
        }

    private fun endClient(
        rig: WebTransportRig,
        datagrams: FakeDatagrams,
    ) {
        datagrams.endWith(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError))
        rig.end()
    }

    private fun settingsArrive(rig: WebTransportRig) {
        val settings =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                    Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                    Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 1L),
                ),
            )
        rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(settings))))
    }
}
