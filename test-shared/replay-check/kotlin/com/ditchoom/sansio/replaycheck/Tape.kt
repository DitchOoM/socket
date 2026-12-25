@file:OptIn(InternalBufferApi::class, com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.sansio.replaycheck

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/** A clock that moves only when told: every call's `now`, and a session's waits, follow it. */
class TapeClock : Clock {
    private var time = 0L
    private val sleepers = ArrayList<Pair<Long, Continuation<Unit>>>()

    override fun now(): Nanos = Nanos(time)

    /** Moves to [to] (never backwards), waking every sleeper whose time has come, earliest first. */
    fun advanceTo(to: Nanos) {
        if (to.raw > time) time = to.raw
        while (true) {
            val due = sleepers.filter { it.first <= time }.minByOrNull { it.first } ?: return
            sleepers.remove(due)
            due.second.resume(Unit)
        }
    }

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time) return
        suspendCoroutine { sleepers.add(time.raw to it) }
    }
}

/**
 * A transport that is a script: every dial waits for the test (or a replay) to answer it, and each link is a [Link] that
 * calls the session's [Driven] the way a pump does: bytes offered with what was left unread, a turn of output with a given
 * room, the end. Confined to the test's thread; nothing sleeps, nothing is concurrent.
 */
class Tape(
    override val clock: TapeClock,
    private val replaying: Replaying = Replaying.Off,
    override val memory: BufferFactory = BufferFactory.managed(),
) : Transport {
    private val dials = ArrayDeque<Pair<Driven, Continuation<Failure>>>()

    /** Every credit a machine passed to `keep`: each belongs to the link that was given it first. */
    private val credits = ArrayList<Credit>()

    /** How each dial that was over ended, until a replay takes it. */
    val over = ArrayDeque<Failure>()

    private val turn =
        object : LinkTurn {
            override fun up() = Unit

            override fun over(end: Failure) = over.addLast(end)
        }

    override fun link(session: Driven): LinkTurn = turn

    /** How many dials wait. */
    val waiting: Int get() = dials.size

    override suspend fun run(session: Driven): Failure = suspendCoroutine { dials.addLast(session to it) }

    override fun replay(): Replaying = replaying

    override fun disclosure(chosen: Disclosure): Disclosure = Disclosure.Everything

    /** Takes the oldest waiting dial as a link not yet open. */
    fun dial(): Link {
        val (driven, done) = dials.removeFirstOrNull() ?: error("no dial is waiting")
        return Link(this, driven, done)
    }

    /** Answers the oldest waiting dial with [end]: no link was made. */
    fun refuse(end: Failure) {
        val (_, done) = dials.removeFirstOrNull() ?: error("no dial is waiting")
        done.resume(end)
    }

    /** One link, as a pump runs it. */
    class Link internal constructor(
        private val tape: Tape,
        private val driven: Driven,
        private val done: Continuation<Failure>,
    ) {
        /** What a recording numbers the credits of this link by: the order its machine first kept something with them. */
        private val credits = ArrayList<Credit>()
        private var unread: PlatformBuffer = emptyUnread()
        private var scratch: PlatformBuffer = emptyUnread()

        /** How many times the session woke the lane. */
        var wakes = 0
            private set

        private var wroteEver = 0L

        /** What the link tells the lane's wake: counted, never run (a turn is what the script says it is). */
        val wake: LaneWake = LaneWake { wakes++ }

        /** The link is up: the machine's stack is reached, and the first turn is the script's to run. */
        fun open() = driven.opened(LinkInfo.ByteStream, wake, tape.clock.now())

        /** What the machine has not read of what was offered: the front of the next offer. */
        val leftover: Int get() = unread.remaining()

        private val inlet =
            object : Inlet {
                override val bytes: ReadBuffer get() = unread

                override fun keep(length: Int): ByteSegments {
                    val copy = BufferFactory.managed().allocate(length.bytes)
                    copy.write(unread, unread.position(), length)
                    unread.position(unread.position() + length)
                    copy.resetForRead()
                    return byteSegmentsOfChunk(copy)
                }

                override fun keep(
                    length: Int,
                    credit: Credit,
                ): ByteSegments {
                    if (tape.credits.none { it === credit }) {
                        tape.credits.add(credit)
                        credits.add(credit)
                    }
                    return keep(length)
                }
            }

        /** Offers [fresh] after what was left unread, ending at [mark], as the pump does. Answers the machine's wish. */
        fun offer(
            fresh: ReadBuffer,
            mark: Mark,
        ): Want {
            scratch.resetForWrite()
            scratch.write(unread)
            scratch.write(fresh)
            scratch.resetForRead()
            val next = unread
            unread = scratch
            scratch = next
            if (fresh.limit() > 0) driven.moves.arrived()
            return driven.onBytes(inlet, mark, tape.clock.now())
        }

        /** A turn of output with [room] bytes of room. [puts] answers each body the machine offers to link: taken, or full. */
        fun flush(
            room: Int,
            puts: List<Boolean> = emptyList(),
            /** Whether the lane had stopped reading in this turn ([Outlet.readsStarved]). */
            starved: Boolean = false,
            /** What happens elsewhere while the machine writes, once: another link's event, as from its own thread. */
            during: () -> Unit = {},
        ): Written {
            val out = BufferFactory.managed().allocate(maxOf(room, 1).bytes)
            val cuts = ArrayList<String>()
            var put = 0
            val elsewhere = arrayListOf(during)
            val outlet =
                object : Outlet {
                    override val readsStarved: Boolean get() = starved

                    override fun buffer(): WriteBuffer {
                        elsewhere.removeFirstOrNull()?.invoke()
                        return out
                    }

                    override fun cut(mark: Mark) {
                        cuts.add("${out.position()}:${mark.raw}")
                    }

                    override fun link(
                        body: ByteSegments,
                        mark: Mark,
                    ): Put {
                        if (!puts.getOrElse(put++) { true }) return Put.Full
                        body.forEachRun { out.write(it, it.position(), it.remaining()) }
                        body.close()
                        cut(mark)
                        return Put.Taken
                    }
                }
            val next = driven.onFlush(outlet, tape.clock.now())
            // A tape takes what is written at once.
            if (out.position() > 0) {
                wroteEver += out.position()
                driven.moves.left(wroteEver, wroteEver)
            }
            val bytes = StringBuilder()
            for (i in 0 until out.position()) bytes.append((out[i].toInt() and 0xFF).toString(16).padStart(2, '0'))
            return Written(bytes.toString(), cuts, next)
        }

        /** The pump tells the machine its link ended with [end]. */
        fun end(end: Failure) = driven.onEnd(end, tape.clock.now())

        /** `run` answers [end]: the dial is over. */
        fun answer(end: Failure) = done.resume(end)

        /** A holder let go of [bytes] of what the machine kept with the [credit]th credit. */
        fun release(
            credit: Int,
            bytes: Long,
        ) = credits[credit].released(bytes.bytes, wake)

        private companion object {
            fun emptyUnread(): PlatformBuffer =
                BufferFactory.managed().allocate(UNREAD_BYTES.bytes).also {
                    it.resetForRead()
                }

            const val UNREAD_BYTES = 256 * 1024
        }
    }
}

/** What a turn wrote: the bytes (hex), where they were cut (`position:mark`), and what the machine answered. */
class Written(
    val hex: String,
    val cuts: List<String>,
    val next: Next,
) {
    override fun toString(): String = "Written($hex, $cuts, $next)"
}

/** A started session: `runOn` ran until it first waited, and goes on inside the script's later calls. */
class TapeRun internal constructor() {
    internal var over: Result<SessionClosed>? = null

    /** Whether `runOn` returned or threw. */
    val isOver: Boolean get() = over != null

    /** How it ended; rethrows what `runOn` threw. */
    val closed: SessionClosed get() = (over ?: error("the session still runs")).getOrThrow()
}

/** Starts `runOn(tape)` on the test's thread. */
fun Session.startOn(tape: Tape): TapeRun {
    val run = TapeRun()
    suspend { runOn(tape) }.startCoroutine(Continuation(EmptyCoroutineContext) { run.over = it })
    return run
}
