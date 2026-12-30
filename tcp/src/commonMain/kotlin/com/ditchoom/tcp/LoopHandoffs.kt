@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.PassNumber
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi

/*
 * The hand-offs between a connection's callers and the loop that serves it, told as facts so that a trace names the order in which
 * they happened: the thread, and the loop's own pass number (the loop's sequence), with each. A later step turns such a trace into a
 * test that forces the same order. Told only when an observer asks for the layer at [Level.Debug]; a connection nobody watches pays one
 * check, and every kind below is made once (no fact is built, no kind allocated, on the path nobody watches).
 */

/** The work a connection's caller posts to its loop. */
@InternalSocketApi
enum class HandoffJob { ArmRead, ArmWrite, ArmConnect, Gather, Detach, Drain, EndDrain, Abort, StartPush, ReturnKept }

/** What happened at a hand-off point of a connection and its loop. Every value is made once. */
@InternalSocketApi
sealed interface HandoffKind {
    /** A caller's thread put [job] in the loop's inbox. */
    class Posted private constructor(
        val job: HandoffJob,
    ) : HandoffKind {
        override fun toString(): String = "Posted($job)"

        companion object {
            private val all = HandoffJob.entries.map(::Posted)

            fun of(job: HandoffJob): Posted = all[job.ordinal]
        }
    }

    /** The loop took [job] out of its inbox and ran it. */
    class Taken private constructor(
        val job: HandoffJob,
    ) : HandoffKind {
        override fun toString(): String = "Taken($job)"

        companion object {
            private val all = HandoffJob.entries.map(::Taken)

            fun of(job: HandoffJob): Taken = all[job.ordinal]
        }
    }

    /** The operating system told the loop the socket is ready for [ops] (read 1, write 4, connect 8, accept 16, as a set of bits). */
    class OsReady private constructor(
        private val ops: Int,
    ) : HandoffKind {
        override fun toString(): String =
            "OsReady(" +
                listOf(1 to "read", 4 to "write", 8 to "connect", 16 to "accept")
                    .filter { ops and it.first != 0 }
                    .joinToString("|") { it.second }
                    .ifEmpty { "nothing" } + ")"

        companion object {
            private val all = Array(32, ::OsReady)

            fun of(ops: Int): OsReady = all[ops and 31]
        }
    }

    /** The one claim a close, a graceful finish or an abort may make on the connection was won by this caller. */
    data object CloseClaimWon : HandoffKind

    /** A close asked for after another already claimed the connection: lost, nothing changed. */
    data object CloseClaimLost : HandoffKind

    /** A graceful finish claimed the connection. */
    data object FinishClaimWon : HandoffKind

    /** A graceful finish asked for after another claimed the connection: lost. */
    data object FinishClaimLost : HandoffKind

    /** An abort claimed the connection before any close. */
    data object AbortClaimWon : HandoffKind

    /** An abort asked for after a close claimed the connection: the reset still goes out, as the one abort command. */
    data object AbortClaimLost : HandoffKind

    /** A read deadline the loop armed fell due and ran. */
    data object ReadTimerFired : HandoffKind

    /** A writer gave up (was cancelled) with its bytes in the loop's gather: the loop sweeps it. */
    data object CancelArrived : HandoffKind

    /** The loop stopped under the connection. */
    data object LoopEnded : HandoffKind
}

/** Whether anyone asks for the hand-off facts of a connection. */
@InternalSocketApi
sealed interface HandoffAsk {
    /** An observer asks: the seat reads the thread's name and the loop's pass number and tells. */
    object Wanted : HandoffAsk

    /** Nobody asks: nothing is read and nothing is built. */
    object NotWanted : HandoffAsk
}

/**
 * Where a loop's connection tells its hand-off points. [ask] says whether an observer wants them, so a seat reads the thread's name
 * and the loop's pass number only then.
 */
@InternalSocketApi
interface HandoffSink {
    /** Whether anyone asks for hand-off facts of this connection, now. */
    val ask: HandoffAsk

    /** [kind] happened on [thread] while [loopPass] passes of the connection's loop had begun. Any thread. */
    fun told(
        kind: HandoffKind,
        loopPass: Long,
        thread: String,
    )

    /** Nobody asks. */
    object None : HandoffSink {
        override val ask: HandoffAsk get() = HandoffAsk.NotWanted

        override fun told(
            kind: HandoffKind,
            loopPass: Long,
            thread: String,
        ) = Unit
    }
}

/**
 * [kind] happened at a hand-off point of the link [at]: on [thread], with the connection's loop having begun [loopPass] passes. The order
 * of these facts is the order the loop and the callers met in. A [Level.Debug] fact.
 */
@InternalSocketApi
@Value
class LoopHandoff internal constructor(
    override val at: Where.Link,
    val kind: HandoffKind,
    val loopPass: PassNumber,
    val thread: Shown,
) : Fact(),
    TcpFact {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("kind", Shown(kind.toString()))
        out.put("loopPass", loopPass.value)
        out.put("thread", thread)
    }
}
