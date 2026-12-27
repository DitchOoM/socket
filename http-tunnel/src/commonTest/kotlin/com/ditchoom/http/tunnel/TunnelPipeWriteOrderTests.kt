@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.h2.H2Code
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.EngineApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The order a write and a peer's reset can meet in, forced step by step (no threads, no clock): the writer lends a piece and waits, the
 * lane lets go of it, and only then, before the writer ran again, the peer's reset ends our direction.
 */
class TunnelPipeWriteOrderTests {
    private val memory = BufferFactory.managed()

    private fun payload() =
        memory.allocate(2.bytes).also {
            it.writeByte(1)
            it.writeByte(2)
            it.resetForRead()
        }

    @Test
    fun aPieceTheConnectionLetGoOfBeforeThePeersResetWasWrittenAndTheWriteSaysSo() =
        runTest {
            val pipe = TunnelPipe(memory, MonotonicClock, 16384)
            val bytes = payload()
            assertTrue(pipe.writeNow(bytes).toString().contains("Lent"), "the lane had not let go yet, the write is in flight")
            // The lane framed the piece and the link wrote it: it is let go of.
            val handle = pipe.takeOutbound()
            byteSegmentsOf(handle).close()
            // Then the peer's reset arrives, before the writer is back from its wait.
            pipe.endWrites(End.PeerReset(H2Code.InternalError))
            assertEquals(Unit, pipe.lentWrite(bytes), "a piece that went out was reported as failed: the writer may send it again")
        }

    @Test
    fun aPieceTheResetDroppedBeforeTheLaneTookItIsAFailure() =
        runTest {
            val pipe = TunnelPipe(memory, MonotonicClock, 16384)
            val bytes = payload()
            pipe.writeNow(bytes)
            // The reset comes first: the lent bytes are closed unsent.
            pipe.endWrites(End.PeerReset(H2Code.InternalError))
            assertIs<Failure>(pipe.lentWrite(bytes), "a piece that never went out was reported as written")
        }
}
