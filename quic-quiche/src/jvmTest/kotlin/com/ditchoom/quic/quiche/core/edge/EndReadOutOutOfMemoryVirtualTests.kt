package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection that ends reads out what quiche still holds for its open streams. When that read-out cannot allocate and
 * throws an Error (direct memory exhausted), the connection still ends, typed, for every caller waiting on it, and the
 * chunks the read-out had already taken are given back: no caller is left parked on a loop that reported the Error.
 */
class EndReadOutOutOfMemoryVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aReadOutThatCannotAllocateStillEndsTheConnectionAndFreesWhatItTook() {
        val memory =
            FreeCountingFactory(
                BufferFactory.Default,
                setOf(FreeCountingFactory.Site.EndHold),
                FreeCountingFactory.Refusal.At(FreeCountingFactory.Site.EndHold, nth = 2, fatal = true),
            )
        VirtualPair.with(options, serverFactory = memory) { pair ->
            val receiver = pair.accept()
            // Two open streams with bytes nobody read: the read-out takes a chunk for the first and is refused the second.
            repeat(2) {
                val stream = pair.client.connection.openStream()
                val out = BufferFactory.Default.allocate(32.bytes)
                repeat(32) { out.writeByte(1) }
                out.resetForRead()
                stream.writeFully(out, 5.seconds)
                out.freeIfNeeded()
            }
            pair.runFor(1.seconds)
            pair.client.connection.closeNow(QuicError.NoError)
            val thrown = runCatching { pair.runUntil { receiver.end() is EdgeEnd.Ended } }.exceptionOrNull()
            assertTrue(thrown == null || thrown is OutOfMemoryError, "only the Error goes on to the loop tier: $thrown")
            assertIs<EdgeEnd.Ended>(receiver.end(), "the connection ended for its waiters although the read-out threw")
        }
        assertTrue(memory.edgeBuffers().isNotEmpty(), "the read-out made its chunks from the server's factory")
        val kept = memory.notFreedOnce()
        assertTrue(kept.isEmpty(), "chunks the read-out took and nobody freed:\n${kept.joinToString("\n")}")
    }
}
