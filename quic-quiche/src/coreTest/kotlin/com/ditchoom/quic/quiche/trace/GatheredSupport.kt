package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.core.edge.TrackedFactory
import com.ditchoom.quic.trace.RecordingWrites

/** A recording's memory no other test shares: nobody else has its [factory]. */
internal fun memoryOfItsOwn(
    factory: BufferFactory = TrackedFactory(),
    memory: ByteCount = (64 * 1024).bytes,
): RecordingWrites.Gathered = (RecordingWrites.Gathered.of(memory, factory) as RecordingWrites.Gathered.Made.Ok).writes

/** How many queues gather by [writes] now. */
internal fun live(writes: RecordingWrites.Gathered): Int = LiveTraces.queues.value.count { it.writes == writes }
