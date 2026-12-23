package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.tuning.UdpBatching
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ditchoom.udp.UdpBatching as EngineBatching

class DatagramVocabularyTests {
    @Test
    fun aPathKeyRoundTripsThroughThePeerKey() {
        for (key in listOf(
            PathKey(family = 4, port = 443, hi = 0L, lo = 0x7F000001L),
            PathKey(family = 6, port = 4433, hi = 0x20010db800000000L, lo = 1L),
            PathKey(family = 0, port = 0, hi = 0L, lo = 0L),
        )) {
            assertEquals(key, key.toPeerKey().toPathKey())
        }
    }

    @Test
    fun theFamilyAndBitsSurviveTheMapping() {
        val v4 = PathKey(family = 4, port = 9, hi = 0L, lo = 5L).toPeerKey()
        assertEquals(PeerFamily.V4, v4.family)
        assertEquals(PeerKey.v4(9, 5L), v4)
        assertEquals(PeerKey.v6(9, 3L, 5L), PathKey(family = 6, port = 9, hi = 3L, lo = 5L).toPeerKey())
        assertSame(PeerKey.Unknown, PathKey(family = 0, port = 0, hi = 0L, lo = 0L).toPeerKey())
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
