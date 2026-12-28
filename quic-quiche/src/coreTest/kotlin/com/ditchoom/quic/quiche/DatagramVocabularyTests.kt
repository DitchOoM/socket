package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.tuning.UdpBatching
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ditchoom.udp.UdpBatching as EngineBatching

class DatagramVocabularyTests {
    /** A key read back from its version, port and words (a trace, quiche's readers) is the key they were taken from. */
    @Test
    fun aKeyIsReadBackFromItsVersionAndWords() {
        for (key in listOf(PeerKey.v4(443, 0x7F000001L), PeerKey.v6(4433, 0x20010db800000000L, 1L), PeerKey.Unknown)) {
            assertEquals(key, peerKeyOf(key.version, key.port, key.hi, key.lo))
        }
    }

    /** One peer is one key, whichever way its address was written: a dual-stack socket's mapped form is the IPv4 key. */
    @Test
    fun aMappedAddressIsTheIpv4Key() {
        assertEquals(PeerKey.v4(9, 0x7F000001L), peerKeyOf(6, 9, 0L, (0xFFFFL shl 32) or 0x7F000001L))
    }

    @Test
    fun anotherPortKeepsTheAddressAndItsInterface() {
        assertEquals(PeerKey.v6(9, 3L, 5L, 7), PeerKey.v6(443, 3L, 5L, 7).withPort(9))
        assertEquals(PeerKey.v4(9, 5L), PeerKey.v4(443, 5L).withPort(9))
        assertSame(PeerKey.Unknown, PeerKey.Unknown.withPort(9))
    }

    @Test
    fun everyQnetRefusalHasAnEngineRefusal() {
        for (refusal in SocketRefusal.entries) {
            // Total by construction (an exhaustive when); this pins the ones a caller acts on.
            val mapped = refusal.toDatagramRefusal()
            when (refusal) {
                SocketRefusal.EAgain -> assertSame(DatagramRefusal.NotNow.WouldBlock, mapped)
                SocketRefusal.ENetUnreach -> assertSame(DatagramRefusal.LinkRefusal.NetworkGone, mapped)
                SocketRefusal.EHostUnreach -> assertSame(DatagramRefusal.PeerRefusal.Unreachable.Host, mapped)
                SocketRefusal.EConnRefused -> assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, mapped)
                SocketRefusal.EAddrInUse -> assertSame(DatagramRefusal.Address.InUse, mapped)
                SocketRefusal.EUnpinnable -> assertSame(DatagramRefusal.Pin.Unpinnable, mapped)
                SocketRefusal.EMFile -> assertSame(DatagramRefusal.Descriptors.Process, mapped)
                SocketRefusal.ENFile -> assertSame(DatagramRefusal.Descriptors.System, mapped)
                SocketRefusal.EPinRefused -> assertIs<DatagramRefusal.Pin.Refused>(mapped)
                SocketRefusal.Unmapped -> assertSame(DatagramRefusal.LinkRefusal.Broken.Unnamed, mapped)
                else -> Unit
            }
        }
    }

    @Test
    fun aRefusedPinCarriesThePlatformsOwnReason() {
        val pin = NativeSocketRefusal(SocketRefusal.EPinRefused, SocketRefusal.ENetUnreach).toDatagramRefusal()
        assertSame(DatagramRefusal.Pin.NetworkGone, pin)
        assertSame(
            DatagramRefusal.Pin.NotPermitted,
            NativeSocketRefusal(SocketRefusal.EPinRefused, SocketRefusal.EPerm).toDatagramRefusal(),
        )
        val unsaid = NativeSocketRefusal(SocketRefusal.EPinRefused).toDatagramRefusal()
        assertSame(DatagramRefusal.LinkRefusal.Broken.Unnamed, assertIs<DatagramRefusal.Pin.Refused>(unsaid).cause)
        assertSame(DatagramRefusal.Address.InUse, NativeSocketRefusal(SocketRefusal.EAddrInUse).toDatagramRefusal())
    }

    @Test
    fun theBatchingSettingKeepsItsName() {
        for (setting in UdpBatching.entries) assertEquals(setting.name, setting.toEngine().name)
        assertEquals(UdpBatching.entries.size, EngineBatching.entries.size)
        assertTrue(EngineBatching.entries.map { it.name } == UdpBatching.entries.map { it.name })
    }
}
