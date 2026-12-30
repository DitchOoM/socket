package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which dials stay on this host, and so are on no network that a choice could refuse. */
@OptIn(InternalSocketApi::class)
class ThisHostTests {
    private val wifi = AllowedNetworks.only(InterfaceKind.Wifi)

    private fun toward(host: String) = wifi.toward(Dialed.Target(Dial(host, 443)))

    @Test
    fun aLoopbackAddressIsThisHost() {
        for (host in listOf("127.0.0.1", "::1", "::ffff:127.0.0.1", "localhost")) assertEquals(AllowedNetworks.All, toward(host), host)
    }

    @Test
    fun anAddressThatLeavesThisHostToBeTranslatedIsHeldToTheChoice() {
        for (host in listOf("64:ff9b::7f00:1", "2002:7f00:1::")) assertEquals(wifi, toward(host), host)
    }
}
