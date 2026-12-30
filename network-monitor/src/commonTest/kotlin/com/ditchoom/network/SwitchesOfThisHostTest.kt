package com.ditchoom.network

import kotlin.test.Test
import kotlin.test.assertEquals

/** What an interface is made of says whether it leads off this host, by the entries of `/sys/class/net/<iface>/`. */
class SwitchesOfThisHostTest {
    private val host =
        mapOf(
            "eth0" to listOf("address", "device", "type"),
            "docker0" to listOf("address", "bridge", "brif", "lower_veth1a", "type"),
            "veth1a" to listOf("address", "master", "type"),
            "br0" to listOf("bridge", "lower_eth0", "lower_veth1a"),
            "bond0" to listOf("bonding", "lower_eth0"),
            "bond0.7" to listOf("lower_bond0"),
            "virbr0" to listOf("address", "bridge", "brif"),
            "a" to listOf("lower_b"),
            "b" to listOf("lower_a"),
        )

    private fun leadsOff(iface: String) = leadsOffThisHost(iface, { host[it].orEmpty() })

    @Test
    fun aDeviceAndWhatIsBuiltOnOneLeadOffTheHostAndABridgeOfContainersDoesNot() {
        assertEquals(
            mapOf(
                "eth0" to true,
                "br0" to true,
                "bond0" to true,
                "bond0.7" to true,
                "docker0" to false,
                "veth1a" to false,
                "virbr0" to false,
            ),
            listOf("eth0", "br0", "bond0", "bond0.7", "docker0", "veth1a", "virbr0").associateWith(::leadsOff),
        )
    }

    @Test
    fun whatTheSystemDoesNotTellIsNotTakenForTheHostsOwn() {
        assertEquals(true, leadsOff("en0"))
        assertEquals(true, leadsOff("a"), "a circle ends")
    }
}
