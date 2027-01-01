package com.ditchoom.io.loop

/**
 * The memory of a [LoopRecorder]: entries of [STEP_WORDS] words, each a sequence lock. One thread writes; any may copy. The one thing a
 * platform has of its own is how the words are stored in order without a lock and without an allocation.
 *
 * [write] marks the entry as being written (its number is [BEING_WRITTEN]), stores the four words, and stores the number last; no store is
 * seen before the ones ahead of it. A reader takes the number ([copy]), the words and the number again ([numberAfter]): the words are the
 * entry's only when both numbers are the same and not [BEING_WRITTEN]. A torn copy is told, not prevented.
 */
internal expect class StepStore(
    entries: Int,
) {
    /** The writer's thread: the first part of [write] on its own, which a test stops after. */
    fun begin(entry: Int)

    /** The writer's thread. */
    fun write(
        entry: Int,
        number: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
    )

    /** Any thread: copies the four words to [out]; the number the entry had when the copy began. */
    fun copy(
        entry: Int,
        out: LongArray,
    ): Long

    /** Any thread: the number the entry has now, after the copy. */
    fun numberAfter(entry: Int): Long
}

/** The number and the four words. */
internal const val STEP_WORDS = 5

/** The number of an entry that its writer is in the middle of. An entry never written has 0. */
internal const val BEING_WRITTEN = -1L

/** The calling thread's number as the system's own tools show it (a JVM's: the one of a thread dump). */
internal expect fun currentThreadNumber(): Long
