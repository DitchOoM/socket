package com.ditchoom.http.h3

import com.ditchoom.http.Status
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * HTTP/3's allocation gates on Kotlin/Native and Android (ART): what HTTP/3 allocates to send one body chunk, with a
 * stream under it that encodes every value into the same memory, so anything counted is HTTP/3's own send path (unified-io
 * A7). Counted by this platform's [platformAllocationGate], which holds the pins measured on it; the JVM's own gate is
 * Http3WriteAllocationTest.
 */
class Http3AllocationGates {
    private val gate = platformAllocationGate()

    @Test
    fun aBodyChunk() = bodyChunks(Http3Gate.BodyChunk, Through.Addressed)

    @Test
    fun aBodyChunkThroughAWriterWithNoAddress() = bodyChunks(Http3Gate.BodyChunkNoAddress, Through.NoAddress)

    private fun bodyChunks(
        which: Http3Gate,
        through: Through,
    ) = recordedBlocking {
        val send = InPlaceSend(through)
        val response = responseOver(send)
        val chunk = bodyChunkOf(PAYLOAD)
        response.sendHeaders(Status(200))
        gate.check(
            which,
            object : Rig(CHUNKS) {
                override suspend fun op() {
                    // From its start each time: the write before moved past it.
                    chunk.position(0)
                    response.writeBody(chunk, Duration.INFINITE)
                }
            },
        )
        assertTrue(send.taken > 0, "the stream took no bytes: the gate proves nothing")
    }

    private companion object {
        const val PAYLOAD = 1200
        const val CHUNKS = 4_096
    }
}

/** An operation a gate counts, by what it is. */
internal enum class Http3Gate(
    val label: String,
) {
    BodyChunk("1200 B DATA chunk sent"),
    BodyChunkNoAddress("1200 B DATA chunk sent through a writer with no address"),
}

/** What a platform counts of an operation's allocation, against the pins it was measured to. */
internal interface AllocationGate {
    /** Warms up, counts [rig] in rounds, reports the counts and the time per operation, and fails past a pin. */
    suspend fun check(
        gate: Http3Gate,
        rig: Rig,
    )
}
