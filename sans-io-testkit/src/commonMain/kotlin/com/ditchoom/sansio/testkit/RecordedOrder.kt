package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Abandoned
import com.ditchoom.sansio.CallsTaken
import com.ditchoom.sansio.CloseSeen
import com.ditchoom.sansio.DialAnswered
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.Leaving
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.OfflinePassBegan
import com.ditchoom.sansio.QueuedCancelled
import com.ditchoom.sansio.Recorded
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.TakenPlaces
import com.ditchoom.sansio.Where

/** Where the facts of a recording say what the lane of each session took and saw, found once by the index of each fact. */
internal class RecordedOrder(
    private val facts: List<Recorded<Observed>>,
) {
    /** The index of the turn or pass that took each place first. */
    private val taken = HashMap<Where.Session, HashMap<Long, Int>>()
    private val closesSeen = HashMap<Where.Session, Int>()
    private val lasts = HashMap<Where.Session, Int>()

    /** For the index of each [Leaving], that of its answer. */
    private val answers = HashMap<Int, Int>()

    init {
        val leaving = HashMap<Where.Session, HashMap<Long, Int>>()
        for ((i, r) in facts.withIndex()) {
            val fact = r.fact
            if (fact is ReplayFact) lasts[fact.at] = i
            when (val f = fact) {
                is CallsTaken -> took(f.at, f.places, i)
                is OfflinePassBegan -> took(f.at, f.places, i)
                is CloseSeen -> closesSeen[f.at] = i
                is Leaving -> leaving.getOrPut(f.at) { HashMap() }[f.seq] = i
                is Abandoned -> leaving[f.at]?.remove(f.seq)?.let { answers[it] = i }
                is QueuedCancelled -> leaving[f.at]?.remove(f.seq)?.let { answers[it] = i }
                else -> Unit
            }
        }
    }

    private fun took(
        at: Where.Session,
        places: TakenPlaces,
        index: Int,
    ) {
        val of = taken.getOrPut(at) { HashMap() }
        for (k in 0 until places.size) if (places.place(k).raw !in of) of[places.place(k).raw] = index
    }

    /** Where the lane took place [seq] of the session [at] first; -1 when it never did. */
    fun takenAt(
        at: Where.Session,
        seq: Long,
    ): Int = taken.getOrElse(at) { return -1 }.getOrElse(seq) { -1 }

    fun isTaken(
        at: Where.Session,
        seq: Long,
    ): Boolean = takenAt(at, seq) >= 0

    /** The index of the last fact of the session [at]; -1 when there is none. */
    fun lastOf(at: Where.Session): Int = lasts[at] ?: -1

    /** Where the session answered the caller that began to leave at [index]; -1 when the recording ends before. */
    fun answerOf(index: Int): Int = answers[index] ?: -1

    /** Whether a turn of the session [at] saw a close after [index]. */
    fun isCloseSeenAfter(
        at: Where.Session,
        index: Int,
    ): Boolean = (closesSeen[at] ?: -1) > index

    /** Whether the link the session [at] is on at [index] has a turn end after that. */
    fun hasTurnBeforeTheLinksEnd(
        at: Where.Session,
        index: Int,
    ): Boolean {
        for (j in index + 1 until facts.size) {
            val f = facts[j].fact as ReplayFact
            if (f.at != at) continue
            if (f is FlushEnded) return true
            if (f is LinkEnded || f is DialAnswered) return false
        }
        return false
    }
}
