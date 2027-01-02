@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

/** A zone names one interface: one no interface has is an address this host does not hold, and never the address without its zone. */
class ZonedBindTests {
    // A global address too: without its zone it could be bound, where the host has it.
    private val nowhere = listOf("fe80::1%nosuch0", "::1%nosuch0").map { IpAddress(it) }

    @Test
    fun aLinkIsNotOpenedOnAZoneOfNoInterface() =
        runTest {
            for (address in nowhere) {
                connectionScope {
                    val refused = openDatagramLink(BindTo.at(address, LocalPort.Ephemeral)).fold({ fail("opened on $address") }, { it })
                    assertSame(DatagramRefusal.Address.Unavailable, assertIs<LinkNotOpened>(refused).refusal, "$address")
                }
            }
        }

    @Test
    fun aSocketIsNotBoundOnAZoneOfNoInterface() =
        runTest {
            for (address in nowhere) {
                val refused = assertFailsWith<UdpBindException> { UdpSocket.bind(BindTo.at(address, LocalPort.Ephemeral)).close() }
                assertIs<UdpBindError.LocalAddressUnavailable>(refused.error, "$address")
            }
        }

    @Test
    fun aResolvedLiteralKeepsItsZone() =
        runTest {
            val byIndex = IpAddress("fe80::1%1")
            assertEquals(byIndex, resolved(Host.Literal(byIndex), Port(443)).ip)
            // No index to put in its place: whoever reads the answer sees the name.
            assertEquals(nowhere.first(), resolved(Host.Literal(nowhere.first()), Port(443)).ip)
        }
}
