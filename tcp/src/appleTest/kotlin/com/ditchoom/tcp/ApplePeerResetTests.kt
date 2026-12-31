@file:OptIn(ExperimentalForeignApi::class, InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.sansio.AllLayers
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityPlain
import com.ditchoom.tcp.nwhelpers.nw_helper_create_listener
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.tcp.nwhelpers.nw_helper_listen_port_probe
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_port
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_set_new_connection_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_listener_start
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotAccepted
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSNumber
import platform.Network.nw_connection_t
import platform.Network.nw_listener_t
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * What a Network.framework listener promises of a peer that resets before anything collects ([PeerResetBeforeAcceptTests] elsewhere).
 *
 * Network.framework accepts by itself. A peer whose reset is there before that accept is dropped by the system: no connection, no state, no
 * error reaches the listener, so there is nobody to tell of (macOS 27, 300 peers each that reset right after `connect`: 80 of the plain ones
 * and 164 of the TLS ones never arrived). One that did arrive is never lost without a word: these tests reset the peer from the listener's
 * own new-connection callback, before the connection is started.
 */
class ApplePeerResetTests {
    private val events = ServerEvents()
    private val transport = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)

    /** A peer that writes [bytes] connects to [listener], and has reset when [arrived] gets its connection. */
    private suspend fun resetAsItArrives(
        listener: nw_listener_t,
        bytes: ByteArray,
        arrived: (nw_connection_t) -> Unit,
        told: suspend () -> Unit,
    ) {
        val peer = CompletableDeferred<RawTcpPeer>()
        val ready = CompletableDeferred<Unit>()
        nw_helper_listener_set_new_connection_handler(listener) { conn ->
            runBlocking { peer.await().reset() }
            arrived(conn)
        }
        nw_helper_listener_set_state_handler(listener) { state, _, _, _, _ -> if (state == LISTENING) ready.complete(Unit) }
        nw_helper_listener_start(listener)
        try {
            withTimeout(10.seconds) { ready.await() }
            val connected = connectRawTcpPeer(nw_helper_listener_port(listener).toInt())
            if (bytes.isNotEmpty()) connected.write(bytes)
            peer.complete(connected)
            told()
        } finally {
            nw_helper_listener_cancel(listener)
        }
    }

    @Test
    fun aPlainPeerIsHandedOverWithItsBytesThenItsReset() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val config = TcpConfig.server(transport)
            val waiting = Channel<NWSocketWrapper>(Channel.UNLIMITED)
            val arrivals = ApplePlainArrivals(config, NwStateTrace("reset peer")) { 0 }
            val listener = assertNotNull(nw_helper_create_listener(0, config.options.keepAlive, "127.0.0.1", 0))
            resetAsItArrives(listener, ByteArray(PAYLOAD) { it.toByte() }, { arrivals.accept(it, waiting) }) {
                val socket = withTimeout(10.seconds) { waiting.receive() }
                val bytes = ArrayList<Byte>()
                var end: Any? = null
                while (end == null) {
                    socket
                        .read(Deadline.Within(5.seconds)) { copy() }
                        .fold({ chunk -> while (chunk.remaining() > 0) bytes += chunk.readByte() }, { end = it })
                }
                assertEquals(List(PAYLOAD) { it.toByte() }, bytes, "the bytes the peer wrote before it reset")
                assertIs<End.PeerReset>(end)
                socket.close()
            }
        }

    @Test
    fun aTlsPeerIsToldAsARefusedHandshake() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val config = TcpConfig.server(transport, testServerTls())
            val tls = AppleServerTls.of(testServerTls(), config.clocks.monotonic, config.connectTimeout)
            val handshakes = AppleServerHandshakes(config) { 0 }
            val waiting = Channel<NWSocketWrapper>(Channel.UNLIMITED)
            val listener = assertNotNull(tls.createListener(0, config.options, "127.0.0.1", 0))
            resetAsItArrives(listener, ByteArray(0), { handshakes.accept(it, tls, waiting) }) {
                val failure = assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure
                assertIs<TransportFailure.Tls>(failure)
                assertEquals(true, waiting.isEmpty, "a refused handshake is handed to nobody")
            }
        }

    /**
     * A connection that fails before it was ever ready. No reset peer makes one here (Network.framework calls each ready first), so one that
     * nobody answers stands in for it.
     */
    @Test
    fun aConnectionThatFailsBeforeItIsReadyIsToldAsAFailedAccept() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val nobodyListens = memScoped { nw_helper_listen_port_probe(0, 0, "127.0.0.1", alloc<IntVar>().ptr, alloc<IntVar>().ptr) }
            val conn =
                nw_helper_create_tcp_connection(
                    host = "127.0.0.1",
                    port = nobodyListens.toUShort(),
                    server_name = "127.0.0.1",
                    security = ConnectionSecurityPlain,
                    anchor_certificates = null,
                    system_too = false,
                    keeps_sessions = false,
                    timeout_seconds = 0,
                    keep_alive = NSNumber(bool = false),
                    alpn = null,
                    identity = null,
                    min_minor = 2,
                    required_interface_type = 0,
                    judge = { _, _, _, _ -> },
                )
            val waiting = Channel<NWSocketWrapper>(Channel.UNLIMITED)
            ApplePlainArrivals(TcpConfig.server(transport), NwStateTrace("dead arrival")) { 0 }.accept(conn, waiting)
            assertIs<NotAccepted>(events.next<AcceptFailed>().failure)
            assertEquals(true, waiting.isEmpty, "a connection that failed is handed to nobody")
        }

    private companion object {
        const val LISTENING = 2
        const val PAYLOAD = 40
    }
}
