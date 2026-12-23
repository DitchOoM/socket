package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A peer knows a connected socket by its port, so a socket whose connection is replaced goes on from the same one. The iOS
 * simulator's Network.framework gives nobody the port they ask for (NwRequestedPortTests), so this is macOS alone.
 */
class NwConnectionReplacedPortTests {
    @Test
    fun aLinkKeepsItsPortOverIpv4() = assertOnePort(aLinkGoesOn(IpFamily.V4))

    @Test
    fun aLinkKeepsItsPortOverIpv6() = assertOnePort(aLinkGoesOn(IpFamily.V6))

    @Test
    fun aSocketKeepsItsPort() = assertOnePort(aSocketGoesOn())

    private fun assertOnePort(ports: List<Int>) = assertEquals(setOf(ports.first()), ports.toSet())
}
