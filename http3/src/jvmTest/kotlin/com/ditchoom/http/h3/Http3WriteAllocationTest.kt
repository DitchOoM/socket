package com.ditchoom.http.h3

import com.ditchoom.http.Status
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What HTTP/3 allocates to send one body chunk: the stream encodes every value into the same memory, as the core's open
 * chunk takes a value that joins it, so anything counted is HTTP/3's own send path.
 */
class Http3WriteAllocationTest {
    @Test
    fun aBodyChunkIsSentWithABoundedAllocation() = measured(Through.Addressed, MAX_BYTES_PER_CHUNK)

    /**
     * The core encodes through a writer with no address of its own, which copies a range of the body by the body's
     * address (a custom writer's own write of a range): a body in native memory costs no view of it, as with the stream's
     * memory itself.
     */
    @Test
    fun aBodyChunkSentThroughAWriterWithNoAddressCostsNoViewOfIt() = measured(Through.NoAddress, MAX_BYTES_PER_CHUNK)

    private fun measured(
        through: Through,
        maxBytes: Double,
    ) {
        val send = InPlaceSend(through)
        val response = responseOver(send)
        val chunk = bodyChunkOf(PAYLOAD)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val perChunk =
            recordedBlocking {
                response.sendHeaders(Status(200))
                repeat(WARM_UP) { response.writeBody(chunk) }
                // The least of rounds run on settled code: a one-off charge (a JIT compile request) lands in one round, not all.
                settledRounds(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    repeat(MEASURED) { response.writeBody(chunk) }
                    (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before).toDouble() / MEASURED
                }.min()
            }
        println("[http3 send allocation, $through] %.1f bytes per %d-byte DATA chunk".format(perChunk, PAYLOAD))
        PerfEvidence.record(
            Http3WriteAllocationTest::class.java,
            "bodyChunkSend",
            "bytes per DATA chunk sent, $through",
            perChunk,
            "bytes",
            maxBytes,
        )
        assertTrue(send.taken > 0, "the stream took no bytes: the test proves nothing")
        assertTrue(perChunk < maxBytes, "sending a DATA chunk allocated %.1f bytes".format(perChunk))
    }

    private companion object {
        const val PAYLOAD = 1200
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
        const val ROUNDS = 5

        // HTTP/3's own share, 64 measured: the suspend frames of the body write and the stream's send (504 before A7, with
        // a frame object and a staged copy per chunk). A staged copy of the chunk, or a frame object per chunk, fails it.
        const val MAX_BYTES_PER_CHUNK = 100.0
    }
}
