package com.ditchoom.testkit.flight

import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertTrue

class PortOwnersTests {
    @Test
    fun aPortHeldByThisProcessIsNamedWithThisProcessesId() {
        DatagramChannel.open().use { held ->
            held.bind(InetSocketAddress(0))
            val port = (held.localAddress as InetSocketAddress).port
            val text = udpPortOwners(setOf(port))
            if ("lsof is not available" in text) return // a machine without lsof says so, and that is the answer
            assertTrue("udp port $port, held by:" in text, text)
            assertTrue("pid ${ProcessHandle.current().pid()}" in text, "the holder is named: $text")
        }
    }
}
