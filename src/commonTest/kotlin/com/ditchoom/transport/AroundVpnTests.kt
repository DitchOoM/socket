package com.ditchoom.transport

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureKind
import com.ditchoom.sansio.EngineApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/**
 * Whether a socket may go around a VPN is one table, and the only way to a binding: what a protocol has as its own default holds until the app says
 * otherwise, for all its connections or for the one it gives another config.
 */
@OptIn(EngineApi::class, InternalSocketApi::class)
class AroundVpnTests {
    private val pin = NetworkPin.Interface(4)

    @Test
    fun onlyAVpnOrANetworkThatMayBeOneIsNotGoneAround() {
        for (default in DefaultIs.entries) {
            val never = AroundVpn.Never.beside(default)
            when (default) {
                DefaultIs.ThisNetwork, DefaultIs.NoVpn -> assertEquals(pin, bound(never), "$default")
                DefaultIs.Vpn, DefaultIs.Untold -> assertEquals(NetworkRefusal.BesideVpn, assertIs<BesideDefault.No>(never, "$default").why)
            }
            assertEquals(pin, bound(AroundVpn.Allowed.beside(default)), "$default")
        }
    }

    private fun bound(answer: BesideDefault): NetworkPin = assertIs<NetworkBinding.To>(assertIs<BesideDefault.May>(answer).on(pin)).pin

    /** It may work once the VPN is off, as a dial does once there is a network. */
    @Test
    fun aDialThatWouldGoAroundAVpnIsOfTheOfflineKind() {
        val failure = TransportFailure.Connect.NoAllowedNetwork(Dialed.Target(Dial("192.0.2.1", 443)), NetworkRefusal.BesideVpn)
        assertEquals(FailureKind.offline, failure.kind)
    }

    @Test
    fun aProtocolsDefaultHoldsUntilTheAppSaysSo() {
        val plain = TransportConfig.Default
        val choices = listOf(AroundVpn.Never, AroundVpn.Allowed)
        for (own in choices) {
            assertEquals(own, plain.aroundVpnOr(own), "nothing was said")
            for (said in choices) assertEquals(said, plain.withAroundVpn(said).aroundVpnOr(own))
        }
        // One connection's config is another value, and leaves the client's as it was.
        val one = plain.withAroundVpn(AroundVpn.Allowed)
        assertEquals(AroundVpn.Never, plain.aroundVpnOr(AroundVpn.Never))
        assertEquals(AroundVpn.Never, one.withAroundVpn(AroundVpn.Never).aroundVpnOr(AroundVpn.Allowed))
        assertEquals(one, plain.withAroundVpn(AroundVpn.Allowed))
        assertNotEquals(plain, one)
        // Said is not the same as not said: another protocol may have another default.
        assertNotEquals(plain, plain.withAroundVpn(AroundVpn.Never))
        assertEquals(one.hashCode(), plain.withAroundVpn(AroundVpn.Allowed).hashCode())
    }
}
