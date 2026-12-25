package com.ditchoom.sansio

/**
 * Something that happened to a recorded machine and that its recording does not have. A replay of such a recording can differ from it with
 * nothing changed in the code: it says what the recording lacks beside the difference.
 */
@ExperimentalSansIoApi
public sealed interface Lack {
    /** The word a file says it with. */
    public val word: String

    /** What the protocol's client did to its machine by itself, on the lane: a reset of a request given up, a goodbye, a sign of life asked. */
    public object OwnAsks : Lack {
        override val word: String get() = "own-asks"

        override fun toString(): String = "the client's own resets, goodbyes and pings"
    }

    /** In which order the machine took operations that were submitted at the same time. */
    public object CallOrder : Lack {
        override val word: String get() = "call-order"

        override fun toString(): String = "the order in which the machine took calls submitted at once"
    }

    /** In which turn the machine first saw what other threads did: a close, memory let go of, a message given back, a store's answer. */
    public object Sightings : Lack {
        override val word: String get() = "sightings"

        override fun toString(): String = "in which turn the machine saw what other threads did"
    }

    /** In which turns the lane had stopped reading because every receive chunk was held ([Outlet.readsStarved]): a replay reads on in all of them. */
    public object StarvedReads : Lack {
        override val word: String get() = "starved-reads"

        override fun toString(): String = "the turns in which the lane had stopped reading"
    }

    public companion object {
        /** Every kind of lack, in the order a file lists them. */
        public val All: List<Lack> get() = listOf(OwnAsks, CallOrder, Sightings, StarvedReads)
    }
}

/** What a recording lacks; [None] for one this build makes. */
@ExperimentalSansIoApi
public class Lacks private constructor(
    private val list: List<Lack>,
) {
    /** How many kinds of things. */
    public val size: Int get() = list.size

    /** The [index]th, from zero. */
    public operator fun get(index: Int): Lack = list[index]

    public operator fun contains(lack: Lack): Boolean = lack in list

    override fun equals(other: Any?): Boolean = other is Lacks && other.list == list

    override fun hashCode(): Int = list.hashCode()

    override fun toString(): String = if (list.isEmpty()) "nothing" else list.joinToString("; ")

    internal fun line(): String = PREFIX + if (list.isEmpty()) NOTHING else list.joinToString(" ") { it.word }

    public companion object {
        private const val PREFIX = "lacks "
        private const val NOTHING = "nothing"

        /** The first format that says what it lacks. */
        private const val SAYS = 9

        /** The first format that has all of it. */
        private const val COMPLETE = 10

        /** A recording that has everything its machine was given. */
        public val None: Lacks = Lacks(emptyList())

        /** What a recording of format [version] lacks when it does not say so itself. */
        internal fun ofFormat(version: Int): Lacks = if (version < COMPLETE) Lacks(Lack.All) else None

        /** Whether a file of format [version] says what it lacks. */
        internal fun saidIn(version: Int): Boolean = version >= SAYS

        /** [said] by a file of format [version], and what that format cannot say: a v9 file lacks the starved turns whatever its line says. */
        internal fun told(
            said: Lacks,
            version: Int,
        ): Lacks =
            if (version >= COMPLETE ||
                Lack.StarvedReads in said
            ) {
                said
            } else {
                Lacks(Lack.All.filter { it in said || it == Lack.StarvedReads })
            }

        internal fun read(line: String): Lacks {
            if (!line.startsWith(PREFIX)) throw Damage("no lacks line")
            val words = line.removePrefix(PREFIX)
            if (words == NOTHING) return None
            val said =
                words.split(' ').map { word ->
                    Lack.All.firstOrNull { it.word == word }
                        ?: throw Damage("a lack this build does not know")
                }
            if (said != Lack.All.filter { it in said }) throw Damage("the lacks line")
            return Lacks(said)
        }
    }
}

/** What a cut recording was told after its cut and did not keep: how many [facts], and the [bytes] of content they had. */
@ExperimentalSansIoApi
public class Lost internal constructor(
    public val facts: Long,
    public val bytes: Long,
) {
    override fun equals(other: Any?): Boolean = other is Lost && other.facts == facts && other.bytes == bytes

    override fun hashCode(): Int = facts.hashCode() * 31 + bytes.hashCode()

    override fun toString(): String = "$facts facts, $bytes B"

    public companion object {
        /** Nothing, or nobody counted it (a file older than format 9). */
        public val Nothing: Lost = Lost(0, 0)
    }
}
