package com.ditchoom.http.h2.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value

/**
 * Paces a replayed peer by the server's FRAMES, not by its bytes: it releases the next [H2Phase] of a captured [connection] once the
 * server has written the first frame that phase awaited (the same type on the same stream), however many bytes the server wrote on
 * the way. A server that gains a SETTINGS value, a longer header block or a new field in a frame it answers with changes byte counts
 * but not frames, so the fixture still plays; a pacer counting bytes ([BytePacer] in this kit's tests, kept as the baseline) releases
 * early or never.
 *
 * Feed it what the server wrote with [offer], in any chunking; ask [release] for the next phase after each. The first
 * `helloFrames` frames the capture holds before the first phase (the server's own SETTINGS and its ACK) are the server's hello:
 * the first phase is released once they have been seen.
 *
 * Only the first awaited frame gates the next phase: what the server writes after it (a DATA frame after the HEADERS of a
 * response) is timing the tool never waited for, and our server may write it earlier or later.
 */
public class FramePacer(
    private val connection: H2Connection,
) {
    private val helloFrames: Int =
        connection.serverFrames.size - connection.phases.sumOf { it.awaits.size }

    private var seen = 0
    private var next = 0
    private var waitingFor: FrameSeen = NOTHING

    // The frame being read from the server's bytes: its 9-byte header, then its payload.
    private val header = IntArray(FrameSeen.HEADER)
    private var headerFill = 0
    private var payloadLeft = 0

    /** Takes in bytes the server wrote; frames are cut out of them whatever the chunking. */
    public fun offer(bytes: ReadBuffer) {
        while (bytes.hasRemaining()) {
            if (payloadLeft > 0) {
                val n = minOf(payloadLeft, bytes.remaining())
                bytes.position(bytes.position() + n)
                payloadLeft -= n
                continue
            }
            header[headerFill++] = bytes.readByte().toInt() and 0xFF
            if (headerFill == FrameSeen.HEADER) {
                headerFill = 0
                val length = (header[0] shl 16) or (header[1] shl 8) or header[2]
                val stream = ((header[5] and 0x7F) shl 24) or (header[6] shl 16) or (header[7] shl 8) or header[8]
                frame(header[3], stream)
                payloadLeft = length
            }
        }
    }

    /** Takes in a frame the server wrote, for an engine that reports its frames and not its bytes. */
    public fun offer(frame: FrameSeen) {
        frame(frame.type, frame.stream)
    }

    private fun frame(
        type: Int,
        stream: Int,
    ) {
        seen++
        val w = waitingFor
        if (w !== NOTHING && w.type == type && w.stream == stream) waitingFor = NOTHING
    }

    /** Whether the next phase may be sent now. */
    public val ready: Boolean get() = next < connection.phases.size && waitingFor === NOTHING && seen >= helloFrames

    /** Whether every phase has been released and the server has written what the last one waited for. */
    public val satisfied: Boolean get() = next >= connection.phases.size && waitingFor === NOTHING && seen >= helloFrames

    /** Whether every phase has been released. */
    public val done: Boolean get() = next >= connection.phases.size

    /** What [release] found. */
    public sealed interface Released {
        /** The server has not yet written what the last phase waited for (or its hello), or every phase is out. */
        public data object Waiting : Released

        /** The next phase, to send now. */
        @Value
        public class Send(
            public val phase: H2Phase,
        ) : Released
    }

    /** The next phase if the server has written what the one before it waited for, else [Released.Waiting]. */
    public fun release(): Released {
        if (!ready) return Released.Waiting
        val phase = connection.phases[next++]
        waitingFor = if (phase.awaits.isEmpty()) NOTHING else phase.awaits[0]
        return Released.Send(phase)
    }

    private companion object {
        // No frame awaited: a frame type the wire has no number for.
        val NOTHING = FrameSeen(-1, 0, 0, 0)
    }
}
