package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes

/**
 * How much room the next read of one connection is given: the configured [IoTuning.readBufferSize] ([floor]) while the
 * reads fit in it, up to twice that ([ceiling]) once they do not.
 *
 * A read that fills the whole room doubles the next one (a message of 65 600 B read as 65 536 B plus a 64 B tail costs
 * a second read, and a second wake-up, every time; with room for it the next such message is one read). Two reads in a
 * row of less than half the room halve it again, so a burst does not keep the larger room: it is back at the floor after
 * four small reads. Anything between (a read of at least half the room that did not fill it) changes nothing and breaks
 * the run of small reads.
 *
 * Why these bounds. The floor is the configured size, so a connection that never reads more than that holds exactly what
 * it did before this policy. The ceiling is twice the floor, 128 KiB by default: the measured gain is one fewer read for
 * messages between 64 and 128 KiB, and a larger room buys nothing more there while a bulk connection that holds one
 * costs memory a thousand idle ones do not. The state is a size and a count of small reads: nothing is allocated, and
 * what the next read gets is a pure function of the sizes of the reads before it (see AdaptiveReadSizeTest).
 *
 * One reader at a time (as the reads of a connection already are); a hand-off between threads publishes the state.
 */
@InternalSocketApi
class AdaptiveReadSize(
    val floor: ByteCount,
    val ceiling: ByteCount = floor * 2,
) {
    init {
        require(floor.inWholeBytes > 0 && ceiling >= floor) { "floor $floor, ceiling $ceiling" }
    }

    /** What the next read is given room for. */
    var size: ByteCount = floor
        private set

    private var smallReads = 0

    /** Records a read of [read] bytes, which had room for [size]. */
    fun observe(read: ByteCount) {
        val now = size
        when {
            read >= now -> {
                size = (now * 2).coerceAtMost(ceiling)
                smallReads = 0
            }
            now > floor && read < now / 2 -> {
                if (++smallReads >= SMALL_READS_TO_SHRINK) {
                    size = (now / 2).coerceAtLeast(floor)
                    smallReads = 0
                }
            }
            else -> smallReads = 0
        }
    }

    /** [observe] for a read of [read] bytes; the sizes the callers have are `Int`s. */
    fun observe(read: Int) = observe(read.bytes)

    private companion object {
        const val SMALL_READS_TO_SHRINK = 4
    }
}

/**
 * The adaptive room for reads that come from the injected factory's pool: [floor] up to twice it, but never past [POOLED_RUN_BYTES].
 * A pool of 64 KiB runs answers a larger request with a standalone allocation it does not keep, so a read that grew its room
 * to 128 KiB paid an allocation each time: JMH `TcpGatheredRoundTrip` at 64 KiB measured +61% B/op and +80% p50 against the
 * same reads held to one run. With the default 64 KiB floor the room therefore stays at the floor.
 */
@InternalSocketApi
fun pooledReadSize(floor: ByteCount): AdaptiveReadSize = AdaptiveReadSize(floor, maxOf(floor, minOf(floor * 2, POOLED_RUN_BYTES)))

/** The most one run of `BufferPool.io` holds. */
private val POOLED_RUN_BYTES: ByteCount = 64.KiB
