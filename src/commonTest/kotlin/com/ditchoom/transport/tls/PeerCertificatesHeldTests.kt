package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A connection keeps the peer's chain until somebody takes it or the connection is over, and the chain has one owner at a time. */
@OptIn(InternalSocketApi::class)
class PeerCertificatesHeldTests {
    private class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        var freed = 0
            private set

        override fun freeNativeMemory() {
            freed++
            inner.freeNativeMemory()
        }
    }

    private fun certificate() = Counted(BufferFactory.Default.allocate(8.bytes))

    @Test
    fun theChainGoesToTheFirstWhoAsksAndIsItsOwnFromThen() {
        val certificate = certificate()
        val presented = PeerCertificates.Presented(listOf(certificate))
        val held = PeerCertificatesHeld.of(presented)
        val tls = Tls.Negotiated(ProtocolNegotiation.NotOffered, TlsVersion.Tls13, TlsResumption.Full, held)
        assertSame(presented, tls.takePeerCertificates())
        assertSame(PeerCertificates.NoLongerHeld, tls.takePeerCertificates())
        held.letGo()
        assertEquals(0, certificate.freed, "the caller's, whatever the connection does")
        certificate.freeNativeMemory()
    }

    @Test
    fun aChainNobodyTookGoesBackOnceWithTheConnection() {
        val chain = List(2) { certificate() }
        val held = PeerCertificatesHeld.of(PeerCertificates.Presented(chain))
        held.letGo()
        held.letGo()
        assertEquals(listOf(1, 1), chain.map { it.freed })
        assertSame(PeerCertificates.NoLongerHeld, held.take())
    }

    @Test
    fun theOtherAnswersStayAndCostNoObject() {
        for (answer in listOf(PeerCertificates.Anonymous, PeerCertificates.NotReported)) {
            val held = PeerCertificatesHeld.of(answer)
            assertSame(held, PeerCertificatesHeld.of(answer))
            repeat(2) { assertSame(answer, held.take()) }
            held.letGo()
            assertSame(answer, held.take())
        }
    }
}
