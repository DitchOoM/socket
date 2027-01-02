package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Darwin's loopback has `fe80::1`: a socket sends to it over the interface its zone names, and reads the interface of what comes back. */
@OptIn(ExperimentalDatagramApi::class)
class AppleLinkLocalTests {
    @Test
    fun aDatagramReachesALinkLocalAddressAndItsSourceNamesTheInterface() =
        runBlocking {
            val here = IpAddress("fe80::1%lo0")
            val indexed = here.withIndexedZone()
            val server = UdpSocket.bind(BindTo.at(here, LocalPort.Ephemeral))
            val client = UdpSocket.bind(BindTo.at(here, LocalPort.Ephemeral))
            try {
                assertEquals(indexed, server.localAddress.ip, "the bound address lost its interface")
                val payload = BufferFactory.Default.allocate(1.bytes).apply { writeByte(7) }
                payload.resetForRead()
                client.send(resolved(Host.Literal(here), server.localAddress.port), payload)
                assertEquals(client.localAddress, assertIs<CopiedReceive.Received>(server.receiveCopied()).datagram.peer)
            } finally {
                client.close()
                server.close()
            }
        }
}
