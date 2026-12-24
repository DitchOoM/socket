package com.ditchoom.sansio

/** What became of a submitted operation when the lane met it. */
@ExperimentalSansIoApi
public sealed interface Fate {
    /** It ran: on the link, or it was asked in an offline pass. */
    public object Ran : Fate {
        override fun toString(): String = "Ran"
    }

    /** It ran and asked nothing of the machine: its client gave the place back ([Session.giveBack]). */
    public object PassedOver : Fate {
        override fun toString(): String = "PassedOver"
    }

    /** Its caller had given it up ([Session.cancelQueued]). */
    public object GivenUp : Fate {
        override fun toString(): String = "GivenUp"
    }
}

/** The operations a turn or an offline pass took, in the order the machine did, and what became of each. */
@ExperimentalSansIoApi
public class TakenPlaces internal constructor(
    /** For each its place and its fate: `seq shl 2 or fate`. */
    private val words: LongArray,
) {
    /** How many. */
    public val size: Int get() = words.size

    /** The place of the [index]th. */
    public fun place(index: Int): Seq = Seq(words[index] ushr FATE_BITS)

    /** What became of the [index]th. */
    public fun fate(index: Int): Fate =
        when ((words[index] and FATE_MASK).toInt()) {
            RAN -> Fate.Ran
            PASSED_OVER -> Fate.PassedOver
            else -> Fate.GivenUp
        }

    internal fun word(index: Int): Long = words[index]

    /** The same with each place's number as [seq] gives it. */
    internal inline fun renumbered(seq: (Long) -> Long): TakenPlaces =
        TakenPlaces(
            LongArray(size) {
                (seq(place(it).raw) shl FATE_BITS) or
                    (word(it) and FATE_MASK)
            },
        )

    /** Without the operation at [seq]. */
    internal fun without(seq: Long): TakenPlaces = TakenPlaces(words.filter { it ushr FATE_BITS != seq }.toLongArray())

    override fun toString(): String = (0 until size).joinToString(" ") { "${place(it).raw}:${fate(it)}" }

    internal companion object {
        const val RAN = 0
        const val PASSED_OVER = 1
        const val GIVEN_UP = 2
        const val FATE_BITS = 2
        const val FATE_MASK = 3L

        /** No operations, or a file that does not say which. */
        val None = TakenPlaces(LongArray(0))

        fun wordOf(
            seq: Long,
            fate: Int,
        ): Long = seq shl FATE_BITS or fate.toLong()

        fun isWord(word: Long): Boolean = word >= 0 && word and FATE_MASK <= GIVEN_UP
    }
}

/** What the lane tells of the operations it meets, for a recording. [None] unless the session is recorded. Lane only. */
internal abstract class Takes {
    abstract fun took(
        seq: Long,
        fate: Int,
    )

    /** The operation at [seq] ran and asked nothing of the machine. */
    abstract fun passedOver(seq: Long)

    /** The operation at [seq] was given up after the lane took it and before it was asked. */
    abstract fun missed(seq: Long)

    /** The lane is about to tell an operation that its append at [place] was settled as [how]. */
    abstract fun stored(
        place: Long,
        how: Settlement,
    )

    object None : Takes() {
        override fun took(
            seq: Long,
            fate: Int,
        ) = Unit

        override fun passedOver(seq: Long) = Unit

        override fun missed(seq: Long) = Unit

        override fun stored(
            place: Long,
            how: Settlement,
        ) = Unit
    }
}

/** Keeps what a turn takes until the turn has taken all, in memory it uses again. */
internal class TakesKept(
    val lane: ReplayLane,
) : Takes() {
    private var words = LongArray(START)
    private var count = 0

    override fun took(
        seq: Long,
        fate: Int,
    ) {
        if (count == words.size) words = words.copyOf(count * 2)
        words[count++] = TakenPlaces.wordOf(seq, fate)
    }

    override fun passedOver(seq: Long) = became(seq, TakenPlaces.PASSED_OVER)

    override fun missed(seq: Long) = became(seq, TakenPlaces.GIVEN_UP)

    private fun became(
        seq: Long,
        fate: Int,
    ) {
        for (i in count - 1 downTo 0) {
            if (words[i] ushr TakenPlaces.FATE_BITS != seq) continue
            words[i] = TakenPlaces.wordOf(seq, fate)
            return
        }
    }

    override fun stored(
        place: Long,
        how: Settlement,
    ) = lane.stored(place, how)

    /** What was taken since the last call. */
    fun taken(): TakenPlaces {
        if (count == 0) return TakenPlaces.None
        val taken = TakenPlaces(words.copyOf(count))
        count = 0
        return taken
    }

    private companion object {
        const val START = 8
    }
}
