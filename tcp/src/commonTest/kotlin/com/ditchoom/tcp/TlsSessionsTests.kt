package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.TlsConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class TlsSessionsTests {
    private val released = ArrayList<Int>()
    private val sessions = TlsSessions<Int> { released += it }

    private fun peer(
        host: String = "a.test",
        port: Int = 443,
        config: TlsConfig = TlsConfig.Default,
    ) = TlsPeer.of(Host(host), Port(port), config)

    private fun taken(peer: TlsPeer): List<Int> = buildList { sessions.take(peer) { add(it) } }

    @Test
    fun aSessionIsTakenOnceNewestFirst() {
        sessions.keep(peer(), 1)
        sessions.keep(peer(), 2)
        assertEquals(listOf(2, 1), taken(peer()) + taken(peer()) + taken(peer()))
        assertEquals(emptyList(), released, "a taken session is its taker's to free")
    }

    @Test
    fun onlyTheSameHostAndPortFindIt() {
        sessions.keep(peer(), 1)
        assertEquals(emptyList(), taken(peer(host = "b.test")) + taken(peer(port = 444)))
        assertEquals(listOf(1), taken(peer()))
    }

    @Test
    fun everyCheckTurnedOffIsAnotherPeer() {
        val oneOff =
            listOf(
                TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped),
                TlsConfig.Default.withCertificateCheck(CertificateCheck.Required(HostnameCheck.Skipped)),
            )
        for (config in oneOff) assertNotEquals(peer(), peer(config = config), "$config")
        assertEquals(oneOff.size, oneOff.map { peer(config = it) }.toSet().size)
    }

    @Test
    fun theProtocolsOfferedAreNoPartOfAPeer() =
        assertEquals(peer(), peer(config = TlsConfig.Default.withApplicationProtocols(listOf(ApplicationProtocol.Http2))))

    @Test
    fun aPeersOldestGoesWhenItHasTooMany() {
        repeat(TlsSessions.PER_PEER + 1) { sessions.keep(peer(), it) }
        assertEquals(listOf(0), released)
    }

    @Test
    fun theOldestOfAllGoesWhenThereAreTooMany() {
        repeat(TlsSessions.IN_ALL + 1) { sessions.keep(peer(port = it + 1), it) }
        assertEquals(listOf(0), released)
        sessions.clear()
        assertEquals((0..TlsSessions.IN_ALL).toList(), released.sorted())
        assertEquals(emptyList(), taken(peer(port = 1)))
    }
}
