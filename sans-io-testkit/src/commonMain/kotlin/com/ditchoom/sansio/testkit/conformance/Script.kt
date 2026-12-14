package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.ReadBuffer
import kotlin.time.Duration

/**
 * One thing that happens to the machine under test, in order. A case is data: a [Script] of these and a verdict, and the
 * table's one `observe` plays them on a fresh machine.
 */
public sealed interface Step {
    /** The peer sends [bytes] (position to limit; never consumed, a run reads a slice). */
    public class Peer(
        public val bytes: ReadBuffer,
    ) : Step {
        override fun toString(): String = "Peer(${bytes.remaining()} bytes)"
    }

    /** [by] of virtual time passes. */
    public class Advance(
        public val by: Duration,
    ) : Step {
        override fun equals(other: Any?): Boolean = other is Advance && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Advance($by)"
    }

    /** The peer finishes its direction in an orderly way. */
    public object PeerFinishes : Step {
        override fun toString(): String = "PeerFinishes"
    }

    /** The link is lost. */
    public object LinkLost : Step {
        override fun toString(): String = "LinkLost"
    }
}

/** Where a run cuts the bytes the peer sends: a machine must give the same verdict at every one. */
public sealed interface Split {
    /** Every peer step in one piece. */
    public object Whole : Split {
        override fun toString(): String = "Whole"
    }

    /** One byte at a time. */
    public object ByteByByte : Split {
        override fun toString(): String = "ByteByByte"
    }

    /** Each peer step cut in two at [offset] (a step no longer than that is not cut). */
    public class At(
        public val offset: Int,
    ) : Split {
        init {
            require(offset >= 1) { "a split offset is at least 1, was $offset" }
        }

        override fun equals(other: Any?): Boolean = other is At && other.offset == offset

        override fun hashCode(): Int = offset

        override fun toString(): String = "At($offset)"
    }

    /** This split as a Kotlin expression, for a replay line. */
    public val source: String
        get() =
            when (this) {
                Whole -> "Split.Whole"
                ByteByByte -> "Split.ByteByByte"
                is At -> "Split.At($offset)"
            }
}

/** A case's inbound events, in order. */
public class Script(
    public val steps: List<Step>,
) {
    private companion object {
        const val EXHAUSTIVE = 256
        const val EDGE = 128
    }

    /** The longest peer step: [Split.At] offsets run below it. */
    public val longestPeerStep: Int get() = steps.filterIsInstance<Step.Peer>().maxOfOrNull { it.bytes.remaining() } ?: 0

    /**
     * Every split worth running: whole, byte by byte, and a cut at every offset inside the longest peer step. A step longer
     * than [EXHAUSTIVE] bytes (one near a frame-size limit) is cut at its first and last [EDGE] offsets and around its
     * middle instead: the interesting cuts are at its ends, and 16 000 cuts of one row cost more than the rest of a table.
     */
    public fun splits(): List<Split> {
        val longest = longestPeerStep
        val offsets = HashSet<Int>()
        if (longest <= EXHAUSTIVE) {
            for (k in 1 until longest) offsets += k
        } else {
            for (k in 1..EDGE) offsets += k
            for (k in longest - EDGE until longest) offsets += k
            for (k in longest / 2 - 1..longest / 2 + 1) offsets += k
        }
        return buildList {
            add(Split.Whole)
            if (longest > 1) add(Split.ByteByByte)
            for (k in offsets.sorted()) add(Split.At(k))
        }
    }

    /** These steps with every peer step cut as [split] says; the pieces are fresh slices, safe to consume. */
    public fun played(split: Split): List<Step> {
        val out = ArrayList<Step>(steps.size)
        for (step in steps) {
            if (step !is Step.Peer) {
                out += step
                continue
            }
            val size = step.bytes.remaining()
            val cuts =
                when (split) {
                    Split.Whole -> intArrayOf(size)
                    Split.ByteByByte -> IntArray(size) { it + 1 }
                    is Split.At -> if (split.offset < size) intArrayOf(split.offset, size) else intArrayOf(size)
                }
            var from = 0
            for (to in cuts) {
                if (to == from) continue
                val piece = step.bytes.slice()
                piece.setLimit(piece.position() + to)
                piece.position(piece.position() + from)
                out += Step.Peer(piece)
                from = to
            }
            if (size == 0) out += Step.Peer(step.bytes.slice())
        }
        return out
    }
}

/** Builds a [Script]: `peer(bytes)`, `advance(d)`, `peerFinishes()`, `linkLost()`. */
public class ScriptBuilder internal constructor() {
    private val steps = ArrayList<Step>()

    public fun peer(bytes: ReadBuffer) {
        steps += Step.Peer(bytes)
    }

    public fun advance(by: Duration) {
        steps += Step.Advance(by)
    }

    public fun peerFinishes() {
        steps += Step.PeerFinishes
    }

    public fun linkLost() {
        steps += Step.LinkLost
    }

    internal fun build(): Script = Script(steps.toList())
}

/** A script from [build]. */
public fun script(build: ScriptBuilder.() -> Unit): Script = ScriptBuilder().apply(build).build()
