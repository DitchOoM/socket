package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

class CopyChunkScheduleTests {
    @Test
    fun aStreamsFirstCopyChunkIsSmallAndEachNextDoublesUpToTheLargest() {
        val sizes = (0L..5L).map { copyChunkAfter(OUTBOX_FIRST_COPY_CHUNK, it) }
        assertEquals(listOf(2_048, 4_096, 8_192, 16_384, 16_384, 16_384), sizes)
    }

    @Test
    fun aFirstChunkAtTheLargestStaysThere() {
        assertEquals(OUTBOX_COPY_CHUNK, copyChunkAfter(OUTBOX_COPY_CHUNK, 0L))
        assertEquals(OUTBOX_COPY_CHUNK, copyChunkAfter(OUTBOX_COPY_CHUNK, 1_000L))
    }
}
