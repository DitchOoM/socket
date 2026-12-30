package com.ditchoom.io.decode

import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.io.InternalIoApi

/**
 * What a decode costs for each byte it reads, by what it does with them. The class is the codec's own statement; the
 * connection never guesses it from the type.
 */
enum class DecodeCost {
    /** Reads fields and builds a value: the default, and what a generated codec does. */
    Parse,

    /** Moves the payload into memory of its own (an owned buffer, a string): one pass over the bytes plus an allocation. */
    Copy,

    /** Computes on every byte, as inflate or decryption does. */
    Transform,
}

/**
 * Implemented by a codec whose decode is not a plain parse, so a message is placed on the connection's thread or on a worker
 * by what it will cost. A codec that implements nothing is [DecodeCost.Parse].
 *
 * ```kotlin skip="one property of a codec; the rest is left out"
 * object InflatedBody : Codec<Body>, FrameDetector, DeclaresDecodeCost {
 *     override val decodeCost = DecodeCost.Transform
 *     ...
 * }
 * ```
 *
 * An app implements this interface (a codec says what its decode costs), so it is open to implementers with no opt-in; a member added later has a default body.
 */
interface DeclaresDecodeCost {
    val decodeCost: DecodeCost
}

/** The class this decoder declared, [DecodeCost.Parse] when it declared none. */
fun Decoder<*>.decodeCost(): DecodeCost = (this as? DeclaresDecodeCost)?.decodeCost ?: DecodeCost.Parse

/** Where one message is decoded. */
enum class DecodePlace {
    /** On the connection's thread, in the pass that received it. */
    Loop,

    /** On a worker: the message is large enough that its decode would hold the loop past its turn. */
    Worker,
}

/**
 * Decides where a message decodes, per message, from what is known before the decode: the frame's length (the
 * [com.ditchoom.buffer.codec.FrameDetector] answered it) and the codec's cost class and size range.
 *
 * - A codec whose whole range is small enough that even its largest message fits the loop's turn at its class rate is
 *   decoded on the loop with no per-message check (an exact or small bounded range).
 * - Otherwise the estimate is `frame length x the class's rate`, on the loop when it is under [turnBudgetNanos].
 * - [overran] is the watchdog's test: a decode that took more than [OVERRUN_FACTOR] times its estimate plus [OVERRUN_FLOOR_NANOS]
 *   was described wrongly (or the machine stalled it), and is reported.
 *
 * The rates are picoseconds a byte, measured on JVM, macOS arm64 and Linux x64 (docs/perf-log.md); the one used everywhere is
 * the slowest of the platforms, so a message is placed the same on each.
 */
@InternalIoApi
class DecodePolicy(
    val turnBudgetNanos: Long,
    private val parsePicosPerByte: Long,
    private val copyPicosPerByte: Long,
    private val transformPicosPerByte: Long,
) {
    fun picosPerByte(cost: DecodeCost): Long =
        when (cost) {
            DecodeCost.Parse -> parsePicosPerByte
            DecodeCost.Copy -> copyPicosPerByte
            DecodeCost.Transform -> transformPicosPerByte
        }

    /** What a decode of [bytes] is expected to take, in nanoseconds. */
    fun estimateNanos(
        cost: DecodeCost,
        bytes: Int,
    ): Long = bytes.toLong() * picosPerByte(cost) / PICOS_PER_NANO

    /** Where [decoder] decodes a frame of [frameBytes]. */
    fun place(
        decoder: Decoder<*>,
        frameBytes: Int,
    ): DecodePlace {
        val cost = decoder.decodeCost()
        if (decoder is Codec<*> && fitsWhole(decoder, cost)) return DecodePlace.Loop
        return if (estimateNanos(cost, frameBytes) <= turnBudgetNanos) DecodePlace.Loop else DecodePlace.Worker
    }

    /** Whether even the largest message [codec]'s range allows decodes within the turn at [cost]'s rate. */
    private fun fitsWhole(
        codec: Codec<*>,
        cost: DecodeCost,
    ): Boolean =
        codec.wireSize.fold(
            exact = { estimateNanos(cost, it.toIntClamped()) <= turnBudgetNanos },
            atLeast = { _, _ -> false },
            atMost = { max, _ -> estimateNanos(cost, max.toIntClamped()) <= turnBudgetNanos },
            between = { _, max, _ -> estimateNanos(cost, max.toIntClamped()) <= turnBudgetNanos },
        )

    /** Whether a decode of [bytes] that took [tookNanos] overran what its class said it would. */
    fun overran(
        cost: DecodeCost,
        bytes: Int,
        tookNanos: Long,
    ): Boolean = tookNanos > estimateNanos(cost, bytes) * OVERRUN_FACTOR + OVERRUN_FLOOR_NANOS

    companion object {
        private const val PICOS_PER_NANO = 1_000L
        const val OVERRUN_FACTOR = 4L
        const val OVERRUN_FLOOR_NANOS = 20_000L

        /** The measured rates and budget (docs/perf-log.md, 2026-12-14 decode placement). */
        val Measured: DecodePolicy =
            DecodePolicy(
                turnBudgetNanos = 50_000L,
                // Each rate is the slowest platform's at 1 KiB and up, rounded up (Kotlin/Native release: parse 1.6 ns/B, string copy 0.84,
                // AES-GCM open 2.0; JVM: inflate 2.3 at 1 KiB). Transform keeps 10 ns/B: tiny frames pay a fixed cost the line cannot show.
                parsePicosPerByte = 2_000L,
                copyPicosPerByte = 1_000L,
                transformPicosPerByte = 10_000L,
            )
    }
}
