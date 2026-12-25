@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.replaycheck

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Abandoned
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.CloseAsked
import com.ditchoom.sansio.DialAnswered
import com.ditchoom.sansio.FlushBegan
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.LinkAnswered
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.LinkNumber
import com.ditchoom.sansio.LinkOpened
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.OfflinePassEnded
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.ReadsStarved
import com.ditchoom.sansio.Recorded
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Released
import com.ditchoom.sansio.ReplayAnswer
import com.ditchoom.sansio.ReplayInput
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reserved
import com.ditchoom.sansio.RoomGiven
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Submitted
import com.ditchoom.sansio.WhenFull

/**
 * What a replay needs of a protocol: a fresh [session] with a fresh machine, how to repeat a recorded call ([again]: an
 * operation that does to the machine what the recorded one did, and touches the session through nothing but the machine),
 * and the machine's observable state at the end ([digest]: what it logged, counted or answered).
 */
class ReplayRig(
    val session: Session,
    val again: (Seq, CallParts) -> Op,
    val digest: () -> String,
)

/** What a replay found different from the recording: empty when the fresh machine did the same. */
class ReplayReport(
    val differences: List<String>,
    /** The replay's own recording, kept so a test can read it; it holds its bytes until released. */
    val replayed: Recorder<*>,
) {
    val same: Boolean get() = differences.isEmpty()

    override fun toString(): String = if (same) "ReplayReport(same)" else "ReplayReport(${differences.joinToString("; ")})"
}

/**
 * The completeness check: feeds the inputs of [original] (a recording of a session, from its start) in memory to the fresh
 * machine of [rig], and reports every answer, and the final state, that differs. A recording that left something out shows
 * here: the fresh machine would do something else.
 *
 * The replayed operations must touch the session only through the machine ([Op.settled] and the rest are the machine's
 * answers); the session calls of the app (reserve, submit, abandon, close) and the releases come from the recording.
 */
@OptIn(RecordsRealBytes::class)
fun replayCheck(
    original: List<Recorded<Observed>>,
    originalDigest: String,
    rig: ReplayRig,
): ReplayReport {
    val clock = TapeClock()
    val again = Recorder(64.MiB, WhenFull.Stop)
    val tape = Tape(clock, Replaying.of(again, clock, BufferFactory.managed()))
    val run = rig.session.startOn(tape)
    val problems = ArrayList<String>()
    val places = HashMap<Long, Forwarding>()
    val links = HashMap<LinkNumber, Tape.Link>()
    var held: LinkNumber? = null
    var i = 0

    fun touch(r: Recorded<Observed>) = clock.advanceTo(r.at)

    fun execute(r: Recorded<Observed>) {
        when (val f = r.fact) {
            is Reserved -> {
                touch(r)
                val place = Forwarding()
                rig.session.reserve(
                    place,
                    full = { problems += "reserve ${f.seq}: full" },
                    ended = { problems += "reserve ${f.seq}: ended" },
                ) { seq ->
                    if (seq.raw != f.seq) problems += "reserved place ${seq.raw}, recorded ${f.seq}"
                    places[f.seq] = place
                }
            }
            is Submitted -> {
                touch(r)
                val place = places[f.seq]
                if (place == null) {
                    problems += "submit ${f.seq}: no place was reserved"
                } else if (f.call === CallParts.None) {
                    problems += "submit ${f.seq}: the call did not say what it was"
                } else {
                    place.to = rig.again(Seq(f.seq), f.call)
                    val _ = rig.session.submit(Seq(f.seq))
                }
            }
            is Abandoned -> {
                touch(r)
                val settle = rig.session.abandon(Seq(f.seq))
                if (settle != f.settle) problems += "abandon ${f.seq}: $settle, recorded ${f.settle}"
            }
            is CloseAsked -> {
                touch(r)
                rig.session.close(f.within, f.code)
            }
            is Released -> {
                touch(r)
                val l = links[f.link]
                if (l == null) problems += "release with no link" else l.release(f.credit, f.bytes)
            }
            else -> Unit
        }
    }

    /** The caller inputs between [from] and the next lane input or answer, executed before the lane's call that holds them. */
    fun interior(from: Int): Int {
        var j = from
        while (j < original.size) {
            val f = original[j].fact
            if (f is ReplayAnswer || f is Arrived || f is FlushBegan || f is LinkEnded || f is DialAnswered || f is LinkOpened) break
            j++
        }
        return j
    }
    try {
        while (i < original.size) {
            val r = original[i]
            when (val f = r.fact) {
                is LinkOpened -> {
                    clock.advanceTo(f.now)
                    links[f.link] = tape.dial().also { it.open() }
                    held = f.link
                    i++
                }
                is Arrived -> {
                    val end = interior(i + 1)
                    for (k in i + 1 until end) execute(original[k])
                    clock.advanceTo(f.now)
                    val l = links[f.link] ?: error("bytes arrived with no link")
                    if (l.leftover != f.kept) problems += "at ${r.seq}: the machine left ${l.leftover} unread, the recording says ${f.kept}"
                    val fresh = BufferFactory.managed().allocate(maxOf(f.size, 1).bytes)
                    f.writeTo(fresh)
                    fresh.resetForRead()
                    val _ = l.offer(fresh, f.mark)
                    i = end
                }
                is FlushBegan -> {
                    var room = 0
                    var starved = false
                    val puts = ArrayList<Boolean>()
                    var j = i + 1
                    while (j < original.size && original[j].fact !is FlushEnded && original[j].fact !is FlushBegan) {
                        when (val g = original[j].fact) {
                            is RoomGiven -> room = g.room
                            is ReadsStarved -> starved = true
                            is LinkAnswered -> puts += g.answer == Put.Taken
                            else -> execute(original[j])
                        }
                        j++
                    }
                    clock.advanceTo(f.now)
                    val l = links[f.link] ?: error("a turn with no link")
                    val _ = l.flush(room, puts, starved)
                    i = j
                }
                is LinkEnded -> {
                    clock.advanceTo(f.now)
                    val l = links[f.link] ?: error("an end with no link")
                    l.end(f.end)
                    // The session had left it: nobody but what still runs it waits for this end.
                    if (held != f.link) l.answer(f.end)
                    i++
                }
                is DialAnswered -> {
                    clock.advanceTo(f.now)
                    val l = held?.let { links[it] }
                    if (tape.over.removeFirstOrNull() == null) {
                        if (l != null) l.answer(f.end) else tape.refuse(f.end)
                        tape.over.clear()
                    }
                    held = null
                    i++
                }
                is ReplayInput -> {
                    execute(r)
                    i++
                }
                else -> i++
            }
        }
    } catch (e: Throwable) {
        // A fresh machine given less than the machine had may well throw: that is a difference, not a crash of the check.
        problems += "input $i made the fresh machine throw ${e::class.simpleName}: ${e.message}"
    }
    val replay = again.recording().all
    compareAnswers(original, replay, problems)
    val digest = rig.digest()
    if (digest != originalDigest) problems += "final state differs:\n  recorded: $originalDigest\n  replayed: $digest"
    return ReplayReport(problems, again)
}

/** Every answer the machine gave, in order, in the replay against the recording: equal, or the first that is not. */
private fun compareAnswers(
    original: List<Recorded<Observed>>,
    replay: List<Recorded<Observed>>,
    problems: MutableList<String>,
) {
    // Its session runs offline passes by itself, where the replay kit's runs the recorded ones: how many there were is not compared.
    val was = original.filter { it.fact is ReplayAnswer && it.fact !is OfflinePassEnded }.map { it.fact.withoutPlace() }
    val now = replay.filter { it.fact is ReplayAnswer && it.fact !is OfflinePassEnded }.map { it.fact.withoutPlace() }
    if (was.size != now.size) problems += "the machine answered ${now.size} times, the recording has ${was.size}"
    for (k in 0 until minOf(was.size, now.size)) {
        if (was[k] != now[k]) {
            problems += "answer $k: replayed ${now[k]}, recorded ${was[k]}"
            return
        }
    }
}

/** An operation placed before its call is known: forwards to what the recording's call became. */
private class Forwarding : Op() {
    var to: Op = Nothing

    override fun save(into: CallBuilder) = to.save(into)

    override fun run(now: Nanos) = to.run(now)

    override fun settled(outcome: OpResult) = to.settled(outcome)

    override fun ended(end: Failure) = to.ended(end)

    override fun reached(milestone: OpResult) = to.reached(milestone)

    private object Nothing : Op() {
        override fun save(into: CallBuilder) = Unit

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit
    }
}

/** The facts of a recording that a replay feeds back. */
fun List<Recorded<Observed>>.inputs(): List<Recorded<Observed>> = filter { it.fact is ReplayInput }

/** Text of the answers, for a failing assertion. */
fun List<Recorded<Observed>>.answers(): List<String> = filter { it.fact is ReplayAnswer }.map { it.fact.toString() }

/** What a fact prints after the session it is about: a replay is a different session, with the same answers. */
private fun Any.withoutPlace(): String = toString().substringAfter(' ').substringAfter(' ')
