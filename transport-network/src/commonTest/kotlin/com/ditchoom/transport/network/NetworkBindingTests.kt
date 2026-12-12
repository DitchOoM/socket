@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.transport.BindingPlatform
import com.ditchoom.transport.InterfaceKind
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NetworkBindingTests {
    private fun bound(
        id: NetworkId,
        platform: BindingPlatform,
    ): NetworkBinding = assertIs<Bindable.To>(id.bindingOn(platform)).binding

    private fun refused(
        id: NetworkId,
        platform: BindingPlatform,
    ): BindingRefusal = assertIs<Bindable.Not>(id.bindingOn(platform)).reason

    @Test
    fun aLinkIsAnInterfaceOnPosixAndApple() {
        val link = NetworkId.Link(NetworkKind.Wifi, 7)
        assertEquals(NetworkBinding.Interface(7), bound(link, BindingPlatform.Posix))
        assertEquals(NetworkBinding.Interface(7), bound(link, BindingPlatform.Apple))
    }

    @Test
    fun aLinkIsTheHandleOnAndroid() {
        val handle = 0x7_0000_0001L
        assertEquals(NetworkBinding.Handle(handle), bound(NetworkId.Link(NetworkKind.Cellular, handle), BindingPlatform.Android))
    }

    @Test
    fun anIndexOutsideIntIsRefusedNotTruncated() {
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Wifi, 0x1_0000_0001L), BindingPlatform.Posix))
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Wifi, 0), BindingPlatform.Apple))
        assertEquals(BindingRefusal.HandleOutOfRange, refused(NetworkId.Link(NetworkKind.Wifi, -5), BindingPlatform.Posix))
    }

    @Test
    fun aKindOnlyIdentityBindsByKindOnApple() {
        assertEquals(NetworkBinding.Kind(InterfaceKind.Cellular), bound(NetworkId.KindOnly(NetworkKind.Cellular), BindingPlatform.Apple))
        assertEquals(NetworkBinding.Kind(InterfaceKind.Wired), bound(NetworkId.KindOnly(NetworkKind.Ethernet), BindingPlatform.Apple))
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
    fun bindingsCompareByValue() {
        assertEquals(NetworkBinding.Interface(2), NetworkBinding.Interface(2))
        assertTrue(NetworkBinding.Interface(2) != NetworkBinding.Interface(3))
        assertEquals(NetworkBinding.Handle(9).hashCode(), NetworkBinding.Handle(9).hashCode())
    }
}
