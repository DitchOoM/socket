@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NetworkBindingTests {
    private fun bound(
        id: NetworkId,
        platform: BindingPlatform,
    ): NetworkPin = assertIs<Bindable.To>(id.pinOn(platform)).pin

    private fun refused(
        id: NetworkId,
        platform: BindingPlatform,
    ): BindingRefusal = assertIs<Bindable.Not>(id.pinOn(platform)).reason

    @Test
    fun aLinkIsAnInterfaceOnPosixAndOfItsKindOnApple() {
        val link = NetworkId.Link(NetworkKind.Wifi, 7)
        assertEquals(NetworkPin.Interface(7), bound(link, BindingPlatform.Posix))
        assertEquals(NetworkPin.Kind(InterfaceKind.Wifi), bound(link, BindingPlatform.Apple))
        assertEquals(NetworkPin.Interface(7), bound(NetworkId.Link(NetworkKind.Vpn(), 7), BindingPlatform.Apple))
    }

    @Test
    fun aLinkIsTheHandleOnAndroid() {
        val handle = 0x7_0000_0001L
        assertEquals(NetworkPin.Handle(handle), bound(NetworkId.Link(NetworkKind.Cellular, handle), BindingPlatform.Android))
    }

    @Test
    fun anIndexOutsideIntIsRefusedNotTruncated() {
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Wifi, 0x1_0000_0001L), BindingPlatform.Posix))
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Vpn(), 0), BindingPlatform.Apple))
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Wifi, -5), BindingPlatform.Posix))
    }

    @Test
    fun aKindOnlyIdentityBindsByKindOnApple() {
        assertEquals(NetworkPin.Kind(InterfaceKind.Cellular), bound(NetworkId.KindOnly(NetworkKind.Cellular), BindingPlatform.Apple))
        assertEquals(NetworkPin.Kind(InterfaceKind.Wired), bound(NetworkId.KindOnly(NetworkKind.Ethernet), BindingPlatform.Apple))
        assertEquals(BindingRefusal.KindNotBindable, refused(NetworkId.KindOnly(NetworkKind.Vpn()), BindingPlatform.Apple))
    }

    @Test
    fun aKindOnlyIdentityCannotPinElsewhere() {
        for (platform in listOf(BindingPlatform.Android, BindingPlatform.Posix)) {
            assertEquals(BindingRefusal.KindOnlyCannotPin, refused(NetworkId.KindOnly(NetworkKind.Wifi), platform))
        }
    }

    @Test
    fun anUnidentifiedNetworkNeverBinds() {
        for (platform in listOf(BindingPlatform.Android, BindingPlatform.Apple, BindingPlatform.Posix)) {
            assertEquals(BindingRefusal.Unidentified, refused(NetworkId.Unidentified, platform))
        }
    }

    @Test
    fun aPlatformThatPinsNothingRefusesEveryIdentity() {
        for (id in listOf(NetworkId.Unidentified, NetworkId.KindOnly(NetworkKind.Wifi), NetworkId.Link(NetworkKind.Wifi, 3))) {
            assertEquals(BindingRefusal.PlatformCannotPin, refused(id, BindingPlatform.None))
        }
    }

    @Test
    fun pinsCompareByValue() {
        assertEquals(NetworkPin.Interface(2), NetworkPin.Interface(2))
        assertTrue(NetworkPin.Interface(2) != NetworkPin.Interface(3))
        assertEquals(NetworkPin.Handle(9).hashCode(), NetworkPin.Handle(9).hashCode())
    }
}
