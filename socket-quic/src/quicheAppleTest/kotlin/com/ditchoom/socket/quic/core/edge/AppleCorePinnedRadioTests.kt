@file:OptIn(com.ditchoom.buffer.flow.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NwInterface
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.PinnedRadioUnavailableException
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.core.conn.MoveAsk
import com.ditchoom.socket.quic.core.conn.MoveRefusal
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.nwInterface
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import com.ditchoom.socket.udp.NwRequiredInterface
import com.ditchoom.socket.udp.UdpConnectException
import com.ditchoom.socket.udp.UdpSocket
import com.ditchoom.socket.udp.connect
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A core connection pinned to a radio on Apple: its first Network.framework connection is required to use that radio's
 * interface type, and rides it, or fails at once and typed where the host has none. A Mac usually has Wi-Fi and never
 * cellular, so each case finds out first and says so when it cannot run.
 */
class AppleCorePinnedRadioTests {
    private val pinnedOptions = { radio: NetworkKind.Radio -> coreTestOptions.copy(migration = MigrationPolicy.Pinned(radio)) }

    @Test
    fun eachRadioRequiresItsOwnInterfaceType() =
        recordedBlocking {
            val source = assertIs<RadioSource.Pinnable>(radioSourceOfThisRuntime)
            assertEquals(setOf<NetworkKind.Radio>(NetworkKind.Wifi, NetworkKind.Cellular), source.radios)
            for ((radio, required) in listOf(NetworkKind.Wifi to NwInterface.Wifi, NetworkKind.Cellular to NwInterface.Cellular)) {
                val taken = assertIs<RadioAnswer.Attached>(source.open(radio).answer(1.seconds))
                assertEquals(NetworkId.KindOnly(radio), taken.pin.id)
                assertSame(required, taken.pin.nwInterface())
            }
        }

    @Test
    fun aConnectPinnedToAnAbsentRadioFailsTypedAtOnce() =
        recordedBlocking {
            if (addressOn(NwRequiredInterface.Cellular) != null) {
                println("SKIPPED-VACUOUS: this host has a cellular interface, so a cellular pin is satisfiable here")
                return@recordedBlocking
            }
            val start = TimeSource.Monotonic.markNow()
            val failure =
                assertFailsWith<PinnedRadioUnavailableException> {
                    connectCore(443, host = DOC_PEER, options = pinnedOptions(NetworkKind.Cellular))
                }
            val elapsed = start.elapsedNow()
            assertEquals(NetworkKind.Cellular, failure.radio)
            assertIs<PinnedRadioUnavailable.NoPath>(failure.reason)
            assertTrue(elapsed < 2.seconds, "an absent radio must fail the connect at once, took $elapsed")
        }

    @Test
    fun aConnectPinnedToWifiCarriesAStreamAndRefusesToMove() =
        recordedBlocking {
            // Loopback is never a Wi-Fi interface, so the server is dialled at this host's own Wi-Fi address.
            val wifiAddress =
                addressOn(NwRequiredInterface.Wifi) ?: run {
                    println("SKIPPED-VACUOUS: this host has no Wi-Fi interface with a route")
                    return@recordedBlocking
                }
            withCoreEchoServer(bind = PathKey(4, 0, 0L, 0L)) { server ->
                val client = connectCore(server.port, host = wifiAddress, options = pinnedOptions(NetworkKind.Wifi))
                try {
                    val carried = client.parts.carried.read()
                    assertSame(NwInterface.Wifi, assertIs<SocketPin.Network>(carried.pin).nwInterface())
                    val payload = Random(5).nextBytes(16 * 1024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    val asked = client.parts.migrate(PathKey(4, 0, 0L, 0L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                    assertSame(MoveRefusal.Pinned, assertIs<MoveAsk.Refused>(asked).why)
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** The address this host sends from on an interface of [kind], or `null` when it has none. */
    private suspend fun addressOn(kind: NwRequiredInterface): String? {
        val probe =
            try {
                UdpSocket.connect(DOC_PEER, 9, null, 0, 1500, BufferFactory.deterministic(), kind)
            } catch (e: UdpConnectException) {
                return null
            }
        try {
            return probe.localAddress.orNull()?.host ?: throw AssertionError("a ready connection reported no local address")
        } finally {
            probe.close()
        }
    }

    private companion object {
        /** RFC 5737 TEST-NET-1: a connected UDP socket sends nothing, so it is never contacted. */
        const val DOC_PEER = "192.0.2.1"
    }
}
