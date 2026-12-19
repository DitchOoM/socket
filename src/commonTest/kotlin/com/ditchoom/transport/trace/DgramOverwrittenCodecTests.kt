package com.ditchoom.transport.trace

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** A datagram whose payload was overwritten keeps its time, direction, length and path across the text boundary. */
class DgramOverwrittenCodecTests {
    private val path = TracePath(IpFamily.V4, 443, 0L, 0x7F000001L)
    private val arrived = TraceEvent.DgramOverwritten(22_000_000_000L.nanoseconds, TraceDirection.In, 1200.bytes, path)
    private val sent = TraceEvent.DgramOverwritten(5L.nanoseconds, TraceDirection.Out, 37.bytes, null)

    @Test
    fun eachDirectionIsALineKindOfItsOwnWithNoPayloadField() {
        assertEquals("v1 22000000000 DGRAM_IN_OVERWRITTEN 1200 4:443:0:7f000001", arrived.toString())
        assertEquals("v1 5 DGRAM_OUT_OVERWRITTEN 37 -", sent.toString())
    }

    @Test
    fun itRoundTripsAndIsAnObservation() {
        listOf(arrived, sent).forEach {
            assertEquals(it, TraceEvent.parse(it.toString()))
            assertTrue(!it.isInput, "a datagram with no bytes has nothing to inject")
        }
    }
}
